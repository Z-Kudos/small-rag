package com.smallrag.ragmcp.rag.chunking;

import com.smallrag.ragmcp.rag.chunking.MarkdownDocumentParser.Block;
import com.smallrag.ragmcp.rag.chunking.MarkdownDocumentParser.BlockType;
import com.smallrag.ragmcp.rag.chunking.MarkdownDocumentParser.ParsedDocument;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * @author zjk
 */
class MarkdownDocumentParserTest {

    @Test
    void hashInsideFencedCodeIsNotTreatedAsHeading() {
        String markdown = """
                # 指南

                ```python
                # 这是注释，不是标题
                def main():
                    pass
                ```

                结尾段落。
                """;

        ParsedDocument document = MarkdownDocumentParser.parse(markdown, " > ", Map.of());

        // 若代码块内的 # 行被误判为标题，heading_path 会变成
        // "指南 > 这是注释，不是标题"；正确行为是全程保持"指南"，
        // 注释行留在正文里，不产生独立 section
        String joined = document.blocks().stream().map(Block::text).collect(Collectors.joining("\n\n"));
        assertThat(joined).contains("# 这是注释，不是标题").contains("结尾段落。");
        assertThat(document.sections()).allSatisfy(section ->
                assertThat(section.metadata()).containsEntry("heading_path", "指南"));
    }

    @Test
    void hashIncludeAndHashTagOutsideHeadingsAreNotHeadings() {
        String markdown = """
                # 指南

                #include <stdio.h>

                正文提到标签 #todo 标记。

                ####### 七个井号不是标题

                仍是正文。
                """;

        ParsedDocument document = MarkdownDocumentParser.parse(markdown, " > ", Map.of());

        // #include（# 后无空格）、行中 #tag、#######（7 个 #）都不构成标题，
        // 全部落在"指南"一个 section 内
        String joined = document.blocks().stream().map(Block::text).collect(Collectors.joining("\n\n"));
        assertThat(document.sections()).hasSize(1);
        assertThat(joined).contains("#include").contains("#todo").contains("#######");
        assertThat(document.sections().get(0).metadata()).containsEntry("heading_path", "指南");
    }

    @Test
    void nestedFenceWithLongerOuterFenceKeepsInnerFenceIntact() {
        // 外层四反引号围栏包裹含三反引号代码的 Markdown 教程片段
        String markdown = """
                # 示例

                ````markdown
                ```python
                # 内层注释
                print("hi")
                ```
                ````

                结尾段落。
                """;

        ParsedDocument document = MarkdownDocumentParser.parse(markdown, " > ", Map.of());

        // 内层 ``` 不会提前闭合外层 ````：# 内层注释 留在代码块内，
        // heading_path 全程保持"示例"
        String joined = document.blocks().stream().map(Block::text).collect(Collectors.joining("\n\n"));
        assertThat(joined).contains("```python").contains("# 内层注释").contains("````");
        assertThat(document.sections()).allSatisfy(section ->
                assertThat(section.metadata()).containsEntry("heading_path", "示例"));
    }

    @Test
    void indentedFenceInsideCodeBlockDoesNotCloseIt() {
        // 围栏内的缩进围栏是代码示例，不能提前关闭外层代码块
        ParsedDocument document = MarkdownDocumentParser.parse(
                "```markdown\n# 教程\n\n    ```\n    still code\n    ```\n", " > ", Map.of());

        assertThat(document.blocks()).singleElement().satisfies(block -> {
            assertThat(block.type()).isEqualTo(BlockType.CODE);
            assertThat(block.text()).contains("still code");
        });
    }

    @Test
    void fencedCodeKeepsTrailingWhitespace() {
        ParsedDocument document = MarkdownDocumentParser.parse(
                "```\ncode  \n```\n", " > ", Map.of());

        // 代码的空白属于内容：只允许剥掉围栏行本身的尾随空白
        assertThat(document.blocks()).singleElement()
                .satisfies(block -> assertThat(block.text()).contains("code  "));
    }

