package com.smallrag.ragmcp.rag.vectorstore;

/**
 * 全量重建后孤儿片段的清理结果。
 *
 * @param parentPoints  扫描到的父块 point 数量：双后端统一为可解析为 UUID 的父块数
 *                      （Qdrant 跳过非 UUID 父块并告警；SQLite 只计 UUID 可解析行——
 *                      存量非 UUID 父块行不计入，但 SQLite 孤儿删除仍按行删除）
 * @param orphanParents 被判定为孤儿（没有对应子块）并删除的父块数量
 * @param legacyPoints  删除的旧版本片段数：{@code chunk_type} 缺失 / null 且有 {@code doc_id}。
 *                      两个后端都按 Qdrant {@code IsEmpty} 语义判定：空字符串不算 empty
 *                      （{@code chunk_type=""} 保留，{@code doc_id=""} 视为存在并删除）。
 *                      Qdrant 先计数后删除、SQLite 取 DELETE 受影响行数，并发写入下都是近似值
 * @author zjk
 */
public record CleanupResult(int parentPoints, int orphanParents, int legacyPoints) {
}
