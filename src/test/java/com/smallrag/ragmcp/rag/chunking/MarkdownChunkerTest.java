package com.smallrag.ragmcp.rag.chunking;

import org.junit.jupiter.api.Test;
import org.springframework.ai.embedding.EmbeddingModel;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * @author zjk
 */
class MarkdownChunkerTest {

    @Test
    void splitsByHeadingsAndTracksHeadingPath() {
        String markdown = """
                # 指南

                第一段内容。

                ## 安装

                安装说明。

                ### Linux

                使用 apt 安装。
                """;

        List<TextChunk> chunks = MarkdownChunker.chunk(markdown, 500, 0, " > ", Map.of());

        assertThat(chunks).hasSize(3);
        assertThat(chunks.get(2).text()).contains("使用 apt 安装");
        assertThat(chunks.get(2).metadata())
                .containsEntry("heading", "Linux")
                .containsEntry("heading_level", 3)
                .containsEntry("heading_path", "指南 > 安装 > Linux")
                .containsEntry("content_format", "markdown");
    }

    @Test
    void keepsFencedCodeBlockIntact() {
        String markdown = """
                # 示例

                ```java
                public class Demo {
                    void hello() {
                        System.out.println("hi");
                    }
                }
                ```

                代码之后。
                """;

        List<TextChunk> chunks = MarkdownChunker.chunk(markdown, 80, 0, " > ", Map.of());

        assertThat(chunks.stream().anyMatch(chunk -> chunk.text().contains("public class Demo")))
                .as("守卫：至少应有一块包含完整类定义").isTrue();
        assertThat(chunks)
                .filteredOn(chunk -> chunk.text().contains("public class Demo"))
                .isNotEmpty()
                .allSatisfy(chunk -> assertThat(chunk.text()).contains("```java").contains("```"));
        assertThat(chunks).allSatisfy(chunk -> assertThat(TextWeights.weight(chunk.text())).isLessThanOrEqualTo(80));
    }

    @Test
    void recognizesObsidianCalloutAndWikilinks() {
        String markdown = """
                # 笔记

                > [!note] 提示
                > 参见 [[另一篇笔记|别名]]。
                """;

        List<TextChunk> chunks = MarkdownChunker.chunk(markdown, 500, 0, " > ", Map.of());

        assertThat(chunks).hasSize(1);
        assertThat(chunks.get(0).metadata())
                .containsEntry("markdown_block_types", "heading,callout")
                .containsEntry("wikilinks", List.of("另一篇笔记"));
        assertThat(chunks.get(0).text()).contains("[[另一篇笔记|别名]]");
    }

    @Test
    void semanticChunkingMergesSimilarBlocksAndSplitsOnShift() {
        EmbeddingModel model = mock(EmbeddingModel.class);
        when(model.embed(anyList())).thenAnswer(invocation -> {
            List<String> texts = invocation.getArgument(0);
            List<float[]> vectors = new ArrayList<>(texts.size());
            for (String text : texts) {
                vectors.add(text.contains("乙") ? new float[] { 0f, 1f } : new float[] { 1f, 0f });
            }
            return vectors;
        });

        List<TextChunk> chunks = MarkdownChunker.chunkSemantic("""
                # 主题

                甲段落一。

                甲段落二。

                乙段落。
                """, Map.of(), model, new MarkdownChunker.SemanticOptions(500, 0, " > ", 0.9, 0d, 64));

        assertThat(chunks).hasSize(2);
        assertThat(chunks.get(0).text()).contains("甲段落一").contains("甲段落二");
        assertThat(chunks.get(1).text()).isEqualTo("乙段落。");
        assertThat(chunks).allSatisfy(chunk ->
                assertThat(chunk.metadata()).containsEntry("heading_path", "主题"));
    }