    @Test
    void frontMatterBlockScalarRespectsStyle() {
        ParsedDocument literal = MarkdownDocumentParser.parse(
                "---\ntitle: X\ndescription: |\n  第一行\n  第二行\n---\n正文", " > ", Map.of());
        assertThat(literal.sections().getFirst().metadata())
                .containsEntry("frontmatter_description", "第一行\n第二行");

        ParsedDocument folded = MarkdownDocumentParser.parse(
                "---\ntitle: X\ndescription: >\n  第一行\n  第二行\n---\n正文", " > ", Map.of());
        assertThat(folded.sections().getFirst().metadata())
                .containsEntry("frontmatter_description", "第一行 第二行");
    }

    @Test
    void keepsTableIntact() {
        String markdown = """
                # 数据

                | 名称 | 值 |
                | --- | --- |
                | alpha | 1 |
                | beta | 2 |
                """;

        ParsedDocument document = MarkdownDocumentParser.parse(markdown, " > ", Map.of());

        assertThat(document.sections()).hasSize(1);
        assertThat(document.blocks())
                .filteredOn(block -> block.type() == BlockType.TABLE)
                .singleElement()
                .satisfies(block -> assertThat(block.text())
                        .contains("| 名称 | 值 |")
                        .contains("| alpha | 1 |")
                        .contains("| beta | 2 |"));
    }

    @Test
    void extractsFrontMatterMetadataAndExcludesItFromText() {
        String markdown = """
                ---
                title: 测试笔记
                tags: [rag, markdown]
                aliases:
                  - 知识库
                ---
                # 标题

                正文内容。
                """;

        ParsedDocument document = MarkdownDocumentParser.parse(markdown, " > ", Map.of());

        assertThat(document.sections()).isNotEmpty();
        assertThat(document.sections()).allSatisfy(section -> assertThat(section.metadata())
                .containsEntry("frontmatter_title", "测试笔记")
                .containsEntry("frontmatter_tags", "rag, markdown")
                .containsEntry("frontmatter_aliases", "知识库"));
        assertThat(document.blocks()).allSatisfy(block ->
                assertThat(block.text()).doesNotContain("title: 测试笔记"));
    }

    @Test
    void classifiesStructuralBlockTypes() {
        String markdown = """
                # 标题

                - 列表项

                > 引用

                中间段落。

                > [!NOTE]
                > callout 内容

                $$
                x^2
                $$

                    indented code

                ---

                段落
                """;

        List<BlockType> types = MarkdownDocumentParser.parse(markdown, " > ", Map.of())
                .blocks().stream().map(Block::type).toList();

        // 区分度：块分支顺序被改坏（如列表/引用落入段落）时缺失对应类型
        assertThat(types).contains(BlockType.HEADING, BlockType.LIST_ITEM, BlockType.QUOTE,
                BlockType.CALLOUT, BlockType.MATH, BlockType.CODE, BlockType.HR,
                BlockType.PARAGRAPH);
    }

    @Test
    void setextUnderlineTakesPrecedenceOverHorizontalRule() {
        ParsedDocument document = MarkdownDocumentParser.parse("标题行\n---\n正文", " > ", Map.of());

        // “段落行 + ---”先按 Setext 二级标题解析，而不是段落 + 水平线
        Block first = document.blocks().getFirst();
        assertThat(first.type()).isEqualTo(BlockType.HEADING);
        assertThat(first.headingLevel()).isEqualTo(2);
        assertThat(first.headingText()).isEqualTo("标题行");
    }

    @Test
    void quoteFollowedByDashStaysQuotePlusHorizontalRule() {
        ParsedDocument document = MarkdownDocumentParser.parse("> 引用\n---\n正文", " > ", Map.of());

        // 与 Setext 互斥的反例：引用行不是标题候选
        assertThat(document.blocks()).extracting(Block::type)
                .contains(BlockType.QUOTE, BlockType.HR);
    }

