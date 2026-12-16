package com.smallrag.ragmcp.rag.chunking;

import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.ai.embedding.EmbeddingModel;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/**
 * @author zjk
 */
class SemanticTextChunkerTest {

    private static EmbeddingModel fixedVectorModel() {
        EmbeddingModel model = mock(EmbeddingModel.class);
        when(model.embed(anyList())).thenAnswer(invocation -> {
            List<String> texts = invocation.getArgument(0);
            return texts.stream().map(t -> new float[]{1f, 0f, 0f, 0f}).toList();
        });
        return model;
    }

    /**
     * 按句子文本返回可控向量：同向句子相似度为 1，正交句子相似度为 0。
     */
    private static EmbeddingModel vectorByText(Map<String, float[]> vectors) {
        EmbeddingModel model = mock(EmbeddingModel.class);
        when(model.embed(anyList())).thenAnswer(invocation -> {
            List<String> texts = invocation.getArgument(0);
            return texts.stream().map(text -> {
                float[] vector = vectors.get(text);
                assertThat(vector).as("缺少句子向量: %s", text).isNotNull();
                return vector.clone();
            }).toList();
        });
        return model;
    }

    @Test
    void englishSentencesAreJoinedWithSpaceNotGlued() {
        List<String> chunks = SemanticTextChunker.chunk(
                "Hello world. Next sentence here. Third one follows.",
                fixedVectorModel(), 800, 0, 0.0d, 64);

        assertThat(chunks).hasSize(1);
        assertThat(chunks.get(0)).contains("Hello world. Next sentence here. Third one follows.");
    }

    @Test
    void lowSimilaritySplitsEvenWhenMinCharsIsZero() {
        EmbeddingModel model = vectorByText(Map.of(
                "甲甲甲甲甲。", new float[]{1f, 0f},
                "乙乙乙乙乙。", new float[]{0f, 1f}));

        List<String> chunks = SemanticTextChunker.chunk(
                "甲甲甲甲甲。乙乙乙乙乙。", model, 800, 0, 0.5d, 64);

        // 区分度：删掉 merge 中的 semanticBreak 或把阈值比较反向，此断言都会失败
        assertThat(chunks).containsExactly("甲甲甲甲甲。", "乙乙乙乙乙。");
    }

    @Test
    void paragraphBoundarySplitsWhenCurrentChunkReachesMinChars() {
        EmbeddingModel model = vectorByText(Map.of(
                "甲甲甲甲。", new float[]{1f, 0f},
                "乙乙乙乙。", new float[]{1f, 0f}));

        List<String> chunks = SemanticTextChunker.chunk(
                "甲甲甲甲。\n\n乙乙乙乙。", model, 800, 2, 0.0d, 64);

        // 区分度：去掉 paragraphBreak && currentWeight >= minChars 分支会合并为一块
        assertThat(chunks).containsExactly("甲甲甲甲。", "乙乙乙乙。");
    }

    @Test
    void shortParagraphsMergeAcrossBoundaryKeepingBlankLine() {
        EmbeddingModel model = vectorByText(Map.of(
                "甲甲甲甲。", new float[]{1f, 0f},
                "乙乙乙乙。", new float[]{1f, 0f}));

        List<String> chunks = SemanticTextChunker.chunk(
                "甲甲甲甲。\n\n乙乙乙乙。", model, 800, 100, 0.0d, 64);

        // 区分度：跨段合并不保留 "\n\n"（用空格或直接拼接）时此断言失败
        assertThat(chunks).containsExactly("甲甲甲甲。\n\n乙乙乙乙。");
    }

    @Test
    void mergedChunkRespectsMaxChars() {
        EmbeddingModel model = vectorByText(Map.of(
                "甲甲。", new float[]{1f, 0f},
                "乙乙。", new float[]{1f, 0f},
                "丙丙。", new float[]{1f, 0f}));

        List<String> chunks = SemanticTextChunker.chunk(
                "甲甲。乙乙。丙丙。", model, 8, 0, 0.0d, 64);

        // 区分度：忽略 exceedsMax 时第一块权重为 9（> 8）
        assertThat(chunks).containsExactly("甲甲。乙乙。", "丙丙。");
        assertThat(chunks).allSatisfy(chunk ->
                assertThat(TextWeights.weight(chunk)).isLessThanOrEqualTo(8));
    }