    @Test
    void semanticChunkingKeepsProtectedBlocksStandalone() {
        EmbeddingModel model = mock(EmbeddingModel.class);
        when(model.embed(anyList())).thenAnswer(invocation -> {
            List<String> texts = invocation.getArgument(0);
            List<float[]> vectors = new ArrayList<>(texts.size());
            for (String text : texts) {
                vectors.add(new float[] { 1f, 0f });
            }
            return vectors;
        });

        List<TextChunk> chunks = MarkdownChunker.chunkSemantic("""
                # 指南

                甲段落。

                ```java
                int x = 1;
                ```

                乙段落。
                """, Map.of(), model, new MarkdownChunker.SemanticOptions(500, 0, " > ", 0.9, 0d, 64));

        assertThat(chunks).hasSize(3);
        assertThat(chunks.get(0).text()).isEqualTo("# 指南\n甲段落。");
        assertThat(chunks.get(1).text()).isEqualTo("```java\nint x = 1;\n```");
        assertThat(chunks.get(1).metadata())
                .containsEntry("markdown_block_types", "code")
                .doesNotContainKey("oversized_block");
        assertThat(chunks.get(2).text()).isEqualTo("乙段落。");
    }

    @Test
    void semanticChunkingRefinesOversizedTextBlockBySentences() {
        EmbeddingModel model = mock(EmbeddingModel.class);
        when(model.embed(anyList())).thenAnswer(invocation -> {
            List<String> sentences = invocation.getArgument(0);
            List<float[]> vectors = new ArrayList<>(sentences.size());
            for (String sentence : sentences) {
                vectors.add(sentence.contains("乙") ? new float[] { 0f, 1f } : new float[] { 1f, 0f });
            }
            return vectors;
        });

        // 单段超长（12 > 10）：回落到句子级语义切分
        List<TextChunk> chunks = MarkdownChunker.chunkSemantic(
                "甲句一。甲句二。乙句一。", Map.of(), model,
                new MarkdownChunker.SemanticOptions(10, 0, " > ", 0.9, 0d, 64));

        assertThat(chunks).hasSize(2);
        assertThat(chunks.get(0).text()).isEqualTo("甲句一。甲句二。");
        assertThat(chunks.get(1).text()).isEqualTo("乙句一。");
        assertThat(chunks).allSatisfy(chunk ->
                assertThat(chunk.metadata()).containsEntry("oversized_block", true));
    }

    @Test
    void semanticChunkingDoesNotSplitAfterEnglishAbbreviations() {
        EmbeddingModel model = mock(EmbeddingModel.class);
        when(model.embed(anyList())).thenAnswer(invocation -> {
            List<String> sentences = invocation.getArgument(0);
            List<float[]> vectors = new ArrayList<>(sentences.size());
            for (String sentence : sentences) {
                vectors.add(sentence.contains("Smith") ? new float[] { 1f, 0f } : new float[] { 0f, 1f });
            }
            return vectors;
        });

        // 整段超重（27 字符 * 0.25 = 6.75 > 5），回落句子级切分；
        // "Dr." 后的空白不应视为句界
        List<TextChunk> chunks = MarkdownChunker.chunkSemantic(
                "Dr. Smith arrived. He left.", Map.of(), model,
                new MarkdownChunker.SemanticOptions(5, 0, " > ", 0.9, 0d, 64));

        assertThat(chunks).hasSize(2);
        assertThat(chunks.get(0).text()).isEqualTo("Dr. Smith arrived.");
        assertThat(chunks.get(1).text()).isEqualTo("He left.");
    }

    @Test
    void overlapUsesFullWidthEquivalents() {
        String markdown = "a".repeat(24) + "\n\n" + "b".repeat(24);

        List<TextChunk> chunks = MarkdownChunker.chunk(markdown, 10, 2, " > ", Map.of());

        assertThat(chunks).hasSize(2);
        String previous = chunks.get(0).text();
        String expectedOverlap = previous.substring(
                TextWeights.fitCharsBefore(previous, previous.length(), 2));
        assertThat(TextWeights.weight(expectedOverlap)).isEqualTo(2.0);
        assertThat(chunks.get(1).text()).startsWith(expectedOverlap);
    }