    @Test
    void indentedFrontMatterDelimiterDoesNotCloseFrontMatterEarly() {
        // YAML block scalar 的内容行可以合法是缩进的 ---；关闭分隔符只认列 0
        String markdown = """
                ---
                description: |
                  ---
                title: 标题
                ---
                正文。
                """;

        ParsedDocument document = MarkdownDocumentParser.parse(markdown, " > ", Map.of());

        assertThat(document.sections()).isNotEmpty();
        assertThat(document.sections()).allSatisfy(section -> assertThat(section.metadata())
                .containsEntry("frontmatter_title", "标题")
                .containsEntry("frontmatter_description", "---"));
        assertThat(document.blocks()).noneMatch(block -> block.text().contains("title: 标题"));
        assertThat(document.blocks()).anyMatch(block -> block.text().contains("正文。"));
    }

    @Test
    void atxHeadingAllowsUpToThreeLeadingSpaces() {
        // 标题不在文档首行，避免文档级 strip() 掩盖前导空格
        ParsedDocument document = MarkdownDocumentParser.parse(
                "前言。\n\n   ## 缩进标题\n\n正文。", " > ", Map.of());

        assertThat(document.blocks())
                .filteredOn(block -> block.type() == BlockType.HEADING)
                .singleElement()
                .satisfies(heading -> {
                    assertThat(heading.headingLevel()).isEqualTo(2);
                    assertThat(heading.headingText()).isEqualTo("缩进标题");
                });
        assertThat(document.sections()).anySatisfy(section -> assertThat(section.metadata())
                .containsEntry("heading_path", "缩进标题"));
    }

    @Test
    void fourSpaceIndentedHashLineStaysIndentedCode() {
        ParsedDocument document = MarkdownDocumentParser.parse("段落。\n\n    # 注释不是标题", " > ", Map.of());

        // ATX 只允许 0-3 个前导空格；4 空格仍是缩进代码
        assertThat(document.blocks())
                .filteredOn(block -> block.type() == BlockType.CODE)
                .singleElement()
                .satisfies(block -> assertThat(block.text()).contains("# 注释不是标题"));
        assertThat(document.blocks()).noneMatch(block -> block.type() == BlockType.HEADING);
    }

    @Test
    void tableStopsBeforeFollowingHeadingOrQuote() {
        String markdown = """
                | a | b |
                | --- | --- |
                | 1 | 2 |
                # 标题 | 带管道
                > 引用 | 带管道
                """;

        ParsedDocument document = MarkdownDocumentParser.parse(markdown, " > ", Map.of());

        assertThat(document.blocks())
                .filteredOn(block -> block.type() == BlockType.TABLE)
                .singleElement()
                .satisfies(block -> assertThat(block.text())
                        .contains("| 1 | 2 |")
                        .doesNotContain("标题")
                        .doesNotContain("引用"));
        assertThat(document.blocks()).anySatisfy(block -> {
            assertThat(block.type()).isEqualTo(BlockType.HEADING);
            assertThat(block.headingText()).isEqualTo("标题 | 带管道");
        });
        assertThat(document.blocks()).anyMatch(block -> block.type() == BlockType.QUOTE);
    }

    @Test
    void tableRowFollowedByDashRuleStaysInTable() {
        String markdown = """
                | a | b |
                | --- | --- |
                | 1 | 2 |
                ---
                正文
                """;

        ParsedDocument document = MarkdownDocumentParser.parse(markdown, " > ", Map.of());

        // 表格行后的 --- 是水平线，不能把表格行升级成 Setext 标题
        assertThat(document.blocks())
                .filteredOn(block -> block.type() == BlockType.TABLE)
                .singleElement()
                .satisfies(block -> assertThat(block.text()).contains("| 1 | 2 |"));
        assertThat(document.blocks()).noneMatch(block -> block.type() == BlockType.HEADING);
        assertThat(document.blocks()).anyMatch(block -> block.type() == BlockType.HR);
    }

