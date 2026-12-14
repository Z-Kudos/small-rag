package com.smallrag.ragmcp.rag.vectorstore;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * {@link ParentPoint} 的值语义：数组内容的相等性/哈希与防御性拷贝。
 *
 * @author zjk
 */
class ParentPointTest {

    @Test
    void equalsAndHashCodeCompareVectorContents() {
        ParentPoint first = new ParentPoint("p", "pt", "正文", new float[] {1f, 2f});
        ParentPoint same = new ParentPoint("p", "pt", "正文", new float[] {1f, 2f});
        ParentPoint different = new ParentPoint("p", "pt", "正文", new float[] {1f, 3f});

        // 区分度：改用 == 比较数组时 same 断言失败
        assertThat(first).isEqualTo(same).hasSameHashCodeAs(same);
        assertThat(first).isNotEqualTo(different);
    }

    @Test
    void nullAndEmptyVectorsHaveDistinctEquality() {
        ParentPoint noVector = new ParentPoint("p", "pt", "正文", null);
        ParentPoint emptyVector = new ParentPoint("p", "pt", "正文", new float[0]);

        assertThat(noVector).isEqualTo(new ParentPoint("p", "pt", "正文", null));
        assertThat(emptyVector).isEqualTo(new ParentPoint("p", "pt", "正文", new float[0]));
        assertThat(noVector).isNotEqualTo(emptyVector);
    }

    @Test
    void vectorIsCopiedOnConstructionAndAccess() {
        float[] source = {1f, 2f};
        ParentPoint point = new ParentPoint("p", "pt", "正文", source);

        source[0] = 9f;
        assertThat(point.vector()).containsExactly(1f, 2f);

        float[] returned = point.vector();
        returned[0] = 7f;
        // 区分度：返回内部数组时第二次读取会看到 7f
        assertThat(point.vector()).containsExactly(1f, 2f);
        assertThat(new ParentPoint("p", "pt", "正文", null).vector()).isNull();
    }
}