    @Test
    void overlapTailNeverPushesChunkOverMaxChars() {
        // 第二块（全宽“甲”=1.0）后剩余预算 0.5 < 一个全宽码点：
        // fitCharsBefore 返回 endIndex（空后缀）。若调用方把它当成“至少保留一个码点”，
        // 合成块将是“甲\n\n甲”=2.5 > maxChars=2；正确行为是丢弃放不下的尾部。
        List<TextChunk> chunks = MarkdownChunker.chunk("甲甲\n\n甲", 2, 1, " > ", Map.of());

        assertThat(chunks).extracting(TextChunk::text).containsExactly("甲甲", "甲");
        assertThat(chunks).allSatisfy(chunk ->
                assertThat(TextWeights.weight(chunk.text())).isLessThanOrEqualTo(2));
    }

    @Test
    void overlapTailIsTrimmedToRemainingBudget() {
        // 第一块 30 个窄字符（7.5），overlap=4 → 候选尾部 16 个窄字符（4.0）；
        // 第二块 6 个全宽字符（6.0）+ 分隔符 0.5 → 只剩 3.5，尾部必须裁到 14 个窄字符。
        String markdown = "a".repeat(30) + "\n\n" + "甲".repeat(6);

        List<TextChunk> chunks = MarkdownChunker.chunk(markdown, 10, 4, " > ", Map.of());

        assertThat(chunks).hasSize(2);
        assertThat(chunks.get(1).text()).isEqualTo("a".repeat(14) + "\n\n" + "甲".repeat(6));
        assertThat(chunks).allSatisfy(chunk ->
                assertThat(TextWeights.weight(chunk.text())).isLessThanOrEqualTo(10));
    }

    @Test
    void overlapSyntheticTailIsExcludedFromBlockTypes() {
        // F-7-10（行为变更）：overlap 合成尾块只是上一块的副本，不得作为 paragraph
        // 混入下一块的 markdown_block_types——该块实际来源只有 quote 一块
        String markdown = "a".repeat(24) + "\n\n> 引用内容引用内容";

        List<TextChunk> chunks = MarkdownChunker.chunk(markdown, 10, 2, " > ", Map.of());

        assertThat(chunks).hasSize(2);
        assertThat(chunks.get(1).text()).startsWith("aaaa");
        assertThat(chunks.get(1).metadata()).containsEntry("markdown_block_types", "quote");
    }

    @Test
    void oversizedCodePiecesKeepTrailingWhitespace() {
        // F-7-20（行为变更）：代码内容里的尾随空白属于内容，toChunk 不得统一 stripTrailing；
        // 旧实现把每片行尾空格删掉。经超长缩进代码按行拆分可达（片尾即代码行尾）
        String markdown = "    aaaa   \n    bbbb   \n    cccc";

        List<TextChunk> chunks = MarkdownChunker.chunk(markdown, 3, 0, " > ", Map.of());

        assertThat(chunks).extracting(TextChunk::text)
                .containsExactly("    aaaa   ", "    bbbb   ", "    cccc");
    }

    @Test
    void semanticTailMergeUsesRealBlockSeparator() {
        EmbeddingModel model = mock(EmbeddingModel.class);
        when(model.embed(anyList())).thenAnswer(invocation -> {
            List<String> texts = invocation.getArgument(0);
            List<float[]> vectors = new ArrayList<>(texts.size());
            for (String text : texts) {
                vectors.add(text.contains("乙") ? new float[] { 0f, 1f } : new float[] { 1f, 0f });
            }
            return vectors;
        });

        List<TextChunk> chunks = MarkdownChunker.chunkSemantic("""
                # 标题
                - 甲甲甲甲甲
                - 乙
                """, Map.of(), model, new MarkdownChunker.SemanticOptions(100, 3, " > ", 0.5, 0d, 64));

        // 区分度：旧实现尾块合并硬编码 "\n\n"，列表项之间被多插一个空行
        assertThat(chunks).hasSize(1);
        assertThat(chunks.get(0).text()).isEqualTo("# 标题\n- 甲甲甲甲甲\n- 乙");
    }

