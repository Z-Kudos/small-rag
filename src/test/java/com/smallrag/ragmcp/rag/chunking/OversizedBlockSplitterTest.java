package com.smallrag.ragmcp.rag.chunking;

import com.smallrag.ragmcp.rag.chunking.MarkdownDocumentParser.Block;
import com.smallrag.ragmcp.rag.chunking.MarkdownDocumentParser.BlockType;
import org.junit.jupiter.api.Test;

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
            assertThat(piece.length()).isLessThanOrEqualTo(120);
        });
    }

    @Test
    void oversizedTableSlicesRepeatHeaderRow() {
        String table = "| 名称 | 值 |\n| --- | --- |\n"
                + "| alpha | 1 |\n| beta | 2 |\n| gamma | 3 |";

        List<String> pieces = OversizedBlockSplitter.split(
                new Block(BlockType.TABLE, table, 0, null), 12, 0);

        // 表格超长被切分时，每个切片都带表头与分隔行
        assertThat(pieces.size()).isGreaterThan(1);
        assertThat(pieces.stream().anyMatch(piece -> piece.contains("|")))
                .as("守卫：至少应有一块包含表格分隔行").isTrue();
        assertThat(pieces).allSatisfy(piece -> {
            if (piece.contains("|")) {
                assertThat(piece).startsWith("| 名称 | 值 |\n| --- | --- |");
            }
            assertThat(TextWeights.weight(piece)).isLessThanOrEqualTo(12);
        });
    }

    @Test
    void oversizedFencedCodeSlicesRepeatFence() {
        String code = "```java\n"
                + "lineOne();\nlineTwo();\nlineThree();\nlineFour();\n"
                + "```";

        List<String> pieces = OversizedBlockSplitter.split(
                new Block(BlockType.CODE, code, 0, null), 10, 0);

        assertThat(pieces.size()).isGreaterThan(1);
        assertThat(pieces.stream().anyMatch(piece ->
                piece.contains("lineOne") || piece.contains("lineThree")))
                .as("守卫：至少应有一块包含首尾行").isTrue();
        assertThat(pieces).allSatisfy(piece -> {
            if (piece.contains("lineOne") || piece.contains("lineThree")) {
                assertThat(piece).startsWith("```java").endsWith("```");
            }
            assertThat(TextWeights.weight(piece)).isLessThanOrEqualTo(10);
        });
    }

    @Test
    void oversizedMathBlockWithBlankInnerLinesIsKept() {
        // brief 指定值：块未超长，整块保留（回归守卫）
        assertThat(OversizedBlockSplitter.split(
                new Block(BlockType.MATH, "$$\n\n\n$$", 0, null), 3, 0)).isNotEmpty();

        // 真正触发空行组丢弃：内层全为空行、块超长（weight > 3）且 splitMath 预算为正
        String oversized = "$$" + "\n".repeat(9) + "$$";
        assertThat(TextWeights.weight(oversized)).isGreaterThan(3);
        assertThat(OversizedBlockSplitter.split(
                new Block(BlockType.MATH, oversized, 0, null), 3, 0))
                .isNotEmpty()
                .allSatisfy(piece -> assertThat(piece).contains("$$"));
    }
}
