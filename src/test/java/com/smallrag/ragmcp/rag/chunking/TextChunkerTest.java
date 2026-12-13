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

    /**
     * 每字符唯一的 CJK 文本：任意等长的后缀/前缀只在对应区间相等，
     * 因此“相邻块共享重叠后缀”的断言具备区分度。
     */
    private static String distinctCjk(int length) {
        StringBuilder text = new StringBuilder(length);
        for (int i = 0; i < length; i++) {
            text.append((char) (0x4E00 + i));
        }
        return text.toString();
    }

    @Test
    void overlapIsVisibleAsSharedSuffixBetweenAdjacentChunks() {
        String text = distinctCjk(2000);

        List<String> withOverlap = TextChunker.chunk(text, 800, 100);

        assertThat(withOverlap).hasSize(3);
        // 第二块从 700 开始：与第一块的 100 权重后缀完全重合
        assertThat(withOverlap.get(1)).isEqualTo(text.substring(700, 1500));
        assertThat(withOverlap.get(2)).isEqualTo(text.substring(1400));
        // 区分度：若 overlap 被忽略，第二块应从 800 开始
        assertThat(TextChunker.chunk(text, 800, 0).get(1))
                .isEqualTo(text.substring(800, 1600));
    }

    @Test
    void surrogatePairBoundariesAreNeverSplit() {
        String text = "😀".repeat(1000);

        for (int overlap : new int[] {0, 2}) {
            List<String> chunks = TextChunker.chunk(text, 10, overlap);
            assertThat(chunks).hasSizeGreaterThan(1);
            assertThat(chunks).allSatisfy(chunk -> {
                assertThat(chunk).isNotEmpty();
                // 区分度：按 char 而不是 code point 计权/推进时，切点会落在代理对中间
                assertThat(Character.isLowSurrogate(chunk.charAt(0))).isFalse();
                assertThat(Character.isHighSurrogate(chunk.charAt(chunk.length() - 1))).isFalse();
                assertThat(chunk.codePoints()
                        .noneMatch(cp -> cp >= Character.MIN_SURROGATE && cp <= Character.MAX_SURROGATE))
                        .isTrue();
                assertThat(chunk.length() % 2).isZero();
            });
            if (overlap == 0) {
                assertThat(String.join("", chunks)).isEqualTo(text);
            }
        }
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
    void wordBoundaryBackoffStillKeepsConfiguredOverlap() {
        String text = "alpha ".repeat(80);

        List<String> chunks = TextChunker.chunk(text, 100, 1);

        assertThat(chunks).hasSizeGreaterThan(1);
        for (int i = 1; i < chunks.size(); i++) {
            String previous = chunks.get(i - 1);
            String expectedOverlap = previous.substring(
                    TextWeights.fitCharsBefore(previous, previous.length(), 1));
            assertThat(TextWeights.weight(expectedOverlap)).isEqualTo(1.0);
            // 区分度：旧实现从 from + advance 推进，词边界回退缩短本块后 overlap 被吞掉，
            // 下一块直接从 to 开始
            assertThat(chunks.get(i)).startsWith(expectedOverlap);
        }
    }

    @Test
    void highOverlapAfterWordBackoffNeverSplitsSurrogatePairs() {
        // 审计复现输入：词边界回退把首块缩短后，from + 1 曾落在 emoji 的低代理项上
        String text = "😀aaaaaaa " + "b".repeat(100);

        List<String> chunks = TextChunker.chunk(text, 10, 9);

        assertThat(chunks).hasSizeGreaterThan(1);
        assertThat(chunks).allSatisfy(chunk -> {
            assertThat(Character.isLowSurrogate(chunk.charAt(0))).isFalse();
            assertThat(Character.isHighSurrogate(chunk.charAt(chunk.length() - 1))).isFalse();
            assertThat(chunk.codePoints()
                    .noneMatch(cp -> cp >= Character.MIN_SURROGATE && cp <= Character.MAX_SURROGATE))
                    .isTrue();
        });
    }

    @Test
    void overlapGreaterThanSizeFallsBackToTenPercent() {
        String text = "字".repeat(1000);
        // 区分度：删除 10% 回落（overlap 保持 200）时块边界与块数都会不同，
        // 旧断言 hasSizeGreaterThan(1) 在两种行为下都通过。
        assertThat(TextChunker.chunk(text, 100, 200))
                .isEqualTo(TextChunker.chunk(text, 100, 10));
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
