package com.smallrag.ragmcp.config;

import io.grpc.Status;
import io.grpc.StatusRuntimeException;
import io.qdrant.client.QdrantClient;
import io.qdrant.client.grpc.Collections.CollectionInfo;
import io.qdrant.client.grpc.Collections.CollectionParams;
import io.qdrant.client.grpc.Collections.Distance;
import io.qdrant.client.grpc.Collections.PayloadSchemaType;
import io.qdrant.client.grpc.Collections.VectorParams;
import io.qdrant.client.grpc.Collections.VectorsConfig;
import lombok.extern.slf4j.Slf4j;

import java.time.Duration;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/**
 * Qdrant 集合生命周期管理：幂等创建集合、校验维度，并在连接类失败后
 * 由 daemon 线程按 {@link #RETRY_INTERVAL_MS} 周期重试。
 *
 * <p>启动线程上的首次 {@link #ensureAtStartup()} 保留 fail-fast 语义：
 * 维度不一致直接抛出阻断启动。后台重试只针对连接类失败；重试中若发现
 * 维度不一致，记录 error 并停止（daemon 线程不能决定进程退出）。
 *
 * @author zjk
 */
@Slf4j
class QdrantCollectionManager {

    /** 连接类失败后的后台重试间隔。 */
    static final long RETRY_INTERVAL_MS = 30_000L;

    /** 过滤 / 图查询依赖的 payload 字段：统一建 keyword 索引。 */
    static final List<String> PAYLOAD_INDEX_FIELDS = List.of("doc_id", "parent_id", "heading_path");

    private final QdrantClient client;
    private final QdrantProperties properties;
    private final ScheduledExecutorService retryScheduler;

    /**
     * 本进程内已确认存在的 payload 索引（{@code collection + '\0' + field}）。
     * 避免每次 ensure / 重试都重复发起 RPC；进程重启后由 “already exists” 分支重新填充。
     */
    private final Set<String> ensuredPayloadIndexes = ConcurrentHashMap.newKeySet();

    QdrantCollectionManager(QdrantClient client, QdrantProperties properties) {
        this(client, properties, Executors.newSingleThreadScheduledExecutor(runnable -> {
            Thread thread = new Thread(runnable, "qdrant-collection-init");
            thread.setDaemon(true);
            return thread;
        }));
    }

    QdrantCollectionManager(QdrantClient client, QdrantProperties properties,
            ScheduledExecutorService retryScheduler) {
        this.client = client;
        this.properties = properties;
        this.retryScheduler = retryScheduler;
    }

    /**
     * 启动时调用一次：连接类失败不阻断启动，改为后台重试；
     * 维度不一致仍在调用线程（主线程）抛出。
     */
    void ensureAtStartup() {
        try {
            ensure();
        } catch (DimensionMismatchException e) {
            throw e;
        } catch (Exception e) {
            if (Thread.currentThread().isInterrupted()) {
                throw e;
            }
            log.warn("Qdrant 集合初始化失败（不阻断启动，{}s 后后台重试）: collection={}, 原因={}",
                    RETRY_INTERVAL_MS / 1000, properties.getCollectionName(), e.toString());
            scheduleRetry();
        }
    }

    /**
     * 幂等初始化：集合不存在时创建，随后校验维度。可安全重复调用。
     */
    void ensure() {
        String collection = properties.getCollectionName();
        long timeout = properties.getInitTimeoutMs() + 1000L;
        try {
            boolean exists = Boolean.TRUE.equals(client.collectionExistsAsync(collection)
                    .get(timeout, TimeUnit.MILLISECONDS));
            if (!exists) {
                createCollection(collection, timeout);
            }
            validateDimension(collection, timeout);
            ensurePayloadIndexes(collection, timeout);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Qdrant 集合初始化被中断: collection=" + collection, e);
        } catch (ExecutionException | TimeoutException e) {
            throw new IllegalStateException("Qdrant 集合初始化失败: collection=" + collection
                    + "，原因=" + reason(e), e);
        }
    }

    private void createCollection(String collection, long timeout)
            throws InterruptedException, ExecutionException, TimeoutException {
        VectorParams vectorParams = VectorParams.newBuilder()
                .setSize(properties.getDimension())
                .setDistance(Distance.Cosine)
                .build();
        client.createCollectionAsync(collection, vectorParams).get(timeout, TimeUnit.MILLISECONDS);
        log.info("Qdrant 集合创建成功: {}, 维度={}, 距离=Cosine",
                collection, properties.getDimension());
    }

