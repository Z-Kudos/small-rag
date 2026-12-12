package com.smallrag.ragmcp.rag.chunking;

import com.smallrag.ragmcp.rag.chunking.MarkdownDocumentParser.Block;
import com.smallrag.ragmcp.rag.chunking.MarkdownDocumentParser.BlockType;
import com.smallrag.ragmcp.rag.chunking.MarkdownDocumentParser.ParsedDocument;
import org.junit.jupiter.api.Test;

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
}
