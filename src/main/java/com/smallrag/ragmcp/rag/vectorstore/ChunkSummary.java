package com.smallrag.ragmcp.rag.vectorstore;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 一个 chunk 的存储无关摘要：id（point UUID）、正文与 metadata（含链引用与图结构字段）。
 *
 * @param pointId  底层 point id（Qdrant 为 UUID 字符串；SQLite 为确定性 UUID 字符串）
 * @param text     chunk 正文（不含运行时前置信息）
 * @param metadata chunk metadata（doc_id / chunk_type / parent_id / heading_path / chunk_index / links ...）；
 *                 防御性拷贝：顶层 Map 不可变，数值标量统一为 Long；
 *                 null 归一为空 Map。嵌套集合不递归冻结（值可能是任意 JSON 结构）
 * @author zjk
 */
public record ChunkSummary(String pointId, String text, Map<String, Object> metadata) {

    public ChunkSummary {
        // 不用 Map.copyOf：metadata 值可能为 null（如 Qdrant 的 KIND_NOT_SET），copyOf 会抛 NPE
        metadata = metadata == null ? Map.of() : normalizedCopy(metadata);
    }

    /**
     * 顶层不可变拷贝，并把 Integer/Short/Byte 统一为 Long：Qdrant 的 INTEGER_VALUE 是 long，
     * 而 SQLite 的 Jackson 解析对小整数给 Integer，不归一会让同一片段在两个后端不相等。
     */
    private static Map<String, Object> normalizedCopy(Map<String, Object> metadata) {
        Map<String, Object> copy = new LinkedHashMap<>(metadata.size());
        metadata.forEach((key, value) -> copy.put(key, value instanceof Integer || value instanceof Short
                || value instanceof Byte ? ((Number) value).longValue() : value));
        return Collections.unmodifiableMap(copy);
    }
}