    @Test
    void shortTailIsMergedIntoPreviousChunk() {
        EmbeddingModel model = vectorByText(Map.of(
                "甲甲甲甲甲甲甲甲。", new float[]{1f, 0f},
                "乙。", new float[]{1f, 0f}));

        List<String> chunks = SemanticTextChunker.chunk(
                "甲甲甲甲甲甲甲甲。\n\n乙。", model, 800, 5, 0.0d, 64);

        // 区分度：删除 mergeTail 后这里得到两块（尾块权重 2 < minChars 5）
        assertThat(chunks).containsExactly("甲甲甲甲甲甲甲甲。\n\n乙。");
    }

    @Test
    void sentenceEndingInsideQuoteStillGetsSpaceBeforeNextSentence() {
        List<String> chunks = SemanticTextChunker.chunk(
                "He said \"Hi!\"She left.", fixedVectorModel(), 800, 0, 0.0d, 64);

        // 区分度：旧实现只看 next 的首字符 '"'（非词字符），两句会粘连
        assertThat(chunks).containsExactly("He said \"Hi!\" She left.");
    }

    @Test
    void cjkSentenceEndGetsSpaceBeforeEnglishSentence() {
        List<String> chunks = SemanticTextChunker.chunk(
                "你好。Hello world.", fixedVectorModel(), 800, 0, 0.0d, 64);

        // 区分度：旧实现只认 ASCII 句末标点，中文句号后不补空格
        assertThat(chunks).containsExactly("你好。 Hello world.");
    }

    @Test
    void noSpaceIsAddedBetweenCjkSentences() {
        List<String> chunks = SemanticTextChunker.chunk(
                "甲。乙。", fixedVectorModel(), 800, 0, 0.0d, 64);

        assertThat(chunks).containsExactly("甲。乙。");
    }

    @Test
    void cjkPunctuationBeforeOpeningQuoteKeepsCjkGlue() {
        List<String> chunks = SemanticTextChunker.chunk(
                "甲。「Hello world.", fixedVectorModel(), 800, 0, 0.0d, 64);

        // 区分度：旧实现先跳过右端开引号再判宽窄（。与 H），在「前插入空格
        assertThat(chunks).containsExactly("甲。「Hello world.");
    }

    @Test
    void openingQuoteAfterSentenceIsNotReattached() {
        // 区分度：旧实现把句首引号一律回挂上一句，得到 He left." Hello."
        assertThat(SemanticTextChunker.chunk(
                "He left. \"Hello.\"", fixedVectorModel(), 800, 0, 0.0d, 64))
                .containsExactly("He left. \"Hello.\"");

        // Don't 的撇号是缩写而不是未闭合引号，不能触发回挂
        assertThat(SemanticTextChunker.chunk(
                "Don't stop. 'Bye.'", fixedVectorModel(), 800, 0, 0.0d, 64))
                .containsExactly("Don't stop. 'Bye.'");
    }

    @Test
    void tailMergeUsesRealJoinSeparatorInsteadOfBlankLine() {
        EmbeddingModel model = vectorByText(Map.of(
                "甲甲甲甲。", new float[] { 1f, 0f },
                "乙。", new float[] { 0f, 1f }));

        List<String> chunks = SemanticTextChunker.chunk(
                "甲甲甲甲。乙。", model, 100, 5, 0.5d, 64);

        // 区分度：旧实现 mergeTail 无条件插入 "\n\n"，同段两句被拆成两个段落
        assertThat(chunks).containsExactly("甲甲甲甲。乙。");
    }

    @Test
    void tailMergeKeepsSpaceBetweenEnglishSentences() {
        EmbeddingModel model = vectorByText(Map.of(
                "Hello world.", new float[] { 1f, 0f },
                "Next.", new float[] { 0f, 1f }));

        List<String> chunks = SemanticTextChunker.chunk(
                "Hello world. Next.", model, 100, 3, 0.5d, 64);

        // 区分度：旧实现尾块合并插入 "\n\n" 而不是真实的空格
        assertThat(chunks).containsExactly("Hello world. Next.");
    }

    @Test
    void tailMergeWeighsRealSeparatorForMaxCharsCheck() {
        EmbeddingModel model = vectorByText(Map.of(
                "甲甲甲甲。", new float[] { 1f, 0f },
                "乙。", new float[] { 0f, 1f }));

        // 真实分隔符为空串：5 + 0 + 2 = 7 <= 7 可以合并；
        // 旧实现按 "\n\n"（0.5）估算得到 7.5 > 7，尾块不会被回收
        List<String> chunks = SemanticTextChunker.chunk(
                "甲甲甲甲。乙。", model, 7, 5, 0.5d, 64);

        assertThat(chunks).containsExactly("甲甲甲甲。乙。");
    }