    @Test
    void fencedCodeKeepsOpeningFenceIndentation() {
        ParsedDocument document = MarkdownDocumentParser.parse(
                "段落。\n\n  ```java\n  int x = 1;\n  ```", " > ", Map.of());

        assertThat(document.blocks())
                .filteredOn(block -> block.type() == BlockType.CODE)
                .singleElement()
                .satisfies(block -> assertThat(block.text())
                        .startsWith("  ```java")
                        .contains("  int x = 1;"));
    }

    @Test
    void mathBlockKeepsDelimiterIndentation() {
        ParsedDocument document = MarkdownDocumentParser.parse(
                "段落。\n\n  $$\n  x^2\n  $$", " > ", Map.of());

        assertThat(document.blocks())
                .filteredOn(block -> block.type() == BlockType.MATH)
                .singleElement()
                .satisfies(block -> assertThat(block.text())
                        .startsWith("  $$")
                        .contains("  x^2"));
    }

    @Test
    void indentedCodeKeepsLineIndentationAndDropsTrailingBlankLines() {
        ParsedDocument document = MarkdownDocumentParser.parse(
                "段落。\n\n    first\n      second\n\n结尾。", " > ", Map.of());

        assertThat(document.blocks())
                .filteredOn(block -> block.type() == BlockType.CODE)
                .singleElement()
                .satisfies(block -> assertThat(block.text()).isEqualTo("    first\n      second"));
    }

    @Test
    void leadingIndentedCodeKeepsIndentationInsteadOfBecomingParagraph() {
        ParsedDocument document = MarkdownDocumentParser.parse(
                "    first\n      second\n\n正文。", " > ", Map.of());

        // 文档级 strip 会把首行缩进吃掉：首块必须是缩进代码，而不是普通段落
        assertThat(document.blocks().getFirst().type()).isEqualTo(BlockType.CODE);
        assertThat(document.blocks().getFirst().text()).isEqualTo("    first\n      second");
    }

    @Test
    void fourSpaceIndentedFenceAndRuleAreIndentedCode() {
        ParsedDocument document = MarkdownDocumentParser.parse(
                "    ```\n    code\n    ```\n\n    ---", " > ", Map.of());

        // 4 空格缩进属于缩进代码：围栏与 --- 都不能被当成真实结构
        assertThat(document.blocks()).noneMatch(block -> block.type() == BlockType.HR);
        assertThat(document.blocks())
                .filteredOn(block -> block.type() == BlockType.CODE)
                .anySatisfy(block -> assertThat(block.text()).contains("    ```"));
    }

    @Test
    void unclosedSingleLineMathStartCollectsFollowingLines() {
        ParsedDocument document = MarkdownDocumentParser.parse(
                "$$ E = mc^2\nmore math\n$$", " > ", Map.of());

        // 行首 $$ 但未闭合：必须开启多行数学块直到闭合，而不是把首行单独收为 MATH
        assertThat(document.blocks()).singleElement()
                .satisfies(block -> {
                    assertThat(block.type()).isEqualTo(BlockType.MATH);
                    assertThat(block.text()).contains("more math");
                });
    }

    @Test
    void unclosedMathStartDoesNotSwallowFollowingContent() {
        ParsedDocument document = MarkdownDocumentParser.parse(
                "$$ 价格说明\n\n后续正文。", " > ", Map.of());

        // 没有闭合 $$：首行只是普通段落，后续正文必须独立成段
        assertThat(document.blocks()).extracting(Block::type)
                .containsExactly(BlockType.PARAGRAPH, BlockType.PARAGRAPH);
        assertThat(document.blocks().getFirst().text()).isEqualTo("$$ 价格说明");
        assertThat(document.blocks().getLast().text()).isEqualTo("后续正文。");
    }

    @Test
    void indentedMathStartIsIndentedCode() {
        ParsedDocument document = MarkdownDocumentParser.parse(
                "    $$ x\n    code", " > ", Map.of());

        assertThat(document.blocks()).singleElement()
                .satisfies(block -> assertThat(block.type()).isEqualTo(BlockType.CODE));
    }