    @Test
    void semanticTailBelowMinCharsStaysSeparateWhenMergeExceedsMax() {
        // F-7-17：SemanticMerge.finish 的“合并后超限则放弃回收”分支——
        // 尾块 3 < minChars 6 本应被回收进上一块，但合并文本 10+3 超 maxChars=12，
        // 必须保持独立成块而不是产出超限片段（删除权重守卫时本用例会红）
        EmbeddingModel model = mock(EmbeddingModel.class);
        when(model.embed(anyList())).thenAnswer(invocation -> {
            List<String> texts = invocation.getArgument(0);
            List<float[]> vectors = new ArrayList<>(texts.size());
            for (String text : texts) {
                vectors.add(text.contains("乙") ? new float[] { 0f, 1f } : new float[] { 1f, 0f });
            }
            return vectors;
        });

        List<TextChunk> chunks = MarkdownChunker.chunkSemantic(
                "甲".repeat(9) + "。\n\n乙乙。", Map.of(), model,
                new MarkdownChunker.SemanticOptions(12, 6, " > ", 0.9, 0d, 64));

        assertThat(chunks).extracting(TextChunk::text)
                .containsExactly("甲".repeat(9) + "。", "乙乙。");
        assertThat(chunks).allSatisfy(chunk ->
                assertThat(TextWeights.weight(chunk.text())).isLessThanOrEqualTo(12));
    }

    @Test
    void blankInputReturnsEmptyList() {
        assertThat(MarkdownChunker.chunk("  \n ", 100, 0, " > ", Map.of())).isEmpty();
        assertThat(MarkdownChunker.chunk(null, 100, 0, " > ", Map.of())).isEmpty();
    }

    @Test
    void crlfLineEndingsAreNormalized() {
        List<TextChunk> chunks = MarkdownChunker.chunk("# 标题\r\n\r\n正文内容\r\n", 100, 0, " > ", Map.of());

        assertThat(chunks).isNotEmpty();
        assertThat(chunks).allSatisfy(chunk -> assertThat(chunk.text()).doesNotContain("\r"));
        assertThat(chunks).anySatisfy(chunk -> assertThat(chunk.text()).contains("正文内容"));
    }

    @Test
    void unclosedFenceRunsToEndOfDocument() {
        List<TextChunk> chunks = MarkdownChunker.chunk(
                "# 代码\n\n```java\nint a = 1;\n``` 不是闭合\nint b = 2;\n", 200, 0, " > ", Map.of());

        assertThat(chunks).anySatisfy(chunk -> assertThat(chunk.text()).contains("int b = 2;"));
    }

    @Test
    void singleLineMathBlockDoesNotSwallowFollowingText() {
        List<TextChunk> chunks = MarkdownChunker.chunk("$$x^2$$\n\n后续正文", 200, 0, " > ", Map.of());

        assertThat(chunks).anySatisfy(chunk -> assertThat(chunk.text()).contains("后续正文"));
    }

    @Test
    void overlongWikilinkTargetIsNotCaptured() {
        String longTarget = "x".repeat(600);
        String markdown = "# 标题\n\n正文 [[ " + longTarget + " ]] 后续。";

        List<TextChunk> chunks = MarkdownChunker.chunk(markdown, 2000, 0, " > ", Map.of());

        assertThat(chunks).isNotEmpty();
        assertThat(chunks).allSatisfy(chunk ->
                assertThat(String.valueOf(chunk.metadata().getOrDefault("wikilinks", "")))
                        .doesNotContain(longTarget));
    }

    @Test
    void quoteFollowedByHorizontalRuleIsNotSetextHeading() {
        List<TextChunk> chunks = MarkdownChunker.chunk("> 引用\n---\n正文。", 500, 0, " > ", Map.of());

        assertThat(chunks).hasSize(1);
        assertThat(chunks.get(0).metadata())
                .containsEntry("markdown_block_types", "quote,hr,paragraph")
                .doesNotContainKey("heading");
    }

    @Test
    void paragraphSetextHeadingIsStillRecognized() {
        List<TextChunk> chunks = MarkdownChunker.chunk("标题\n===\n\n正文。", 500, 0, " > ", Map.of());

        assertThat(chunks.get(0).metadata())
                .containsEntry("heading", "标题")
                .containsEntry("heading_level", 1);
    }

    @Test
    void headingKeepsTrailingHashThatIsNotAClosingSequence() {
        List<TextChunk> chunks = MarkdownChunker.chunk("# C#\n\n正文。", 500, 0, " > ", Map.of());

        assertThat(chunks.get(0).metadata())
                .containsEntry("heading", "C#")
                .containsEntry("heading_path", "C#");
    }

