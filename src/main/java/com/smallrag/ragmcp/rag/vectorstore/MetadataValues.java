package com.smallrag.ragmcp.rag.vectorstore;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * metadata 数值归一：整数族统一为 {@link Long}、浮点统一为 {@link Double}。
 *
 * <p>同一片段在两个后端的 metadata 类型必须一致才能用 {@code equals} 比较：
 * Qdrant 的 protobuf payload 只有 long/double，而 SQLite 的 Jackson 解析对小整数
 * 给 {@link Integer}、对 float 给 {@link Float}。
 *
 * @author zjk
 */
final class MetadataValues {

    private MetadataValues() {
    }

    /**
     * @param value 任意 metadata 值
     * @return Integer/Short/Byte/Long → Long，Float/Double → Double，其余原样
     */
    static Object normalizeScalar(Object value) {
        if (value instanceof Integer || value instanceof Short
                || value instanceof Byte || value instanceof Long) {
            return ((Number) value).longValue();
        }
        if (value instanceof Float || value instanceof Double) {
            return ((Number) value).doubleValue();
        }
        return value;
    }

    /**
     * 顶层归一 + 不可变拷贝；值可以为 null（Qdrant 的 KIND_NOT_SET），
     * 因此不能用 {@link Map#copyOf}。嵌套集合不递归处理。
     *
     * @param metadata 原始 metadata，不得为 null
     * @return 不可变副本
     */
    static Map<String, Object> normalizedCopy(Map<String, Object> metadata) {
        Map<String, Object> copy = new LinkedHashMap<>(metadata.size());
        metadata.forEach((key, value) -> copy.put(key, normalizeScalar(value)));
        return Collections.unmodifiableMap(copy);
    }
}