    private void validateDimension(String collection, long timeout)
            throws InterruptedException, ExecutionException, TimeoutException {
        Integer actual = readVectorSize(collection, timeout);
        log.info("Qdrant 集合已存在: {}, 配置维度={}, 集合维度={}",
                collection, properties.getDimension(), actual);
        if (actual == null) {
            // 集合已证明存在，此处仅维度不可读：按 fail-fast 处理，不得带病放行
            throw new DimensionMismatchException(String.format(
                    "Qdrant 集合已存在但维度不可读，拒绝静默跳过维度校验：collection=%s。%n"
                            + "请确认 Qdrant 可用后重启；若集合维度与 EMBEDDING_MODEL 的输出不一致，"
                            + "请让 EMBEDDING_DIMENSION（rag.qdrant.dimension）与模型维度一致，"
                            + "或改名 / 重建集合并全量重建索引。",
                    collection));
        }
        if (actual != properties.getDimension()) {
            throw new DimensionMismatchException(String.format(
                    "Qdrant 集合维度与配置不一致：collection=%s, 集合维度=%d, rag.qdrant.dimension=%d。%n"
                            + "请让 EMBEDDING_DIMENSION（rag.qdrant.dimension）与 EMBEDDING_MODEL 的输出维度一致，"
                            + "或改用新集合名 / 重建集合并全量重建索引。",
                    collection, actual, properties.getDimension()));
        }
    }

    /**
     * 幂等创建过滤字段的 keyword payload 索引。
     *
     * <p>已存在的索引由 Qdrant 返回 already-exists 错误：视为成功并记住，
     * 每个字段每个进程只告警/记录一次；其他错误（连接类）沿用 ensure 的
     * 重试语义向上抛出。
     */
    private void ensurePayloadIndexes(String collection, long timeout)
            throws InterruptedException, ExecutionException, TimeoutException {
        for (String field : PAYLOAD_INDEX_FIELDS) {
            String key = collection + '\0' + field;
            if (ensuredPayloadIndexes.contains(key)) {
                continue;
            }
            try {
                client.createPayloadIndexAsync(collection, field, PayloadSchemaType.Keyword,
                        null, false, null, Duration.ofMillis(timeout))
                        .get(timeout, TimeUnit.MILLISECONDS);
                ensuredPayloadIndexes.add(key);
                log.info("Qdrant payload 索引就绪: collection={}, field={}, type=keyword", collection, field);
            } catch (ExecutionException e) {
                if (isAlreadyExists(e)) {
                    ensuredPayloadIndexes.add(key);
                    log.info("Qdrant payload 索引已存在，跳过: collection={}, field={}", collection, field);
                    continue;
                }
                throw e;
            }
        }
    }

    private static boolean isAlreadyExists(ExecutionException e) {
        Throwable cause = e.getCause();
        if (cause instanceof StatusRuntimeException status
                && status.getStatus().getCode() == Status.Code.ALREADY_EXISTS) {
            return true;
        }
        String message = cause == null ? e.getMessage() : cause.getMessage();
        return message != null && message.toLowerCase(Locale.ROOT).contains("already exists");
    }

    private Integer readVectorSize(String collection, long timeout)
            throws InterruptedException, ExecutionException, TimeoutException {
        CollectionInfo info = client.getCollectionInfoAsync(collection)
                .get(timeout, TimeUnit.MILLISECONDS);
        if (!info.hasConfig()) {
            return null;
        }
        CollectionParams params = info.getConfig().getParams();
        if (!params.hasVectorsConfig()) {
            return null;
        }
        VectorsConfig vectorsConfig = params.getVectorsConfig();
        if (vectorsConfig.getConfigCase() != VectorsConfig.ConfigCase.PARAMS) {
            return null;
        }
        long size = vectorsConfig.getParams().getSize();
        return size <= 0L ? null : Math.toIntExact(size);
    }

    private void scheduleRetry() {
        try {
            retryScheduler.schedule(this::retry, RETRY_INTERVAL_MS, TimeUnit.MILLISECONDS);
        } catch (RejectedExecutionException e) {
            log.debug("Qdrant 集合初始化重试调度被拒绝（应用正在关闭）: {}", e.toString());
        }
    }

    private void retry() {
        try {
            ensure();
            log.info("Qdrant 集合初始化重试成功: collection={}", properties.getCollectionName());
        } catch (DimensionMismatchException e) {
            log.error("Qdrant 集合维度不一致，停止后台重试（修复配置后重启）: {}", e.getMessage());
        } catch (Exception e) {
            if (Thread.currentThread().isInterrupted()) {
                log.warn("Qdrant 集合初始化重试被中断，停止重试: {}", e.toString());
                return;
            }
            log.warn("Qdrant 集合初始化重试失败，{}s 后继续: collection={}, 原因={}",
                    RETRY_INTERVAL_MS / 1000, properties.getCollectionName(), e.toString());
            scheduleRetry();
        }
    }

    private static String reason(Exception e) {
        Throwable cause = e.getCause() != null ? e.getCause() : e;
        return cause.toString();
    }

    /**
     * 集合维度与配置不一致：配置错误，必须阻断启动。
     */
    static final class DimensionMismatchException extends IllegalStateException {
        DimensionMismatchException(String message) {
            super(message);
        }
    }
}