    @Test
    @SuppressWarnings("unchecked")
    void batchSizeOneEmbedsEachSentenceSeparatelyAndKeepsOrder() {
        EmbeddingModel model = vectorByText(Map.of(
                "甲。", new float[]{1f, 0f},
                "乙。", new float[]{1f, 0f},
                "丙。", new float[]{1f, 0f}));

        List<String> chunks = SemanticTextChunker.chunk(
                "甲。乙。丙。", model, 800, 0, 0.0d, 1);

        assertThat(chunks).containsExactly("甲。乙。丙。");
        ArgumentCaptor<List<String>> batches = ArgumentCaptor.forClass(List.class);
        // 区分度：embedAll 忽略 batchSize（一次请求全部句子）时 times(3) 失败；
        // subList 边界错误时 captures 的内容与顺序失败
        verify(model, times(3)).embed(batches.capture());
        assertThat(batches.getAllValues())
                .containsExactly(List.of("甲。"), List.of("乙。"), List.of("丙。"));
    }

    @Test
    void chunkFailsWhenEmbeddingReturnsFewerVectorsThanSentences() {
        EmbeddingModel model = mock(EmbeddingModel.class);
        when(model.embed(anyList())).thenAnswer(invocation -> {
            List<String> texts = invocation.getArgument(0);
            return texts.stream().limit(texts.size() - 1L)
                    .map(text -> new float[]{1f, 0f}).toList();
        });

        // 区分度：去掉 embedAll 的向量数量校验后，merge 会在 vectors.get(1) 抛 IndexOutOfBounds
        assertThatThrownBy(() -> SemanticTextChunker.chunk(
                "甲。乙。", model, 800, 0, 0.0d, 64))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("向量数量");
    }

