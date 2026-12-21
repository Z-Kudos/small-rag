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
import io.qdrant.client.grpc.Points.WithPayloadSelector;
import lombok.extern.slf4j.Slf4j;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

/**
 * Qdrant 实现的 {@link ChunkCatalog}：scroll 全部 point 或带 payload 过滤读出 chunk。
 *
 * @author zjk
 */
@Slf4j
public class QdrantChunkCatalog implements ChunkCatalog {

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
        Optional<UUID> uuid = PointIds.tryParsePointId(pointId);
        if (uuid.isEmpty()) {
            return Optional.empty();
        }
        long timeout = Math.max(1L, properties.getRequestTimeoutMs());
        try {
            List<RetrievedPoint> points = QdrantFutures.await(client.retrieveAsync(
                    properties.getCollectionName(),
                    List.of(PointId.newBuilder().setUuid(uuid.get().toString()).build()),
                    true, false, null), timeout);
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
        Map<String, String> conditions = new LinkedHashMap<>();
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
        // 不能把同一 chunk 消费两次（分页 helper 只保证终止，不保证不重复）
        Map<String, ChunkSummary> result = new LinkedHashMap<>();
        ScrollPoints.Builder base = ScrollPoints.newBuilder()
                .setCollectionName(properties.getCollectionName())
                .setLimit(QdrantScrolls.DEFAULT_PAGE_SIZE)
                .setWithPayload(WithPayloadSelector.newBuilder().setEnable(true).build());
        if (filter != null) {
            base.setFilter(filter);
        }
        boolean completed;
        try {
            completed = QdrantScrolls.paginate(base.build(),
                    request -> QdrantFutures.await(client.scrollAsync(request), timeout),
                    response -> {
                        for (RetrievedPoint point : response.getResultList()) {
                            ChunkSummary summary = toSummary(point);
                            if (summary != null) {
                                result.putIfAbsent(summary.pointId(), summary);
                            }
                        }
                    });
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Qdrant 枚举 chunk 被中断: 集合="
                    + properties.getCollectionName(), e);
        } catch (Exception e) {
            throw new IllegalStateException("Qdrant 枚举 chunk 失败: 集合=" + properties.getCollectionName()
                    + "，原因=" + e.getMessage(), e);
        }
        if (!completed) {
            // 与 ChunkCatalog 契约一致：读取失败必须显式失败，不能把截断结果伪装成完整结果
            // （图查询 / 标签统计会基于不完整数据给出看似正常的结果）。
            // 放在 try/catch 之外（F-8-5）：否则会被下面的 catch (Exception) 二次包装成“枚举失败”。
            throw new IllegalStateException("scroll offset 重复（循环），中止枚举: 集合="
                    + properties.getCollectionName());
        }
        return new ArrayList<>(result.values());
    }

    private ChunkSummary toSummary(RetrievedPoint point) {
        // numeric point id 的 getUuid() 是空串：产出空 pointId 会让图节点 / 编辑目标指向不存在的 id
        Optional<UUID> pointId = point.getId().hasUuid()
                ? PointIds.tryParsePointId(point.getId().getUuid())
                : Optional.empty();
        if (pointId.isEmpty()) {
            log.debug("跳过非 UUID point id: case={}", point.getId().getPointIdOptionsCase());
            return null;
        }
        Map<String, Value> payload = point.getPayloadMap();
        Value content = payload.get(RagService.CONTENT_FIELD);
        if (content == null || !content.hasStringValue()) {
            log.debug("跳过无 content 的 point: {}", pointId.get());
            return null;
        }
        Map<String, Object> metadata = new HashMap<>();
        for (Map.Entry<String, Value> entry : payload.entrySet()) {
            if (RagService.CONTENT_FIELD.equals(entry.getKey())) {
                continue;
            }
            metadata.put(entry.getKey(), valueToObject(entry.getValue()));
        }
        return new ChunkSummary(pointId.get().toString(), content.getStringValue(), metadata);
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
