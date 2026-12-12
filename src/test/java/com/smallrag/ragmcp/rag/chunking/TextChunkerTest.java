package com.smallrag.ragmcp.rag.chunking;

import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * @author zjk
 */
class TextChunkerTest {

    @Test
    void splitsWithConfiguredSizeAndOverlap() {
        assertThat(TextChunker.chunk("字".repeat(2000), 800, 100))
                .hasSize(3)
                .allSatisfy(chunk -> assertThat(TextWeights.weight(chunk)).isLessThanOrEqualTo(800));
    }

    @Test
    void englishCharactersWeightQuarterSoSameConfigYieldsFewerChunks() {
        // 8000 个拉丁字符权重 2000，与 2000 个中文字符等价
        assertThat(TextChunker.chunk("a".repeat(8000), 800, 100))
                .hasSize(3)
                .allSatisfy(chunk -> assertThat(TextWeights.weight(chunk)).isLessThanOrEqualTo(800));
        assertThat(TextChunker.chunk("字".repeat(800), 800, 100)).hasSize(1);
    }

    @Test
    void englishHardCutSnapsToWordBoundary() {
        String text = "alpha ".repeat(200).strip();

        List<String> chunks = TextChunker.chunk(text, 100, 0);

        assertThat(chunks).hasSizeGreaterThan(1);
        assertThat(chunks).allSatisfy(chunk -> assertThat(TextWeights.weight(chunk)).isLessThanOrEqualTo(100));
        // 除最后一块外，切点都落在空白边界，不切断单词
        for (int i = 0; i < chunks.size() - 1; i++) {
            assertThat(chunks.get(i)).endsWith(" ");
        }
    }

    @Test
    void overlapGreaterThanSizeFallsBackToTenPercent() {
        assertThat(TextChunker.chunk("字".repeat(1000), 100, 200))
                .hasSizeGreaterThan(1);
    }

    @Test
    void blankTextReturnsEmptyList() {
        assertThat(TextChunker.chunk("   ", 800, 100)).isEmpty();
        assertThat(TextChunker.chunk(null, 800, 100)).isEmpty();
    }

    @Test
    void fitCharsFromOffsetMatchesSubstring() {
        String full = "abc 向量数据库 def，长文本内容";

        for (double maxWeight : new double[] { 0.5d, 1d, 2.5d, 4d, 100d }) {
            assertThat(TextWeights.fitChars(full, 3, maxWeight))
                    .isEqualTo(TextWeights.fitChars(full.substring(3), maxWeight));
        }
    }

    @Test
    void chunkWindowNormalizesSizeAndOverlap() {
        assertThat(ChunkWindow.normalizeSize(-3)).isEqualTo(1);
        assertThat(ChunkWindow.normalizeSize(0)).isEqualTo(1);
        assertThat(ChunkWindow.normalizeSize(80)).isEqualTo(80);

        assertThat(ChunkWindow.normalizeOverlap(100, -5)).isZero();
        assertThat(ChunkWindow.normalizeOverlap(100, 50)).isEqualTo(50);
        // overlap >= size 回落到 size/10
        assertThat(ChunkWindow.normalizeOverlap(100, 100)).isEqualTo(10);
        assertThat(ChunkWindow.normalizeOverlap(100, 250)).isEqualTo(10);

        // 显式上限（Markdown 用块大小的一半）在 10% 回落判断之前生效
        assertThat(ChunkWindow.normalizeOverlap(100, 80, 50)).isEqualTo(50);
        assertThat(ChunkWindow.normalizeOverlap(100, -5, 50)).isZero();
    }

    @Test
    void chunkersApplyTheSameWindowFallback() {
        String text = "字".repeat(40);

        // size<=0 -> 1、overlap<0 -> 0
        assertThat(TextChunker.chunk(text, 0, -3))
                .isEqualTo(TextChunker.chunk(text, 1, 0));
        // overlap>=size -> size/10
        assertThat(TextChunker.chunk(text, 10, 50))
                .isEqualTo(TextChunker.chunk(text, 10, 1));

        assertThat(RecursiveTextChunker.chunk(text, 0, -3, List.of()))
                .isEqualTo(RecursiveTextChunker.chunk(text, 1, 0, List.of()));
        assertThat(RecursiveTextChunker.chunk(text, 10, 50, List.of()))
                .isEqualTo(RecursiveTextChunker.chunk(text, 10, 1, List.of()));
    }

    @Test
    void markdownOverlapIsCappedAtHalfOfMax() {
        String markdown = ("字".repeat(50) + "\n\n").repeat(4);

        // overlap 超过上限一半时与恰好一半等价
        assertThat(MarkdownChunker.chunk(markdown, 20, 100, " > ", Map.of()))
                .isEqualTo(MarkdownChunker.chunk(markdown, 20, 10, " > ", Map.of()));
    }
}