    @Test
    void frontMatterFlowSequenceSplitsOnlyTopLevelCommas() {
        String markdown = """
                ---
                tags: ["a,b", c]
                ---
                正文
                """;

        ParsedDocument document = MarkdownDocumentParser.parse(markdown, " > ", Map.of());

        // 旧实现按裸逗号切分：得到 "\"a, b\", c"
        assertThat(document.sections().getFirst().metadata())
                .containsEntry("frontmatter_tags", "a,b, c");
    }

    @Test
    void frontMatterBodyKeepsFirstLineIndent() {
        String markdown = "---\ntitle: 标题\n---\n    first\n      second\n\n正文。";

        ParsedDocument document = MarkdownDocumentParser.parse(markdown, " > ", Map.of());

        // 与无 frontmatter 时一致：只去前导空行与尾部空白，strip() 会吃掉首行缩进
        assertThat(document.blocks().getFirst().type()).isEqualTo(BlockType.CODE);
        assertThat(document.blocks().getFirst().text()).isEqualTo("    first\n      second");
    }

    @Test
    void unknownKeyBlockBetweenHorizontalRulesStaysBody() {
        // "Note:" 不是已知 frontmatter 键：不能整段吞掉，正文必须保留
        ParsedDocument document = MarkdownDocumentParser.parse("---\nNote: 正文\n---", " > ", Map.of());

        assertThat(document.blocks()).isNotEmpty();
        assertThat(document.blocks().stream().map(Block::text).collect(Collectors.joining("\n")))
                .contains("Note: 正文");
        assertThat(document.sections()).isNotEmpty();
        assertThat(document.sections()).allSatisfy(section -> assertThat(section.metadata())
                .doesNotContainKey("frontmatter_title")
                .doesNotContainKey("frontmatter_tags")
                .doesNotContainKey("frontmatter_aliases")
                .doesNotContainKey("frontmatter_description"));
    }

    @Test
    void knownFrontMatterKeyStillStripsBlock() {
        ParsedDocument document = MarkdownDocumentParser.parse(
                "---\ntitle: X\n---\n正文。", " > ", Map.of());

        assertThat(document.sections()).isNotEmpty();
        assertThat(document.sections()).allSatisfy(section -> assertThat(section.metadata())
                .containsEntry("frontmatter_title", "X"));
        assertThat(document.blocks()).noneMatch(block -> block.text().contains("title: X"));
        assertThat(document.blocks()).anyMatch(block -> block.text().contains("正文。"));
    }

    @Test
    void knownKeyMatchingIgnoresCaseAndSurroundingSpaces() {
        ParsedDocument document = MarkdownDocumentParser.parse(
                "---\n  TAGS : [a, b]\n---\n正文。", " > ", Map.of());

        // 缩进行是续行，不算键：没有列 0 的已知键 → 正文保留
        assertThat(document.blocks()).anyMatch(block -> block.text().contains("TAGS"));

        ParsedDocument columnZero = MarkdownDocumentParser.parse(
                "---\nTAGS : [a, b]\n---\n正文。", " > ", Map.of());

        assertThat(columnZero.sections().getFirst().metadata())
                .containsEntry("frontmatter_tags", "a, b");
    }

    @Test
    void unknownKeysWithOneKnownKeyAreFrontMatter() {
        ParsedDocument document = MarkdownDocumentParser.parse(
                "---\ndraft: true\ntitle: X\n---\n正文。", " > ", Map.of());

        // 至少一个已知键就按 frontmatter 处理（未知键仍被剔除，只是不进元数据）
        assertThat(document.sections().getFirst().metadata()).containsEntry("frontmatter_title", "X");
        assertThat(document.blocks()).noneMatch(block -> block.text().contains("draft: true"));
    }

