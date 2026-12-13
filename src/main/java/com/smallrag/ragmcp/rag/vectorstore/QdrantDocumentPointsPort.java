package com.smallrag.ragmcp.rag.vectorstore;

import com.smallrag.ragmcp.config.QdrantProperties;
import com.smallrag.ragmcp.rag.chunking.ChunkingService;
import io.qdrant.client.PointIdFactory;
import io.qdrant.client.QdrantClient;
import io.qdrant.client.grpc.Common.Condition;
import io.qdrant.client.grpc.Common.FieldCondition;
import io.qdrant.client.grpc.Common.Filter;
import io.qdrant.client.grpc.Common.Match;
import io.qdrant.client.grpc.Common.PointId;
import io.qdrant.client.grpc.JsonWithInt.Value;
import io.qdrant.client.grpc.Points.RetrievedPoint;
import io.qdrant.client.grpc.Points.ScrollPoints;
import io.qdrant.client.grpc.Points.ScrollResponse;
import io.qdrant.client.grpc.Points.VectorsOutput;
import io.qdrant.client.grpc.Points.WithPayloadSelector;
import com.smallrag.ragmcp.rag.RagService;
import lombok.extern.slf4j.Slf4j;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

/**
 * Qdrant 实现的 {@link DocumentPointsPort}：直接使用 gRPC 客户端做
 * 枚举、删除、按 id 取回父块与孤儿片段清理。
 *
 * <p>这些操作 {@code VectorStore} 接口表达不了，故保留原生路径；
 * 切换为 SQLite 后端时由对应实现替代，对 {@code RagService} 无感知。
 *
 * @author zjk
 */
@Slf4j
public class QdrantDocumentPointsPort implements DocumentPointsPort {

    /** 单次 gRPC 请求的 id 数上限：与 SQLite 实现的批大小对齐，避免超大文档超过消息上限。 */
    private static final int BATCH_SIZE = 500;

    private final QdrantClient qdrantClient;
    private final QdrantProperties properties;

    public QdrantDocumentPointsPort(QdrantClient qdrantClient, QdrantProperties properties) {
        this.qdrantClient = qdrantClient;
        this.properties = properties;
    }

    /** {@inheritDoc} */
    @Override
    public Optional<Set<String>> findPointIds(String docId) {
        // 端口契约：null / 空白 docId 返回空集，不查库（否则 protobuf 会 NPE 并被吞成 empty）
        if (docId == null || docId.isBlank()) {
            return Optional.of(Set.of());
        }
        long timeout = Math.max(1L, properties.getRequestTimeoutMs());
        try {
            Set<String> ids = new HashSet<>();
            PointId offset = null;
            Set<PointId> seenOffsets = new HashSet<>();
            do {
                ScrollPoints.Builder request = ScrollPoints.newBuilder()
                        .setCollectionName(properties.getCollectionName())
                        .setFilter(Filter.newBuilder()
                                .addMust(Condition.newBuilder()
                                        .setField(FieldCondition.newBuilder()
                                                .setKey("doc_id")
                                                .setMatch(Match.newBuilder().setKeyword(docId))))
                                .build())
                        .setLimit(256)
                        .setWithPayload(WithPayloadSelector.newBuilder().setEnable(false).build());
                if (offset != null) {
                    request.setOffset(offset);
                }
                ScrollResponse response = qdrantClient.scrollAsync(request.build())
                        .get(timeout, TimeUnit.MILLISECONDS);
                for (RetrievedPoint point : response.getResultList()) {
                    ids.add(point.getId().getUuid());
                }
                PointId next = response.hasNextPageOffset() ? response.getNextPageOffset() : null;
                if (next != null && !seenOffsets.add(next)) {
                    // 记录已见 offset：不只防 A→A，也防 A→B→A 的循环永不终止。
                    // 枚举旧 id 失败由外层捕获走空集回退（先删后写），优于截断集驱动删除
                    throw new IllegalStateException("scroll offset 重复（循环），中止枚举: 集合="
                            + properties.getCollectionName());
                }
                offset = next;
            } while (offset != null);
            return Optional.of(ids);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            log.debug("读取文档旧片段 point id 被中断，回退为先删后写: docId={}", docId);
            return Optional.empty();
        } catch (Exception e) {
            log.debug("读取文档旧片段 point id 失败，回退为先删后写: docId={}, 原因={}",
                    docId, e.toString());
            return Optional.empty();
        }
    }