    @Test
    void headingStillStripsClosingHashSequence() {
        List<TextChunk> chunks = MarkdownChunker.chunk("## 标题 ##\n\n正文。", 500, 0, " > ", Map.of());

        assertThat(chunks.get(0).metadata())
                .containsEntry("heading", "标题")
                .containsEntry("heading_level", 2);
    }

    @Test
    void frontMatterBlockScalarContinuationLinesBelongToOriginalKey() {
        String markdown = """
                ---
                description: |
                  第一行: 含冒号的说明
                  第二行
                title: 标题
                ---
                正文。
                """;

        List<TextChunk> chunks = MarkdownChunker.chunk(markdown, 500, 0, " > ", Map.of());

        assertThat(chunks).isNotEmpty();
        assertThat(String.valueOf(chunks.get(0).metadata().get("frontmatter_description")))
                .contains("第一行: 含冒号的说明")
                .contains("第二行");
        assertThat(chunks.get(0).metadata()).containsEntry("frontmatter_title", "标题");
    }

    @Test
    void frontMatterFlowSequenceElementsAreUnquoted() {
        List<TextChunk> chunks = MarkdownChunker.chunk(
                "---\ntags: [\"a\", \"b\"]\n---\n正文。", 500, 0, " > ", Map.of());

        assertThat(chunks.get(0).metadata()).containsEntry("frontmatter_tags", "a, b");
    }

    @Test
    void unknownKeyBetweenHorizontalRulesKeepsBody() {
        // 未知键不是 frontmatter 证据：块内没有已知键时整段留作正文（水平线 + 段落/Setext 标题）
        List<TextChunk> chunks = MarkdownChunker.chunk("---\nNote: 正文\n---", 500, 0, " > ", Map.of());

        assertThat(chunks).isNotEmpty();
        assertThat(chunks).anySatisfy(chunk -> assertThat(chunk.text()).contains("Note: 正文"));
        assertThat(chunks).allSatisfy(chunk -> assertThat(chunk.metadata())
                .doesNotContainKey("frontmatter_title")
                .doesNotContainKey("frontmatter_tags"));
    }

    @Test
    void consecutiveHeadingsKeepAncestorHeadingText() {
        List<TextChunk> chunks = MarkdownChunker.chunk("# 项目 A\n## 子项\n正文。", 500, 0, " > ", Map.of());

        assertThat(chunks).hasSize(1);
        assertThat(chunks.get(0).text())
                .contains("项目 A")
                .contains("子项")
                .contains("正文。");
        assertThat(chunks.get(0).metadata()).containsEntry("heading_path", "项目 A > 子项");
    }

    @Test
    void headingOnlyRunDropsPreviousSiblingHeadingText() {
        // # 甲 与 # 乙 同级：甲不是乙的祖先，不应并入乙的片段正文
        List<TextChunk> chunks = MarkdownChunker.chunk("# 甲\n# 乙\n正文。", 500, 0, " > ", Map.of());

        assertThat(chunks).hasSize(1);
        assertThat(chunks.get(0).text()).isEqualTo("# 乙\n正文。");
        assertThat(chunks.get(0).metadata()).containsEntry("heading_path", "乙");
    }

    @Test
    void headingOnlyDocumentStillProducesAChunk() {
        List<TextChunk> chunks = MarkdownChunker.chunk("# 标题\n\n## 子标题", 500, 0, " > ", Map.of());

        assertThat(chunks).hasSize(1);
        assertThat(chunks.get(0).text()).contains("# 标题").contains("## 子标题");
    }

    @Test
    void indentedAtxHeadingUpdatesHeadingPath() {
        // 标题不在文档首行，避免文档级 strip() 掩盖前导空格
        List<TextChunk> chunks = MarkdownChunker.chunk(
                "前言。\n\n  ## 子标题\n\n正文。", 500, 0, " > ", Map.of());

        assertThat(chunks).anySatisfy(chunk -> assertThat(chunk.metadata())
                .containsEntry("heading", "子标题")
                .containsEntry("heading_level", 2)
                .containsEntry("heading_path", "子标题"));
    }

