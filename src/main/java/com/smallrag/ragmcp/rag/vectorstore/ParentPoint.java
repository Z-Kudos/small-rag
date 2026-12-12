package com.smallrag.ragmcp.rag.vectorstore;

import java.util.Arrays;
import java.util.Objects;

/**
 * 父块检索结果：按 {@code parent_id} 聚合的独立 point，
 * 带正文与可选向量（用于 MMR；无向量时 MMR 退化为纯相关排序）。
 *
 * <p>向量按值对象处理：构造与读取都做防御性拷贝，相等性按数组内容比较。
 *
 * @param parentId 父块业务 id（子块 metadata.parent_id 的值）
 * @param pointId  底层存储中的 point id（Qdrant / SQLite 均为 UUID 字符串）
 * @param text     父块正文
 * @param vector   父块向量；不可用时为 null
 * @author zjk
 */
public record ParentPoint(String parentId, String pointId, String text, float[] vector) {

    public ParentPoint {
        vector = vector == null ? null : vector.clone();
    }

    @Override
    public float[] vector() {
        return vector == null ? null : vector.clone();
    }

    @Override
    public boolean equals(Object other) {
        if (this == other) {
            return true;
        }
        if (!(other instanceof ParentPoint that)) {
            return false;
        }
        return Objects.equals(parentId, that.parentId)
                && Objects.equals(pointId, that.pointId)
                && Objects.equals(text, that.text)
                && Arrays.equals(vector, that.vector);
    }

    @Override
    public int hashCode() {
        return Objects.hash(parentId, pointId, text, Arrays.hashCode(vector));
    }
}