    /** {@inheritDoc} */
    @Override
    public void deletePoints(Set<String> pointIds) throws IllegalStateException {
        if (pointIds == null || pointIds.isEmpty()) {
            return;
        }
        // 契约：元素必须是规范 UUID；非法元素抛 IllegalArgumentException（与 SQLite 实现一致），
        // 且必须在访问后端之前失败。
        List<PointId> ids = pointIds.stream()
                .map(id -> PointIdFactory.id(PointIds.parsePointId(id)))
                .toList();
        long timeout = Math.max(1L, properties.getRequestTimeoutMs());
        try {
            for (int from = 0; from < ids.size(); from += BATCH_SIZE) {
                List<PointId> batch = ids.subList(from, Math.min(ids.size(), from + BATCH_SIZE));
                qdrantClient.deleteAsync(properties.getCollectionName(), batch)
                        .get(timeout, TimeUnit.MILLISECONDS);
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("删除旧片段被中断: " + pointIds.size(), e);
        } catch (Exception e) {
            throw new IllegalStateException("删除旧片段失败: " + pointIds.size(), e);
        }
    }

    /** {@inheritDoc} */
    @Override
    public CleanupResult cleanupOrphans() throws IllegalStateException {
        String collection = properties.getCollectionName();
        long timeout = Math.max(1L, properties.getRequestTimeoutMs());

        // 旧版本片段：有 doc_id 但没有 chunk_type，无法被 rag_rebuild 的类型过滤命中
        Filter legacy = Filter.newBuilder()
                .addMust(Condition.newBuilder().setIsEmpty(
                        io.qdrant.client.grpc.Common.IsEmptyCondition.newBuilder()
                                .setKey(ChunkingService.FIELD_CHUNK_TYPE)))
                .addMustNot(Condition.newBuilder().setIsEmpty(
                        io.qdrant.client.grpc.Common.IsEmptyCondition.newBuilder()
                                .setKey("doc_id")))
                .build();
        int legacyPoints = countPoints(collection, legacy, timeout);
        try {
            qdrantClient.deleteAsync(collection, legacy).get(timeout, TimeUnit.MILLISECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("清理旧版本片段被中断: " + collection, e);
        } catch (Exception e) {
            throw new IllegalStateException("清理旧版本片段失败: " + collection, e);
        }

        Map<UUID, String> parents = new LinkedHashMap<>();
        Set<String> liveParentIds = new HashSet<>();
        Filter typed = Filter.newBuilder()
                .addShould(Condition.newBuilder().setField(FieldCondition.newBuilder()
                        .setKey(ChunkingService.FIELD_CHUNK_TYPE)
                        .setMatch(Match.newBuilder().setKeyword(ChunkingService.CHUNK_TYPE_PARENT))))
                .addShould(Condition.newBuilder().setField(FieldCondition.newBuilder()
                        .setKey(ChunkingService.FIELD_CHUNK_TYPE)
                        .setMatch(Match.newBuilder().setKeyword(ChunkingService.CHUNK_TYPE_CHILD))))
                .addShould(Condition.newBuilder().setField(FieldCondition.newBuilder()
                        .setKey(ChunkingService.FIELD_CHUNK_TYPE)
                        .setMatch(Match.newBuilder().setKeyword(ChunkingService.CHUNK_TYPE_CHUNK))))
                .build();
        WithPayloadSelector include = WithPayloadSelector.newBuilder()
                .setInclude(io.qdrant.client.grpc.Points.PayloadIncludeSelector.newBuilder()
                        .addFields(ChunkingService.FIELD_CHUNK_TYPE)
                        .addFields(ChunkingService.FIELD_PARENT_ID))
                .build();
        PointId offset = null;
        Set<PointId> seenOffsets = new HashSet<>();
        do {
            ScrollPoints.Builder request = ScrollPoints.newBuilder()
                    .setCollectionName(collection)
                    .setFilter(typed)
                    .setLimit(256)
                    .setWithPayload(include);
            if (offset != null) {
                request.setOffset(offset);
            }
            ScrollResponse response;
            try {
                response = qdrantClient.scrollAsync(request.build())
                        .get(timeout, TimeUnit.MILLISECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException("扫描孤儿父块被中断: " + collection, e);
            } catch (Exception e) {
                throw new IllegalStateException("扫描孤儿父块失败: " + collection, e);
            }
            for (RetrievedPoint point : response.getResultList()) {
                Map<String, Value> payload = point.getPayloadMap();
                String type = valueOf(payload.get(ChunkingService.FIELD_CHUNK_TYPE));
                String parentId = valueOf(payload.get(ChunkingService.FIELD_PARENT_ID));
                if (ChunkingService.CHUNK_TYPE_PARENT.equals(type)) {
                    String uuid = point.getId().getUuid();
                    try {
                        parents.put(UUID.fromString(uuid), parentId);
                    } catch (IllegalArgumentException e) {
                        // 旧数据/numeric point id：跳过而非以非契约异常中断清理
                        log.warn("跳过非 UUID 父块 point id，无法参与孤儿判定: {}", uuid);
                    }
                } else if (parentId != null) {
                    liveParentIds.add(parentId);
                }
            }
            PointId next = response.hasNextPageOffset() ? response.getNextPageOffset() : null;
            if (next != null && !seenOffsets.add(next)) {
                // 截断扫描会误判孤儿父块，中止清理（已删 legacy 行除外）优于误删存活父块；
                // 记录已见 offset 同时防住 A→B→A 的循环。
                throw new IllegalStateException("scroll offset 重复（循环），中止孤儿清理避免误删: 集合="
                        + properties.getCollectionName());
            }
            offset = next;
        } while (offset != null);

        List<PointId> orphans = new ArrayList<>();
        for (Map.Entry<UUID, String> entry : parents.entrySet()) {
            String parentId = entry.getValue();
            if (parentId == null || parentId.isBlank() || !liveParentIds.contains(parentId)) {
                orphans.add(PointIdFactory.id(entry.getKey()));
            }
        }
        // 与 deletePoints / fetchParents 相同的批量上限：孤儿数量大时避免单条 gRPC 消息超限
        for (int from = 0; from < orphans.size(); from += BATCH_SIZE) {
            List<PointId> batch = orphans.subList(from, Math.min(orphans.size(), from + BATCH_SIZE));
            try {
                qdrantClient.deleteAsync(collection, batch).get(timeout, TimeUnit.MILLISECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException("删除孤儿父块被中断: " + orphans.size(), e);
            } catch (Exception e) {
                throw new IllegalStateException("删除孤儿父块失败: " + orphans.size(), e);
            }
        }
        log.info("孤儿片段清理完成: legacyPoints={}, parents={}, orphanParents={}",
                legacyPoints, parents.size(), orphans.size());
        return new CleanupResult(parents.size(), orphans.size(), legacyPoints);
    }

    /** {@inheritDoc} */
    @Override
    public Map<String, ParentPoint> fetchParents(Set<String> parentIds) {
        if (parentIds == null || parentIds.isEmpty()) {
            return Map.of();
        }
        Map<UUID, String> uuidToParent = new HashMap<>();
        List<PointId> pointIds = new ArrayList<>(parentIds.size());
        for (String parentId : parentIds) {
            UUID uuid = PointIds.parentPointUuid(parentId);
            uuidToParent.put(uuid, parentId);
            pointIds.add(PointIdFactory.id(uuid));
        }
        try {
            Map<String, ParentPoint> result = new HashMap<>();
            for (int from = 0; from < pointIds.size(); from += BATCH_SIZE) {
                List<PointId> batch = pointIds.subList(from,
                        Math.min(pointIds.size(), from + BATCH_SIZE));
                List<RetrievedPoint> points = qdrantClient
                        .retrieveAsync(properties.getCollectionName(), batch, true, true, null)
                        .get(Math.max(1L, properties.getRequestTimeoutMs()), TimeUnit.MILLISECONDS);
                collectParents(points, uuidToParent, result);
            }
            return result;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            log.warn("父块独立 point 取回被中断，回退为子块结果");
            return Map.of();
        } catch (Exception e) {
            log.warn("父块独立 point 取回失败，回退为子块结果: {}", e.toString());
            return Map.of();
        }
    }

    private static void collectParents(List<RetrievedPoint> points, Map<UUID, String> uuidToParent,
            Map<String, ParentPoint> result) {
        for (RetrievedPoint point : points) {
            UUID uuid;
            try {
                uuid = UUID.fromString(point.getId().getUuid());
            } catch (IllegalArgumentException e) {
                log.warn("跳过非 UUID 父块 point id: {}", point.getId().getUuid());
                continue;
            }
            String parentId = uuidToParent.get(uuid);
            if (parentId == null) {
                continue;
            }
            Value content = point.getPayloadMap().get(RagService.CONTENT_FIELD);
            if (content == null || content.getStringValue().isBlank()) {
                continue;
            }
            result.put(parentId, new ParentPoint(parentId, point.getId().getUuid(),
                    content.getStringValue(), extractVector(point.getVectors())));
        }
    }

    /**
     * 用 scroll 统计过滤器命中的 point 数（只取 id，不取 payload）。
     */
    private int countPoints(String collection, Filter filter, long timeout)
            throws IllegalStateException {
        int count = 0;
        PointId offset = null;
        Set<PointId> seenOffsets = new HashSet<>();
        try {
            do {
                ScrollPoints.Builder request = ScrollPoints.newBuilder()
                        .setCollectionName(collection)
                        .setFilter(filter)
                        .setLimit(256)
                        .setWithPayload(WithPayloadSelector.newBuilder().setEnable(false).build());
                if (offset != null) {
                    request.setOffset(offset);
                }
                ScrollResponse response = qdrantClient.scrollAsync(request.build())
                        .get(timeout, TimeUnit.MILLISECONDS);
                count += response.getResultCount();
                PointId next = response.hasNextPageOffset() ? response.getNextPageOffset() : null;
                if (next != null && !seenOffsets.add(next)) {
                    throw new IllegalStateException("scroll offset 重复（循环），中止孤儿清理避免误删: 集合="
                            + collection);
                }
                offset = next;
            } while (offset != null);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("统计旧版本片段被中断: " + collection, e);
        } catch (IllegalStateException e) {
            throw e;
        } catch (Exception e) {
            throw new IllegalStateException("统计旧版本片段失败: " + collection, e);
        }
        return count;
    }

    private static String valueOf(Value value) {
        return value == null || value.getStringValue().isBlank() ? null : value.getStringValue();
    }

    /**
     * 从 RetrievedPoint 提取稠密向量；无向量或非稠密时返回 null（MMR 退化为纯相关排序）。
     */
    private static float[] extractVector(VectorsOutput vectors) {
        if (vectors == null || !vectors.hasVector()) {
            return null;
        }
        List<Float> data = vectors.getVector().hasDense()
                ? vectors.getVector().getDense().getDataList()
                : vectors.getVector().getDataList();
        if (data == null || data.isEmpty()) {
            return null;
        }
        float[] result = new float[data.size()];
        for (int i = 0; i < data.size(); i++) {
            result[i] = data.get(i);
        }
        return result;
    }
}
