package com.smallrag.ragmcp.rag.vectorstore;

/**
 * 全量重建后孤儿片段的清理结果。
 *
 * @param parentPoints  扫描到的父块 point 数量
 * @param orphanParents 被判定为孤儿（没有对应子块）并删除的父块数量
 * @param legacyPoints  删除的旧版本片段数（缺少 {@code chunk_type} 但有 {@code doc_id}）；
 *                      Qdrant 在删除前按同一过滤器计数，SQLite 取删除语句的受影响行数
 * @author zjk
 */
public record CleanupResult(int parentPoints, int orphanParents, int legacyPoints) {
}