    @Test
    void embedAllRejectsNonPositiveBatchSize() {
        EmbeddingModel model = mock(EmbeddingModel.class);

        assertThatThrownBy(() -> SemanticTextChunker.embedAll(model, List.of("a"), 0))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> SemanticTextChunker.embedAll(model, List.of("a"), -1))
                .isInstanceOf(IllegalArgumentException.class);
        verifyNoInteractions(model);
    }

    @Test
    void embedAllRejectsNullVectors() {
        EmbeddingModel model = mock(EmbeddingModel.class);
        when(model.embed(anyList())).thenReturn(java.util.Arrays.asList(new float[]{1f}, null));

        assertThatThrownBy(() -> SemanticTextChunker.embedAll(model, List.of("a", "b"), 64))
                .isInstanceOf(IllegalStateException.class);
    }

    @Test
    void embedAllRejectsInconsistentVectorDimensions() {
        EmbeddingModel model = mock(EmbeddingModel.class);
        when(model.embed(anyList())).thenReturn(List.of(new float[]{1f, 2f}, new float[]{1f}));

        // 维度不一致必须在入口报错，而不是让 cosine 静默返回 0、整篇退化为逐句切块
        assertThatThrownBy(() -> SemanticTextChunker.embedAll(model, List.of("a", "b"), 64))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("期望维度=2")
                .hasMessageContaining("实际维度=1");
    }

    @Test
    void cosineHandlesNullEmptyMismatchedAndZeroVectors() {
        // 区分度：删掉任一守卫（null/空/维度不一致/零向量）都会得到 NaN 或异常而不是 0
        assertThat(SemanticTextChunker.cosine(null, new float[]{1f})).isZero();
        assertThat(SemanticTextChunker.cosine(new float[]{1f}, null)).isZero();
        assertThat(SemanticTextChunker.cosine(new float[]{}, new float[]{})).isZero();
        assertThat(SemanticTextChunker.cosine(new float[]{1f, 0f}, new float[]{1f})).isZero();
        assertThat(SemanticTextChunker.cosine(new float[]{0f, 0f}, new float[]{1f, 0f})).isZero();

        assertThat(SemanticTextChunker.cosine(new float[]{1f, 0f}, new float[]{0f, 1f})).isZero();
        assertThat(SemanticTextChunker.cosine(new float[]{1f, 0f}, new float[]{2f, 0f})).isEqualTo(1d);
        assertThat(SemanticTextChunker.cosine(new float[]{1f, 0f}, new float[]{-1f, 0f})).isEqualTo(-1d);
    }

    @Test
    void embedAllRejectsZeroLengthVectors() {
        EmbeddingModel model = mock(EmbeddingModel.class);
        when(model.embed(anyList())).thenReturn(List.of(new float[0]));

        // 零长度向量不是 null：不拒绝会让 expectedDimension=0、cosine 恒为 0，整篇静默退化为逐句
        assertThatThrownBy(() -> SemanticTextChunker.embedAll(model, List.of("a"), 64))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("零长度");
    }

    @Test
    void cosineDoesNotOverflowForLargeComponents() {
        float[] max = {Float.MAX_VALUE};

        // float × float 会先溢出为 Infinity → Infinity/Infinity = NaN；
        // double 乘法可表示 (MAX_VALUE)^2，结果必须是 1 而不是 NaN
        assertThat(SemanticTextChunker.cosine(max, max)).isEqualTo(1d);
    }

    @Test
    void needsSpaceTreatsSupplementaryWideCharAtEndAsWide() {
        // 𠀀 是增补平面 CJK：块尾是它的低代理项时也必须按宽字符处理，与 BMP 的“甲”一致
        assertThat(SemanticTextChunker.needsSpace("甲", "Hello")).isTrue();
        assertThat(SemanticTextChunker.needsSpace("𠀀", "Hello")).isTrue();
        assertThat(SemanticTextChunker.needsSpace("𠀀", "甲")).isFalse();
    }

    @Test
    void percentileInterpolatesAndHandlesBoundaries() {
        assertThat(SemanticTextChunker.percentile(null, 0.5)).isNaN();
        assertThat(SemanticTextChunker.percentile(List.of(), 0.5)).isNaN();
        assertThat(SemanticTextChunker.percentile(List.of(7d), 0.9)).isEqualTo(7d);

        List<Double> values = List.of(4d, 1d, 3d, 2d); // 排序后 1,2,3,4
        assertThat(SemanticTextChunker.percentile(values, 0d)).isEqualTo(1d);
        assertThat(SemanticTextChunker.percentile(values, 1d)).isEqualTo(4d);
        // pos = 0.5 * 3 = 1.5 → 2 + (3 - 2) * 0.5
        assertThat(SemanticTextChunker.percentile(values, 0.5)).isEqualTo(2.5d);
        assertThat(SemanticTextChunker.percentile(values, -1d)).isEqualTo(1d);
        assertThat(SemanticTextChunker.percentile(values, 2d)).isEqualTo(4d);
    }

    @Test
    void periodFollowedByClosingQuoteIsSentenceBoundary() {
        EmbeddingModel model = vectorByText(Map.of(
                "He said \"Hi.\"", new float[]{1f, 0f},
                "She left.", new float[]{0f, 1f}));

        // 区分度：旧正则要求句点后直接是空白，Hi." 与下一句粘连成一个 unit
        assertThat(SemanticTextChunker.chunk(
                "He said \"Hi.\" She left.", model, 800, 0, 0.5d, 64))
                .containsExactly("He said \"Hi.\"", "She left.");
    }

    @Test
    void abbreviationIsOnlyRecognizedAtWordBoundary() {
        EmbeddingModel model = mock(EmbeddingModel.class);
        when(model.embed(anyList())).thenAnswer(invocation -> {
            List<String> texts = invocation.getArgument(0);
            return texts.stream().map(text -> switch (text) {
                case "Dr.", "He left." -> new float[]{0f, 1f};
                default -> new float[]{1f, 0f};
            }).toList();
        });

        // Dr. 是缩写：回并与后句；若被切开，Dr. 会因低相似度成为独立块
        assertThat(SemanticTextChunker.chunk(
                "Dr. Smith arrived. He left.", model, 800, 0, 0.5d, 64))
                .containsExactly("Dr. Smith arrived.", "He left.");

        EmbeddingModel piano = vectorByText(Map.of(
                "I play piano.", new float[]{1f, 0f},
                "Next.", new float[]{0f, 1f}));
        // 区分度：piano. 以 no. 结尾，但不是缩写 No.，必须切句
        assertThat(SemanticTextChunker.chunk(
                "I play piano. Next.", piano, 800, 0, 0.5d, 64))
                .containsExactly("I play piano.", "Next.");
    }

    @Test
    void leadingClosingQuoteIsReattachedToPreviousSentence() {
        // F-6-9：句首闭引号回挂路径（此前无直接用例）。句界在第一个 。 之后切分，
        // 第二句以 " 开头；因前文有未闭合的同种引号，该引号是闭引号，须回挂到前句末尾，
        // 否则合并时会把空格插到引号之前。vectorByText 按精确句子文本供向量：
        // 回挂写错时嵌入文本对不上会直接失败。连续歧义引号（""）的过期计数缺陷
        // 归 F-6-1/T7，本用例只锁定无歧义的单引号回挂语义。
        EmbeddingModel model = vectorByText(Map.of(
                "He said \"你好。\"", new float[]{1f, 0f},
                "她走了。", new float[]{0f, 1f}));

        assertThat(SemanticTextChunker.chunk(
                "He said \"你好。\"她走了。", model, 800, 0, 0.5d, 64))
                .containsExactly("He said \"你好。\"", "她走了。");
    }

    @Test
    void leadingDoubleQuotesOnlyFirstCloserIsReattached() {
        // F-6-1：句首连续两个歧义引号 ""，此前只有一个未闭合引号：
        // 第一个回挂上一句并消耗唯一未闭合数，第二个应视为开引号留在下一句句首。
        // 旧实现用循环外快照计数，两只引号都被回挂（vectorByText 按精确文本供向量即红）。
        EmbeddingModel model = vectorByText(Map.of(
                "He said \"你好。\"", new float[]{1f, 0f},
                "\"她走了。", new float[]{0f, 1f}));

        assertThat(SemanticTextChunker.chunk(
                "He said \"你好。\"\"她走了。", model, 800, 0, 0.5d, 64))
                .containsExactly("He said \"你好。\"", "\"她走了。");
    }

    @Test
    void chunkRejectsNonPositiveBatchSizeLikeEmbedAll() {
        // F-6-5：chunk 与 embedAll 同一契约——batchSize<1 显式拒绝，不再静默钳到 1
        assertThatThrownBy(() -> SemanticTextChunker.chunk(
                "第一句内容。第二句内容。", fixedVectorModel(), 800, 0, 0.5d, 0))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("batchSize");
    }

    @Test
    void possessiveApostropheDoesNotTurnNextQuoteIntoCloser() {
        // 区分度：旧实现把 students' 计入引号配对（奇数），下一句的 ' 被当成闭引号回挂
        assertThat(SemanticTextChunker.chunk(
                "The students' work. 'Excellent.'", fixedVectorModel(), 800, 0, 0.0d, 64))
                .containsExactly("The students' work. 'Excellent.'");
    }

    @Test
    void oversizedSentenceIsHardSplitWithinMaxChars() {
        List<String> chunks = SemanticTextChunker.chunk(
                "a".repeat(40), fixedVectorModel(), 4, 0, 0.0d, 64);

        assertThat(chunks).hasSizeGreaterThan(1);
        assertThat(chunks).allSatisfy(chunk ->
                assertThat(TextWeights.weight(chunk)).isLessThanOrEqualTo(4));
    }

    @Test
    void minCharsAboveMaxDoesNotOverflowChunks() {
        EmbeddingModel model = vectorByText(Map.of(
                "甲甲甲甲。", new float[]{1f, 0f},
                "乙乙乙乙。", new float[]{0f, 1f}));

        // 回归保护：minChars 10000 > maxChars 8 时不得崩溃或产出超长块。
        // clamp 本身在当前 merge 逻辑下不可观测（exceedsMax 已先断开），这里不宣称覆盖它。
        List<String> chunks = SemanticTextChunker.chunk(
                "甲甲甲甲。乙乙乙乙。", model, 8, 10000, 0.5d, 64);

        assertThat(chunks).containsExactly("甲甲甲甲。", "乙乙乙乙。");
    }

    @Test
    void blankTextReturnsEmptyWithoutEmbedding() {
        EmbeddingModel model = mock(EmbeddingModel.class);

        assertThat(SemanticTextChunker.chunk("   ", model, 800, 0, 0.5d, 64)).isEmpty();
        assertThat(SemanticTextChunker.chunk(null, model, 800, 0, 0.5d, 64)).isEmpty();
        // 空输入必须在任何 Embedding 调用之前短路
        verifyNoInteractions(model);
    }

    @Test
    void singleSentenceSkipsEmbedding() {
        EmbeddingModel model = mock(EmbeddingModel.class);

        assertThat(SemanticTextChunker.chunk("只有一句。", model, 800, 0, 0.5d, 64))
                .containsExactly("只有一句。");
        // 单句快速路径的唯一目的就是省掉一次 Embedding 调用
        verifyNoInteractions(model);
    }

    @Test
    void embedAllEmptyListReturnsEmptyWithoutCallingModel() {
        EmbeddingModel model = mock(EmbeddingModel.class);

        assertThat(SemanticTextChunker.embedAll(model, List.of(), 64)).isEmpty();
        verifyNoInteractions(model);
    }
}
