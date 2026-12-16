package com.smallrag.ragmcp.rag.chunking;

import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * @author zjk
 */
class RecursiveTextChunkerTest {

    private static final List<String> SEPARATORS = List.of("\n\n", "\n", "。", "！", "？", "，", " ");

    @Test
    void prefersParagraphAndSentenceBoundaries() {
        String text = "第一段第一句。第一段第二句。\n\n第二段第一句。第二段第二句。\n\n第三段内容。";

        List<String> chunks = RecursiveTextChunker.chunk(text, 18, 3, SEPARATORS);

        // 精确分块：优先在段落边界切，其次句子边界，并保留 3 个当量的重叠
        assertThat(chunks).containsExactly(
                "第一段第一句。第一段第二句。\n\n",
                "句。\n\n第二段第一句。第二段第二句。\n\n",
                "句。\n\n第三段内容。");
        assertThat(chunks).allSatisfy(chunk -> assertThat(TextWeights.weight(chunk)).isLessThanOrEqualTo(18));
    }

    @Test
    void fallsBackToHardSplitWhenNoSeparatorMatches() {
        String text = "a".repeat(400);
        List<String> chunks = RecursiveTextChunker.chunk(text, 50, 0, List.of("\n\n", "。"));

        // 无分隔符可用时只能硬切：不丢字符、不重复字符。ASCII 权重 0.25 → 每块 200 字符（50 当量）
        assertThat(chunks).hasSize(2);
        assertThat(String.join("", chunks)).isEqualTo(text);
        assertThat(chunks).allSatisfy(chunk ->
                assertThat(TextWeights.weight(chunk)).isLessThanOrEqualTo(50));
    }

    @Test
    void keepsSpacesWhenSplittingEnglishText() {
        List<String> chunks = RecursiveTextChunker.chunk(
                "alpha beta gamma delta epsilon zeta eta theta", 5, 5, List.of(" "));

        assertThat(chunks).isNotEmpty();
        assertThat(chunks.get(0)).contains("alpha beta");
        assertThat(String.join("", chunks)).doesNotContain("betagamma").doesNotContain("deltaepsilon");
    }

    @Test
    void overlapIsMeasuredInFullWidthEquivalents() {
        String text = "aaaa bbbb cccc dddd eeee ffff gggg hhhh iiii jjjj kkkk llll";

        List<String> chunks = RecursiveTextChunker.chunk(text, 10, 2, List.of(" "));

        assertThat(chunks).hasSizeGreaterThan(1);
        String previous = chunks.get(0);
        String expectedOverlap = previous.substring(
                TextWeights.fitCharsBefore(previous, previous.length(), 2));
        assertThat(TextWeights.weight(expectedOverlap)).isEqualTo(2.0);
        assertThat(chunks.get(1)).startsWith(expectedOverlap);
    }

    @Test
    void blankPiecesStayAttachedToPreviousPart() {
        String text = "aaaa\n\n\n\nbbbb";

        List<String> chunks = RecursiveTextChunker.chunk(text, 2, 0, List.of("\n\n"));

        assertThat(chunks).hasSizeGreaterThan(1);
        // 区分度：旧实现丢弃纯空白片段，拼接后只剩一个空行
        assertThat(String.join("", chunks)).isEqualTo(text);
        assertThat(chunks).allSatisfy(chunk ->
                assertThat(TextWeights.weight(chunk)).isLessThanOrEqualTo(2));
    }

    @Test
    void whitespacePiecesStayAttachedInOrderWithoutExceedingSize() {
        String text = "ab。\n\ncdef";

        // 同一输入覆盖两条路径：merge 中的独立空白片段，以及递归拆分时首片段是纯空白
        // （addPart 在 parts 为空时保留）；空白必须并入相邻块，不能单独成块也不能被丢弃
        List<String> chunks = RecursiveTextChunker.chunk(text, 1, 0, List.of("。", "\n\n"));

        // 区分度：旧实现 merge 直接丢弃独立空白片段，join 变成 ab。cdef
        assertThat(String.join("", chunks)).isEqualTo(text);
        assertThat(chunks).noneMatch(String::isBlank);
        assertThat(chunks).anyMatch(chunk -> chunk.contains("\n\n"));
        // 空白并入也必须受 size 约束：旧实现会产出 "。\n\n"（权重 1.5 > 1）
        assertThat(chunks).allSatisfy(chunk ->
                assertThat(TextWeights.weight(chunk)).isLessThanOrEqualTo(1));
    }

    @Test
    void hardSplitFallbackKeepsLeadingWhitespace() {
        String text = "a。\tbbbbbbbbbb";

        List<String> chunks = RecursiveTextChunker.chunk(text, 2, 0, List.of("。"));

        // 区分度：旧兜底走 TextChunker.chunk，strip 掉递归片段的前导 tab
        assertThat(String.join("", chunks)).isEqualTo(text);
        assertThat(chunks).allSatisfy(chunk ->
                assertThat(TextWeights.weight(chunk)).isLessThanOrEqualTo(2));
    }

    @Test
    void nullSeparatorsFallBackToHardSplit() {
        // F-6-9：separators=null 与空列表同一口径（硬切）——删除 null 守卫会 NPE
        String text = "a".repeat(400);

        List<String> chunks = RecursiveTextChunker.chunk(text, 50, 0, null);

        assertThat(chunks).hasSize(2);
        assertThat(String.join("", chunks)).isEqualTo(text);
        assertThat(chunks).allSatisfy(chunk ->
                assertThat(TextWeights.weight(chunk)).isLessThanOrEqualTo(50));
    }

    @Test
    void nullAndEmptySeparatorElementsAreSkipped() {
        // F-6-9：列表含 null/空串元素时跳过并继续用后续分隔符（删除判空守卫会 NPE 或死循环）
        String text = "甲句内容。乙句内容。丙句内容。丁句内容。";
        List<String> separators = java.util.Arrays.asList(null, "", "。");

        List<String> chunks = RecursiveTextChunker.chunk(text, 10, 0, separators);

        assertThat(String.join("", chunks)).isEqualTo(text);
        assertThat(chunks).allSatisfy(chunk ->
                assertThat(TextWeights.weight(chunk)).isLessThanOrEqualTo(10));
        // T5 复核 M2：精确块列表锁定“跳过 null/空串后确实按 。 切分”；
        // size=10、每句 5 当量，贪心合并恰好两句一块，纯硬切实现会产出
        // “甲句内容。乙句内”这类 10 当量跨句块，与此列表不符
        assertThat(chunks).containsExactly("甲句内容。乙句内容。", "丙句内容。丁句内容。");
    }

    @Test
    void blankTextReturnsEmptyList() {
        assertThat(RecursiveTextChunker.chunk("   ", 100, 10, SEPARATORS)).isEmpty();
        assertThat(RecursiveTextChunker.chunk(null, 100, 10, SEPARATORS)).isEmpty();
    }
}
