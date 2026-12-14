package com.smallrag.ragmcp.rag.vectorstore;

import java.util.Map;

/**
 * 一个 chunk 的存储无关摘要：id（point UUID）、正文与 metadata（含链引用与图结构字段）。
 *
 * @param pointId  底层 point id（Qdrant 为 UUID 字符串；SQLite 为确定性 UUID 字符串）
 * @param text     chunk 正文（不含运行时前置信息）
 * @param metadata chunk metadata（doc_id / chunk_type / parent_id / heading_path / chunk_index / links ...）；
 *                 防御性拷贝：顶层 Map 不可变，整数标量统一为 Long、浮点标量统一为 Double；
 *                 null 归一为空 Map。嵌套集合不递归冻结也不递归归一（值可能是任意 JSON 结构）
 * @author zjk
 */
public record ChunkSummary(String pointId, String text, Map<String, Object> metadata) {

    public ChunkSummary {
        // 不用 Map.copyOf：metadata 值可能为 null（如 Qdrant 的 KIND_NOT_SET），copyOf 会抛 NPE
        metadata = metadata == null ? Map.of() : MetadataValues.normalizedCopy(metadata);
    }
}
