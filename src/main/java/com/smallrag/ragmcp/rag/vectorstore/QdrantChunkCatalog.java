package com.smallrag.ragmcp.rag.vectorstore;

import com.smallrag.ragmcp.config.QdrantProperties;
import com.smallrag.ragmcp.rag.RagService;

import io.qdrant.client.QdrantClient;
import io.qdrant.client.grpc.Common.Condition;
import io.qdrant.client.grpc.Common.FieldCondition;
import io.qdrant.client.grpc.Common.Filter;
import io.qdrant.client.grpc.Common.Match;
import io.qdrant.client.grpc.Common.PointId;
import io.qdrant.client.grpc.JsonWithInt.ListValue;
import io.qdrant.client.grpc.JsonWithInt.Struct;
import io.qdrant.client.grpc.JsonWithInt.Value;
import io.qdrant.client.grpc.Points.RetrievedPoint;
import io.qdrant.client.grpc.Points.ScrollPoints;
import io.qdrant.client.grpc.Points.ScrollResponse;
import io.qdrant.client.grpc.Points.WithPayloadSelector;
import lombok.extern.slf4j.Slf4j;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.TimeUnit;

/**
 * Qdrant 实现的 {@link ChunkCatalog}：scroll 全部 point 或带 payload 过滤读出 chunk。
 *
 * @author zjk
 */
@Slf4j
public class QdrantChunkCatalog implements ChunkCatalog {

    private static final int PAGE_SIZE = 256;

    private final QdrantClient client;
    private final QdrantProperties properties;

    public QdrantChunkCatalog(QdrantClient client, QdrantProperties properties) {
        this.client = client;
        this.properties = properties;
    }

    @Override
    public List<ChunkSummary> listChunks(String docId) throws IllegalStateException {
        return scroll(docId == null || docId.isBlank() ? null : keywordFilter(Map.of("doc_id", docId)));
    }

    @Override
    public Optional<ChunkSummary> findByPointId(String pointId) throws IllegalStateException {
        if (pointId == null || pointId.isBlank()) {
            return Optional.empty();
        }
        // 本项目的 point id 恒为规范 UUID 字符串；宽松解析（"1-1-1-1-1"）直接视为未命中，
        // 避免把非规范 id 发给 Qdrant（服务端会以错误响应终止查询）。
        Optional<java.util.UUID> uuid = PointIds.tryParsePointId(pointId);
        if (uuid.isEmpty()) {
            return Optional.empty();
        }
        long timeout = Math.max(1L, properties.getRequestTimeoutMs());
        try {
            List<RetrievedPoint> points = client.retrieveAsync(
                    properties.getCollectionName(),
                    List.of(PointId.newBuilder().setUuid(uuid.get().toString()).build()),
                    true, false, null).get(timeout, TimeUnit.MILLISECONDS);
            if (points == null || points.isEmpty()) {
                return Optional.empty();
            }
            return Optional.ofNullable(toSummary(points.get(0)));
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Qdrant 按 id 读取 chunk 被中断: pointId=" + pointId, e);
        } catch (Exception e) {
            throw new IllegalStateException("Qdrant 按 id 读取 chunk 失败: pointId=" + pointId
                    + "，原因=" + e.getMessage(), e);
        }
    }

    @Override
    public List<ChunkSummary> findByParentId(String parentId) throws IllegalStateException {
        if (parentId == null || parentId.isBlank()) {
            return List.of();
        }
        return scroll(keywordFilter(Map.of("parent_id", parentId)));
    }

    @Override
    public List<ChunkSummary> findByHeadingPath(String docId, String headingPath)
            throws IllegalStateException {
        if (headingPath == null || headingPath.isBlank()) {
            return List.of();
        }
        Map<String, String> conditions = new java.util.LinkedHashMap<>();
        conditions.put("heading_path", headingPath);
        if (docId != null && !docId.isBlank()) {
            conditions.put("doc_id", docId);
        }
        return scroll(keywordFilter(conditions));
    }