    @Test
    void wikilinksMetadataIgnoresCode() {
        List<TextChunk> chunks = MarkdownChunker.chunk(
                "# 笔记\n\n`[[代码内]]` 与 [[真实]]。", 500, 0, " > ", Map.of());

        assertThat(chunks).isNotEmpty()
                .allSatisfy(chunk -> assertThat(chunk.metadata().get("wikilinks"))
                        .isEqualTo(List.of("真实")));
    }

    @Test
    void semanticChunkingKeepsIndentedCodeFirstLineIndentation() {
        EmbeddingModel model = mock(EmbeddingModel.class);
        when(model.embed(anyList())).thenAnswer(invocation -> {
            List<String> texts = invocation.getArgument(0);
            List<float[]> vectors = new ArrayList<>(texts.size());
            for (int i = 0; i < texts.size(); i++) {
                vectors.add(new float[] { 1f, 0f });
            }
            return vectors;
        });

        List<TextChunk> chunks = MarkdownChunker.chunkSemantic(
                "段落。\n\n    first\n      second", Map.of(), model,
                new MarkdownChunker.SemanticOptions(500, 0, " > ", 0.9, 0d, 64));

        assertThat(chunks)
                .filteredOn(chunk -> chunk.text().contains("first"))
                .singleElement()
                .satisfies(chunk -> assertThat(chunk.text()).isEqualTo("    first\n      second"));
    }

    @Test
    void percentileBreakpointFallsBackToAbsoluteThresholdWithoutAdjacentPairs() {
        EmbeddingModel embeddingModel = mock(EmbeddingModel.class);
        when(embeddingModel.embed(anyList())).thenAnswer(invocation -> {
            List<String> texts = invocation.getArgument(0);
            List<float[]> vectors = new ArrayList<>(texts.size());
            for (String text : texts) {
                vectors.add(text.contains("甲") ? new float[] { 1f, 0f } : new float[] { 0.5f, 0.866f });
            }
            return vectors;
        });

        // 水平线（vector=null）把甲乙隔开：没有相邻相似度样本 → 分位数模式回落到绝对阈值 0.75。
        // cos(甲,乙)=0.5 < 0.75 → 断开。若回落缺失（阈值 NaN），比较恒为 false 会合并成一块。
        List<TextChunk> chunks = MarkdownChunker.chunkSemantic(
                "# 主题\n\n甲段落。\n\n---\n\n乙段落。",
                Map.of(), embeddingModel,
                new MarkdownChunker.SemanticOptions(800, 0, " > ", 0.75d, 0.5d, 64));

        assertThat(chunks).hasSize(2);
    }

    @Test
    void percentileBreakpointIgnoresProtectedBlocksWithMatchingText() {
        List<MarkdownDocumentParser.Block> blocks = List.of(
                new MarkdownDocumentParser.Block(MarkdownDocumentParser.BlockType.PARAGRAPH, "same", 0, null),
                new MarkdownDocumentParser.Block(MarkdownDocumentParser.BlockType.CODE, "same", 0, null),
                new MarkdownDocumentParser.Block(MarkdownDocumentParser.BlockType.PARAGRAPH, "same", 0, null));
        MarkdownDocumentParser.Section section = new MarkdownDocumentParser.Section(Map.of(), blocks);

        // 受保护块即使文本与已嵌入文本块相同也不参与相邻对：没有样本时回落到绝对阈值。
        // 区分度：只按文本查向量时会得到一对相似度 1.0，分位数阈值为 1.0 而不是回落值。
        double threshold = MarkdownChunker.breakpointThreshold(
                List.of(section), Map.of("same", new float[]{1f, 0f}), 0.75d, 0.5d);

        assertThat(threshold).isEqualTo(0.75d);
    }

    @Test
    void overlapIsCappedAtHalfOfMax() {
        String markdown = ("字".repeat(50) + "\n\n").repeat(4);

        // overlap 超过上限一半时与恰好一半等价（上限在 10% 回落判断之前生效）
        assertThat(MarkdownChunker.chunk(markdown, 20, 100, " > ", Map.of()))
                .isEqualTo(MarkdownChunker.chunk(markdown, 20, 10, " > ", Map.of()));
    }
}
