package com.smallrag.ragmcp.rag.archive;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 归档记录共用的 metadata 不变量：丢弃 null 键/值、保留插入顺序、不可变封装。
 *
 * <p>{@link ArchivedDocument} 与 {@link ArchivedDocumentSummary} 必须保持一致，
 * 否则索引文件与全文记录对同一篇文档给出不同的元数据。
 *
 * @author zjk
 */
final class ArchiveMetadata {

    private ArchiveMetadata() {
    }

    /**
     * @param metadata 原始元数据，可为 null
     * @return 过滤后的不可变元数据（保留插入顺序）
     */
    static Map<String, String> filter(Map<String, String> metadata) {
        Map<String, String> filtered = new LinkedHashMap<>();
        if (metadata != null) {
            metadata.forEach((key, value) -> {
                if (key != null && value != null) {
                    filtered.put(key, value);
                }
            });
        }
        return Collections.unmodifiableMap(filtered);
    }
}