    @Test
    void commentLineWithKnownKeyIsNotAFrontMatterKey() {
        ParsedDocument document = MarkdownDocumentParser.parse(
                "---\n# title: X\n---\n正文。", " > ", Map.of());

        // 注释不是键（parseFrontMatterMetadata 同样跳过）：块内无已知键 → 正文保留
        assertThat(document.blocks().stream().map(Block::text).collect(Collectors.joining("\n")))
                .contains("# title: X");
    }

    @Test
    void fourDollarSignsIsSingleLineMathNotMultilineStart() {
        ParsedDocument document = MarkdownDocumentParser.parse("$$$$\n\n正文。", " > ", Map.of());

        // 区分度：旧判定 length > 4，$$$$ 被当成多行数学块开头吞掉正文
        assertThat(document.blocks()).hasSize(2);
        assertThat(document.blocks().get(0).type()).isEqualTo(BlockType.MATH);
        assertThat(document.blocks().get(1).type()).isEqualTo(BlockType.PARAGRAPH);
        assertThat(document.blocks().get(1).text()).isEqualTo("正文。");
    }

    @Test
    void nestedListItemsStayInParentBlock() {
        // F-7-17：缩进的嵌套项属于外层列表块（leadingSpaces > indent 不断块）；
        // 同缩进的下一外层项才断块
        ParsedDocument document = MarkdownDocumentParser.parse(
                "- 外层项\n  - 内层项\n  1. 内层有序项\n- 外层二项", " > ", Map.of());

        assertThat(document.blocks()).extracting(Block::type)
                .containsExactly(BlockType.LIST_ITEM, BlockType.LIST_ITEM);
        assertThat(document.blocks().getFirst().text())
                .contains("外层项").contains("内层项").contains("内层有序项");
        assertThat(document.blocks().getLast().text()).isEqualTo("- 外层二项");
    }

    @Test
    void listContinuesAfterBlankLineWithIndentedContent() {
        // F-7-17：空行后跟缩进内容仍是同一列表块（blank 分支按下一非空行判定续行）；
        // 旧行为（遇空行即断块）会让续行内容掉成独立段落
        ParsedDocument document = MarkdownDocumentParser.parse(
                "- 项一\n\n  续行内容\n- 项二", " > ", Map.of());

        assertThat(document.blocks()).extracting(Block::type)
                .containsExactly(BlockType.LIST_ITEM, BlockType.LIST_ITEM);
        assertThat(document.blocks().getFirst().text())
                .contains("项一").contains("续行内容");
        assertThat(document.blocks().getLast().text()).isEqualTo("- 项二");
    }

    @Test
    void quoteContinuesAfterBlankLine() {
        // F-7-17：引用块空行续行（空行下邻行仍以 > 开头并入同一 QUOTE 块）
        ParsedDocument document = MarkdownDocumentParser.parse(
                "> 引用一\n\n> 引用二\n\n后续段落。", " > ", Map.of());

        assertThat(document.blocks()).extracting(Block::type)
                .containsExactly(BlockType.QUOTE, BlockType.PARAGRAPH);
        assertThat(document.blocks().getFirst().text())
                .contains("引用一").contains("引用二");
    }

    @Test
    void indentedQuoteAndListLinesAreIndentedCode() {
        // F-7-2（行为变更）：顶层 4 空格/制表符缩进的 > 与 - 项按 CommonMark 是缩进代码，
        // 不得先被引用/列表分支吃掉（数学分支已有同款 !isIndentedCodeLine 守卫）
        ParsedDocument quoted = MarkdownDocumentParser.parse(
                "    > 不是引用，是代码示例", " > ", Map.of());
        assertThat(quoted.blocks()).singleElement().satisfies(block -> {
            assertThat(block.type()).isEqualTo(BlockType.CODE);
            assertThat(block.text()).contains("> 不是引用");
        });

        ParsedDocument listed = MarkdownDocumentParser.parse(
                "    - 不是列表，是代码示例", " > ", Map.of());
        assertThat(listed.blocks()).singleElement().satisfies(block -> {
            assertThat(block.type()).isEqualTo(BlockType.CODE);
            assertThat(block.text()).contains("- 不是列表");
        });
    }

