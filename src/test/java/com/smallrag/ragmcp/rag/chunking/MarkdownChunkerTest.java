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
        assertThat(chunks).anySatisfy(chunk -> {
            if (chunk.text().contains("public class Demo")) {
                assertThat(chunk.text()).contains("```java").contains("```");
            }
        });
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
                .containsEntry("wikilinks", "另一篇笔记");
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
                """, 500, 0, " > ", Map.of(), model, 0.9, 0d, 64);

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
                """, 500, 0, " > ", Map.of(), model, 0.9, 0d, 64);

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
                "甲句一。甲句二。乙句一。", 10, 0, " > ", Map.of(), model, 0.9, 0d, 64);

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
                "Dr. Smith arrived. He left.", 5, 0, " > ", Map.of(), model, 0.9, 0d, 64);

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
    void blankInputReturnsEmptyList() {
        assertThat(MarkdownChunker.chunk("  \n ", 100, 0, " > ", Map.of())).isEmpty();
        assertThat(MarkdownChunker.chunk(null, 100, 0, " > ", Map.of())).isEmpty();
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
}
