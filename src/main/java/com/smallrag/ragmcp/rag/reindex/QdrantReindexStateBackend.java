package com.smallrag.ragmcp.rag.reindex;

import com.smallrag.ragmcp.config.QdrantProperties;
import com.smallrag.ragmcp.rag.vectorstore.QdrantScrolls;
import io.qdrant.client.PointIdFactory;
import io.qdrant.client.QdrantClient;
import io.qdrant.client.grpc.Collections.CollectionInfo;
import io.qdrant.client.grpc.Collections.CollectionParams;
import io.qdrant.client.grpc.Collections.Distance;
import io.qdrant.client.grpc.Collections.VectorParams;
import io.qdrant.client.grpc.Collections.VectorsConfig;
import io.qdrant.client.grpc.Common.Condition;
import io.qdrant.client.grpc.Common.FieldCondition;
import io.qdrant.client.grpc.Common.Filter;
import io.qdrant.client.grpc.Common.Match;
import io.qdrant.client.grpc.JsonWithInt.Value;
import io.qdrant.client.grpc.Points.PointStruct;
import io.qdrant.client.grpc.Points.RetrievedPoint;
import io.qdrant.client.grpc.Points.ScrollPoints;
import io.qdrant.client.grpc.Points.Vector;
import io.qdrant.client.grpc.Points.Vectors;
import io.qdrant.client.grpc.Points.WithPayloadSelector;
import lombok.extern.slf4j.Slf4j;
import tools.jackson.databind.ObjectMapper;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * 把重建任务状态写入 Qdrant 的独立集合。
 *
 * <p>集合名为 {@code <rag.qdrant.collection-name>_reindex_state}，与向量数据在同一个
 * Qdrant 实例/卷上，因此跟随 Qdrant 的持久化，不依赖应用容器的文件系统。任务快照以
 * JSON 字符串放在 payload 中；单实例下不保存任何锁状态。
 *
 * <p>Qdrant 的 collection 必须配置向量，这里用一个 1 维、全零的哑向量（Distance.Dot），
 * 只为满足约束，不参与检索。状态集合与主集合隔离，不会被 {@code rag_rebuild} 清理，
 * 也不会影响空库探活/检索结果。
 *
 * <p><b>规模限制（已接受）</b>：一个任务的全部已完成文档 id 与快照一起序列化进单个
 * point 的 payload 字符串。gRPC 默认入站消息上限为 4 MiB，已完成 id 集合随成功文档数
 * 单调增长，达到数万到十余万篇后 {@code loadAll} 的 scroll 响应会超限失败，该任务在本
 * 进程内不可恢复（数据不丢）：需人工从状态集合清理或导出该任务记录后重新提交，
 * 切换到 SQLite 后端并不能读回存在 Qdrant 里的旧状态（只对之后新建的任务生效）。
 * 当前项目规模远低于该上限；不做分片存储，SQLite 后端没有此限制。
 *
 * <p><b>已接受限制（超时后的迟到快照）</b>：{@link #await} 超时或中断只取消客户端 future，
 * 已发出的 gRPC upsert 仍可能在服务端完成，并覆盖之后写入的新快照（持久化层没有跨请求
 * 序号可比较）。后果是重启时任务按更旧的检查点续接：幂等、只重做一段，不丢数据。
 * 彻底消除需要只增存储（每次落盘一个 point、读取取最大序号）或读取-比较-写入，
 * 当前规模与收益下不值得。
 *
 * <p>读写失败直接抛出运行时异常，由 {@link ReindexStateStore} 决定是否降级；
 * 集合按需创建，Qdrant 暂时不可用不会永久禁用本次进程，后续调用会重试。
 *
 * @author zjk
 */
@Slf4j
public final class QdrantReindexStateBackend implements ReindexStateBackend {

    private static final String COLLECTION_SUFFIX = "_reindex_state";
    private static final String FIELD_KIND = "kind";
    private static final String FIELD_PAYLOAD = "payload";
    private static final String KIND_TASK = "task";
    private static final String TASK_ID_PREFIX = "small-rag-reindex-task:";
    private static final int PAGE_SIZE = 128;

    /**
     * 状态读写超时的下限（毫秒）：状态集合的初始化/读写不应因主配置过小而立刻失败，
     * 但也不应无限等待。
     */
    private static final long MIN_TIMEOUT_MS = 2_000L;

    private final QdrantClient client;
    private final ObjectMapper objectMapper;
    private final String collection;
    private final long initTimeoutMs;
    private final long requestTimeoutMs;
    private final AtomicBoolean collectionReady = new AtomicBoolean();

    public QdrantReindexStateBackend(ObjectMapper objectMapper, QdrantProperties properties,
            QdrantClient client) {
        this.objectMapper = objectMapper;
        this.client = client;
        this.collection = properties.getCollectionName() + COLLECTION_SUFFIX;
        this.initTimeoutMs = Math.max(MIN_TIMEOUT_MS, properties.getInitTimeoutMs());
        this.requestTimeoutMs = Math.max(MIN_TIMEOUT_MS, properties.getRequestTimeoutMs());
    }

    @Override
    public String location() {
        return "qdrant:" + collection;
    }

    @Override
    public List<ReindexStateStore.PersistedTask> loadAll() {
        ensureCollection();
        List<ReindexStateStore.PersistedTask> tasks = new ArrayList<>();
        try {
            boolean completed = QdrantScrolls.paginate(
                    ScrollPoints.newBuilder()
                            .setCollectionName(collection)
                            .setFilter(taskFilter())
                            .setLimit(PAGE_SIZE)
                            .setWithPayload(WithPayloadSelector.newBuilder().setEnable(true).build())
                            .build(),
                    request -> await(client.scrollAsync(request), requestTimeoutMs,
                            "读取重建任务状态失败"),
                    response -> {
                        for (RetrievedPoint point : response.getResultList()) {
                            ReindexStateStore.PersistedTask task = readTask(point);
                            if (task != null) {
                                tasks.add(task);
                            }
                        }
                    });
            if (!completed) {
                throw new IllegalStateException("scroll offset 重复（循环），中止读取: 集合=" + collection);
            }
        } catch (Exception e) {
            invalidate();
            throw new IllegalStateException("读取重建任务状态失败: " + collection, e);
        }
        return tasks;
    }

    @Override
    public void save(ReindexStateStore.PersistedTask task) {
        ensureCollection();
        String json;
        try {
            json = objectMapper.writeValueAsString(task);
        } catch (Exception e) {
            throw new IllegalStateException("序列化重建任务状态失败: " + task.view().taskId(), e);
        }
        PointStruct point = PointStruct.newBuilder()
                .setId(PointIdFactory.id(taskPointId(task.view().taskId())))
                .setVectors(dummyVector())
                .putPayload(FIELD_KIND, stringValue(KIND_TASK))
                .putPayload(FIELD_PAYLOAD, stringValue(json))
                .build();
        upsert(point);
    }

    @Override
    public void delete(String taskId) {
        ensureCollection();
        try {
            await(client.deleteAsync(collection, List.of(PointIdFactory.id(taskPointId(taskId)))),
                    requestTimeoutMs, "删除重建任务状态失败: " + taskId);
        } catch (Exception e) {
            invalidate();
            throw new IllegalStateException("删除重建任务状态失败: " + taskId, e);
        }
    }

    private void upsert(PointStruct point) {
        try {
            await(client.upsertAsync(collection, List.of(point)), requestTimeoutMs, "写入重建任务状态失败");
        } catch (Exception e) {
            invalidate();
            throw new IllegalStateException("写入重建任务状态失败: " + collection, e);
        }
    }

    private void invalidate() {
        collectionReady.set(false);
    }

    private ReindexStateStore.PersistedTask readTask(RetrievedPoint point) {
        Value payload = point.getPayloadMap().get(FIELD_PAYLOAD);
        if (payload == null || payload.getStringValue().isBlank()) {
            return null;
        }
        try {
            ReindexStateStore.PersistedTask task =
                    objectMapper.readValue(payload.getStringValue(), ReindexStateStore.PersistedTask.class);
            if (task.view() == null || task.view().taskId() == null) {
                log.warn("跳过不完整的重建任务状态: pointId={}", point.getId().getUuid());
                return null;
            }
            return task;
        } catch (Exception e) {
            log.warn("跳过损坏的重建任务状态: pointId={}, 原因={}",
                    point.getId().getUuid(), e.toString());
            return null;
        }
    }

    /**
     * 等待异步结果；中断时恢复中断标志再抛出（裸 Future.get 会清除标志，
     * 上层只告警会延迟到下一篇才发现撤销）。
     *
     * <p>超时或中断时取消在途 future：请求可能仍会完成并落盘旧快照，
     * 而持久化层没有序号可比较，旧快照晚到会覆盖新状态。
     */
    private <T> T await(Future<T> future, long timeout, String action) {
        try {
            return future.get(timeout, TimeUnit.MILLISECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            cancelIfRunning(future);
            throw new IllegalStateException(action + ": " + collection, e);
        } catch (Exception e) {
            cancelIfRunning(future);
            throw new IllegalStateException(action + ": " + collection, e);
        }
    }

    private static void cancelIfRunning(Future<?> future) {
        if (!future.isDone()) {
            future.cancel(true);
        }
    }

    /** 已存在状态集合时校验向量配置（期望 1 维 Dot），不符快速失败避免检查点无限失败循环。 */
    private void verifyStateCollection() {
        CollectionInfo info = await(client.getCollectionInfoAsync(collection), initTimeoutMs, "读取状态集合信息失败");
        VectorParams params = null;
        if (info.hasConfig()) {
            CollectionParams collectionParams = info.getConfig().getParams();
            if (collectionParams.hasVectorsConfig()
                    && collectionParams.getVectorsConfig().getConfigCase() == VectorsConfig.ConfigCase.PARAMS) {
                params = collectionParams.getVectorsConfig().getParams();
            }
        }
        if (params == null || params.getSize() != 1 || params.getDistance() != Distance.Dot) {
            throw new IllegalStateException(
                    "重建任务状态集合维度/距离不符（期望 1 维 Dot，实际 size="
                            + (params == null ? "null" : params.getSize()) + "）: " + collection);
        }
    }

    private void ensureCollection() {
        if (collectionReady.get()) {
            return;
        }
        try {
            Boolean exists = await(client.collectionExistsAsync(collection), initTimeoutMs, "检查状态集合失败");
            if (Boolean.TRUE.equals(exists)) {
                verifyStateCollection();
            } else {
                try {
                    await(client.createCollectionAsync(collection, VectorParams.newBuilder()
                                    .setSize(1)
                                    .setDistance(Distance.Dot)
                                    .build()), initTimeoutMs, "创建状态集合失败");
                    log.info("重建任务状态集合创建成功: {}", collection);
                } catch (Exception createError) {
                    // 并发创建：另一个实例已经建好，视为成功
                    boolean nowExists = Boolean.TRUE.equals(
                            await(client.collectionExistsAsync(collection), initTimeoutMs, "检查状态集合失败"));
                    if (!nowExists) {
                        throw createError;
                    }
                }
            }
            collectionReady.set(true);
        } catch (Exception e) {
            throw new IllegalStateException("重建任务状态集合不可用: " + collection, e);
        }
    }

    private static Filter taskFilter() {
        return Filter.newBuilder()
                .addMust(Condition.newBuilder()
                        .setField(FieldCondition.newBuilder()
                                .setKey(FIELD_KIND)
                                .setMatch(Match.newBuilder().setKeyword(KIND_TASK))))
                .build();
    }

    private static Vectors dummyVector() {
        return Vectors.newBuilder()
                .setVector(Vector.newBuilder().addData(0.0f))
                .build();
    }

    private static Value stringValue(String value) {
        return Value.newBuilder().setStringValue(value).build();
    }

    private static UUID taskPointId(String taskId) {
        return UUID.nameUUIDFromBytes((TASK_ID_PREFIX + taskId).getBytes(StandardCharsets.UTF_8));
    }

    /**
     * 供测试与诊断：状态集合名。
     */
    String collection() {
        return collection;
    }
}