    @Test
    void setextUnderlineAllowsAtMostThreeLeadingSpaces() {
        // F-7-3（行为变更）：下划线行 4+ 空格缩进只是段落续行，不是 Setext 下划线
        ParsedDocument indented = MarkdownDocumentParser.parse(
                "标题文字\n    ---", " > ", Map.of());
        assertThat(indented.blocks()).extracting(Block::type)
                .containsExactly(BlockType.PARAGRAPH);
        assertThat(indented.blocks().getFirst().text())
                .contains("标题文字").contains("---");

        // 3 空格仍可升级（守卫上限不误杀合法 Setext）
        ParsedDocument legal = MarkdownDocumentParser.parse(
                "标题文字\n   ---", " > ", Map.of());
        assertThat(legal.blocks()).singleElement().satisfies(block -> {
            assertThat(block.type()).isEqualTo(BlockType.HEADING);
            assertThat(block.headingText()).isEqualTo("标题文字");
        });
    }

    @Test
    void multiLineParagraphPlusUnderlineBecomesWholeHeading() {
        // F-7-4（行为变更）：a\nb\n--- 是内容为 "a\nb" 的两行 Setext 标题，
        // 旧行为拆成“段落 a”+“标题 b”丢一行
        ParsedDocument document = MarkdownDocumentParser.parse(
                "第一行\n第二行\n---\n\n正文。", " > ", Map.of());

        assertThat(document.blocks()).extracting(Block::type)
                .containsExactly(BlockType.HEADING, BlockType.PARAGRAPH);
        assertThat(document.blocks().getFirst().headingText())
                .contains("第一行").contains("第二行");
        assertThat(document.blocks().getFirst().text())
                .contains("第一行").contains("第二行");
    }

    @Test
    void quoteAndListSupportLazyContinuation() {
        // F-7-5（行为变更）：无标记的普通行紧跟引用/列表首行时是惰性续行，仍属同一块
        ParsedDocument quoted = MarkdownDocumentParser.parse(
                "> 引用首行\n惰性续行\n\n后续段落。", " > ", Map.of());
        assertThat(quoted.blocks()).extracting(Block::type)
                .containsExactly(BlockType.QUOTE, BlockType.PARAGRAPH);
        assertThat(quoted.blocks().getFirst().text())
                .contains("引用首行").contains("惰性续行");

        ParsedDocument listed = MarkdownDocumentParser.parse(
                "- 列表首行\n惰性续行\n\n后续段落。", " > ", Map.of());
        assertThat(listed.blocks()).extracting(Block::type)
                .containsExactly(BlockType.LIST_ITEM, BlockType.PARAGRAPH);
        assertThat(listed.blocks().getFirst().text())
                .contains("列表首行").contains("惰性续行");
    }

    @Test
    void singleColumnTableIsRecognized() {
        // F-7-6（行为变更）：单列表格 | a | / | --- | 是 GFM 合法表格（旧分隔行至少两格）
        ParsedDocument document = MarkdownDocumentParser.parse(
                "| 列 |\n| --- |\n| 值 |", " > ", Map.of());

        assertThat(document.blocks()).singleElement().satisfies(block -> {
            assertThat(block.type()).isEqualTo(BlockType.TABLE);
            assertThat(block.text()).contains("| 列 |").contains("| 值 |");
        });
    }

    @Test
    void tableHeaderWithFewerCellsThanSeparatorIsNotTable() {
        // GFM 要求表头与分隔行单元格数一致：| a | b | + | --- | 不是表格（cmark 同判，r9 也是段落）
        ParsedDocument document = MarkdownDocumentParser.parse(
                "| a | b |\n| --- |\n", " > ", Map.of());

        assertThat(document.blocks()).extracting(Block::type)
                .containsExactly(BlockType.PARAGRAPH);
    }

