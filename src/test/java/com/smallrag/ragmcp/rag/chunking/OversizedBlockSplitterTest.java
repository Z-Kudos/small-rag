package com.smallrag.ragmcp.rag.chunking;

import com.smallrag.ragmcp.rag.chunking.MarkdownDocumentParser.Block;
import com.smallrag.ragmcp.rag.chunking.MarkdownDocumentParser.BlockType;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * @author zjk
 */
class OversizedBlockSplitterTest {

    @Test
    void splitsOversizedChineseParagraphWithoutExceedingMax() {
        String text = "这是一段中文内容，用于测试切分。".repeat(80);

        List<String> pieces = OversizedBlockSplitter.split(
                new Block(BlockType.PARAGRAPH, text, 0, null), 120, 20);

        assertThat(pieces).isNotEmpty();
        assertThat(pieces).allSatisfy(piece -> {
            assertThat(piece).isNotBlank();
            // 用切分器自己的度量断言上限，而不是 UTF-16 长度
            assertThat(TextWeights.weight(piece)).isLessThanOrEqualTo(120);
        });
    }

    @Test
    void oversizedTableSlicesRepeatHeaderRowAndKeepEverySourceRow() {
        String header = "| 名称 | 值 |\n| --- | --- |";
        String table = header + "\n"
                + "| alpha | 1 |\n| beta | 2 |\n| gamma | 3 |";

        List<String> pieces = OversizedBlockSplitter.split(
                new Block(BlockType.TABLE, table, 0, null), 13, 0);

        // 每个切片都带表头与分隔行，且权重不超上限
        assertThat(pieces.size()).isGreaterThan(1);
        assertThat(pieces).allSatisfy(piece -> {
            assertThat(piece).startsWith(header);
            assertThat(TextWeights.weight(piece)).isLessThanOrEqualTo(13);
        });
        // 区分度：只断言“含表头”时，数据行被丢弃/重排仍会通过；
        // 这里按序拼回数据行必须与原文完全一致
        List<String> dataGroups = new ArrayList<>();
        for (String piece : pieces) {
            dataGroups.add(piece.substring(header.length() + 1));
        }
        assertThat(String.join("\n", dataGroups))
                .isEqualTo("| alpha | 1 |\n| beta | 2 |\n| gamma | 3 |");
    }

    @Test
    void oversizedFencedCodeSlicesRepeatFenceAndKeepEverySourceLine() {
        String inner = "lineOne();\nlineTwo();\nlineThree();\nlineFour();";
        String code = "```java\n" + inner + "\n```";

        List<String> pieces = OversizedBlockSplitter.split(
                new Block(BlockType.CODE, code, 0, null), 10, 0);

        assertThat(pieces.size()).isGreaterThan(1);
        // 每个切片（不只是含首尾行的）都必须补齐围栏
        assertThat(pieces).allSatisfy(piece -> {
            assertThat(piece).startsWith("```java").endsWith("```");
            assertThat(TextWeights.weight(piece)).isLessThanOrEqualTo(10);
        });
        // 区分度：代码行被丢弃时这里失败
        List<String> contents = pieces.stream()
                .map(piece -> piece.substring("```java\n".length(),
                        piece.length() - "\n```".length()))
                .toList();
        assertThat(String.join("\n", contents)).isEqualTo(inner);
    }

    @Test
    void oversizedMathBlockWithBlankInnerLinesIsKept() {
        // 块未超长：整块原样保留（回归守卫）
        Block small = new Block(BlockType.MATH, "$$\n\n\n$$", 0, null);
        assertThat(OversizedBlockSplitter.split(small, 3, 0)).containsExactly(small.text());

        // 真正触发空行组拆分：内层全为空行、块超长（weight > 3）且 splitMath 预算为正
        String oversized = "$$" + "\n".repeat(9) + "$$";
        assertThat(TextWeights.weight(oversized)).isGreaterThan(3);

        List<String> pieces = OversizedBlockSplitter.split(
                new Block(BlockType.MATH, oversized, 0, null), 3, 0);

        assertThat(pieces).isNotEmpty().allSatisfy(piece ->
                assertThat(piece).startsWith("$$\n").endsWith("\n$$"));
        // 区分度：空行组被丢弃时拼接结果比原文短
        List<String> lines = Arrays.asList(oversized.split("\n", -1));
        String expectedInner = String.join("\n", lines.subList(1, lines.size() - 1));
        List<String> groups = pieces.stream()
                .map(piece -> piece.substring("$$\n".length(), piece.length() - "\n$$".length()))
                .toList();
        assertThat(String.join("\n", groups)).isEqualTo(expectedInner);
    }

    @Test
    void fractionalBudgetBelowOneStillRespectsMaxChars() {
        // 预算 = maxChars - 围栏开销 = 0.5（0 < budget < 1）：硬切至少 1 个当量，
        // 旧实现会产出权重 2.5 > 2 的片段
        String oversized = "$$\n" + "字".repeat(3) + "\n$$";
        assertThat(TextWeights.weight(oversized)).isGreaterThan(2);

        List<String> pieces = OversizedBlockSplitter.split(
                new Block(BlockType.MATH, oversized, 0, null), 2, 0);

        assertThat(pieces).isNotEmpty().allSatisfy(piece ->
                assertThat(TextWeights.weight(piece)).isLessThanOrEqualTo(2));
    }

    @Test
    void hardSplitLineKeepsLeadingIndentation() {
        String line = "    " + "x".repeat(40);

        List<String> pieces = OversizedBlockSplitter.split(
                new Block(BlockType.CODE, line, 0, null), 5, 0);

        // 旧实现经 TextChunker.chunk 的 strip 丢掉 4 个前导空格
        assertThat(String.join("", pieces)).isEqualTo(line);
        assertThat(pieces).allSatisfy(piece ->
                assertThat(TextWeights.weight(piece)).isLessThanOrEqualTo(5));
        assertThat(pieces.getFirst()).startsWith("    ");
    }

    @Test
    void fencedCodeSlicesKeepDelimiterIndentation() {
        String code = "  ```java\n" + "lineOne();\nlineTwo();\nlineThree();\nlineFour();\n" + "  ```";

        List<String> pieces = OversizedBlockSplitter.split(
                new Block(BlockType.CODE, code, 0, null), 10, 0);

        assertThat(pieces.size()).isGreaterThan(1);
        assertThat(pieces).allSatisfy(piece -> {
            // 解析器保留围栏缩进，拆分重建的每个片段也必须保留
            assertThat(piece).startsWith("  ```java").endsWith("  ```");
            assertThat(TextWeights.weight(piece)).isLessThanOrEqualTo(10);
        });
    }

    @Test
    void mathSlicesKeepDelimiterIndentation() {
        String math = "  $$\n" + "x = 1\n".repeat(4) + "  $$";

        List<String> pieces = OversizedBlockSplitter.split(
                new Block(BlockType.MATH, math, 0, null), 7, 0);

        assertThat(pieces.size()).isGreaterThan(1);
        assertThat(pieces).allSatisfy(piece -> {
            assertThat(piece).startsWith("  $$\n").endsWith("\n  $$");
            assertThat(TextWeights.weight(piece)).isLessThanOrEqualTo(7);
        });
    }
}