    private static Filter keywordFilter(Map<String, String> conditions) {
        Filter.Builder filter = Filter.newBuilder();
        for (Map.Entry<String, String> condition : conditions.entrySet()) {
            filter.addMust(Condition.newBuilder()
                    .setField(FieldCondition.newBuilder()
                            .setKey(condition.getKey())
                            .setMatch(Match.newBuilder().setKeyword(condition.getValue()))));
        }
        return filter.build();
    }

    private List<ChunkSummary> scroll(Filter filter) throws IllegalStateException {
        long timeout = Math.max(1L, properties.getRequestTimeoutMs());
        // 按 pointId 去重：重复 offset 时 Qdrant 可能再次返回同一页，
        // 不能把同一 chunk 消费两次（后续 trim 只保证终止，不保证不重复）
        Map<String, ChunkSummary> result = new java.util.LinkedHashMap<>();
        java.util.Set<PointId> seenOffsets = new java.util.HashSet<>();
        PointId offset = null;
        try {
            do {
                ScrollPoints.Builder request = ScrollPoints.newBuilder()
                        .setCollectionName(properties.getCollectionName())
                        .setLimit(PAGE_SIZE)
                        .setWithPayload(WithPayloadSelector.newBuilder().setEnable(true).build());
                if (filter != null) {
                    request.setFilter(filter);
                }
                if (offset != null) {
                    request.setOffset(offset);
                }
                ScrollResponse response = client.scrollAsync(request.build())
                        .get(timeout, TimeUnit.MILLISECONDS);
                for (RetrievedPoint point : response.getResultList()) {
                    ChunkSummary summary = toSummary(point);
                    if (summary != null) {
                        result.putIfAbsent(summary.pointId(), summary);
                    }
                }
                PointId next = response.hasNextPageOffset() ? response.getNextPageOffset() : null;
                if (next != null && !seenOffsets.add(next)) {
                    // 记录已见 offset：不只防 A→A，也防 A→B→A 的循环永不终止
                    log.warn("scroll offset 重复（循环），停止枚举避免死循环: 集合={}",
                            properties.getCollectionName());
                    break;
                }
                offset = next;
            } while (offset != null);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Qdrant 枚举 chunk 被中断: 集合="
                    + properties.getCollectionName(), e);
        } catch (Exception e) {
            throw new IllegalStateException("Qdrant 枚举 chunk 失败: 集合=" + properties.getCollectionName()
                    + "，原因=" + e.getMessage(), e);
        }
        return new ArrayList<>(result.values());
    }

    private ChunkSummary toSummary(RetrievedPoint point) {
        Map<String, Value> payload = point.getPayloadMap();
        Value content = payload.get(RagService.CONTENT_FIELD);
        if (content == null || !content.hasStringValue()) {
            log.debug("跳过无 content 的 point: {}", point.getId().getUuid());
            return null;
        }
        Map<String, Object> metadata = new HashMap<>();
        for (Map.Entry<String, Value> entry : payload.entrySet()) {
            if (RagService.CONTENT_FIELD.equals(entry.getKey())) {
                continue;
            }
            metadata.put(entry.getKey(), valueToObject(entry.getValue()));
        }
        return new ChunkSummary(point.getId().getUuid(), content.getStringValue(), metadata);
    }

    private static Object valueToObject(Value value) {
        if (value == null) {
            return null;
        }
        return switch (value.getKindCase()) {
            case STRING_VALUE -> value.getStringValue();
            case INTEGER_VALUE -> value.getIntegerValue();
            case DOUBLE_VALUE -> value.getDoubleValue();
            case BOOL_VALUE -> value.getBoolValue();
            case LIST_VALUE -> listToObjects(value.getListValue());
            case STRUCT_VALUE -> structToMap(value.getStructValue());
            default -> null;
        };
    }

    private static List<Object> listToObjects(ListValue list) {
        List<Object> result = new ArrayList<>(list.getValuesCount());
        for (Value item : list.getValuesList()) {
            result.add(valueToObject(item));
        }
        return result;
    }

    private static Map<String, Object> structToMap(Struct struct) {
        Map<String, Object> result = new HashMap<>();
        for (Map.Entry<String, Value> entry : struct.getFieldsMap().entrySet()) {
            result.put(entry.getKey(), valueToObject(entry.getValue()));
        }
        return result;
    }
}