    @Test
    void tableHeaderWithMoreCellsThanSeparatorIsNotTable() {
        // 反方向同样不一致：| a | + | --- | --- | 不是表格
        ParsedDocument document = MarkdownDocumentParser.parse(
                "| a |\n| --- | --- |\n", " > ", Map.of());

        assertThat(document.blocks()).extracting(Block::type)
                .containsExactly(BlockType.PARAGRAPH);
    }

    @Test
    void emptyHeaderCellStillCountsAsColumn() {
        // GFM 允许空表头格：| | b | 是两列（cmark-gfm/GitHub 同样渲染），不能因空值误拒
        ParsedDocument document = MarkdownDocumentParser.parse(
                "| | b |\n| --- | --- |\n| v1 | v2 |\n", " > ", Map.of());

        assertThat(document.blocks()).extracting(Block::type)
                .containsExactly(BlockType.TABLE);
    }

    @Test
    void interiorEmptyHeaderCellStillCountsAsColumn() {
        // 内部空单元格（| a || b |）同样是三列
        ParsedDocument document = MarkdownDocumentParser.parse(
                "| a || b |\n| --- | --- | --- |\n", " > ", Map.of());

        assertThat(document.blocks()).extracting(Block::type)
                .containsExactly(BlockType.TABLE);
    }

    @Test
    void pipeHeaderWithDashOnlyUnderlineIsSetextHeadingNotTable() {
        // GFM 表格要求分隔行也含单元格分隔（|）；纯 --- 不是一列分隔行。
        // CommonMark/cmark 对 a | b + --- 的输出是 <h2>a | b</h2>。
        ParsedDocument document = MarkdownDocumentParser.parse("a | b\n---\n", " > ", Map.of());

        assertThat(document.blocks()).singleElement().satisfies(block -> {
            assertThat(block.type()).isEqualTo(BlockType.HEADING);
            assertThat(block.headingLevel()).isEqualTo(2);
            assertThat(block.headingText()).isEqualTo("a | b");
        });
    }

    @Test
    void pipeHeaderWithPipeSeparatorRemainsTable() {
        // 守卫只看分隔行是否含 |：| 列 | + | --- | 仍是合法单列表格
        ParsedDocument document = MarkdownDocumentParser.parse("| 列 |\n| --- |\n", " > ", Map.of());

        assertThat(document.blocks()).singleElement()
                .satisfies(block -> assertThat(block.type()).isEqualTo(BlockType.TABLE));
    }

    @Test
    void blockScalarKeepsRelativeIndentation() {
        // F-7-19（行为变更）：| 字面块标量保留相对基准缩进的行内缩进，旧行为逐行 strip
        ParsedDocument document = MarkdownDocumentParser.parse(
                "---\ndescription: |\n  代码行\n    缩进的代码\n  尾行\n---\n正文", " > ", Map.of());

        assertThat(document.sections().getFirst().metadata())
                .containsEntry("frontmatter_description", "代码行\n  缩进的代码\n尾行");
    }

    @Test
    void emptyHeadingLineIsParagraphContent() {
        // F-7-12 锁定：# 后无标题文字的行不是标题、也不是块起始，须作段落内容收集
        // （为“空内容兜底改为显式失败”的重构守卫：改动后不得因此抛错或吞行）
        ParsedDocument document = MarkdownDocumentParser.parse(
                "# \n正文内容。", " > ", Map.of());

        assertThat(document.blocks()).extracting(Block::type)
                .containsExactly(BlockType.PARAGRAPH);
        assertThat(document.blocks().getFirst().text()).contains("#").contains("正文内容。");
    }

    @Test
    void indentedFrontMatterOpeningIsNotFrontMatter() {
        ParsedDocument document = MarkdownDocumentParser.parse(
                "  ---\ntitle: 标题\n---\n正文。", " > ", Map.of());

        // 开闭分隔符口径一致：只有列 0 的 --- 才是 frontmatter
        assertThat(document.blocks()).anyMatch(block -> block.text().contains("title: 标题"));
        assertThat(document.blocks()).anyMatch(block -> block.text().contains("正文。"));
    }
}
