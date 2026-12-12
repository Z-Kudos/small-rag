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

        assertThat(chunks).isNotEmpty();
        assertThat(chunks).allSatisfy(chunk -> assertThat(TextWeights.weight(chunk)).isLessThanOrEqualTo(18));
        assertThat(String.join("", chunks)).contains("第一段第一句").contains("第三段内容");
    }

    @Test
    void fallsBackToHardSplitWhenNoSeparatorMatches() {
        List<String> chunks = RecursiveTextChunker.chunk("a".repeat(400), 50, 5, List.of("\n\n", "。"));

        assertThat(chunks).hasSizeGreaterThan(1);
        assertThat(chunks).allSatisfy(chunk -> assertThat(TextWeights.weight(chunk)).isLessThanOrEqualTo(50));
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
    }

    @Test
    void blankTextReturnsEmptyList() {
        assertThat(RecursiveTextChunker.chunk("   ", 100, 10, SEPARATORS)).isEmpty();
        assertThat(RecursiveTextChunker.chunk(null, 100, 10, SEPARATORS)).isEmpty();
    }
}
