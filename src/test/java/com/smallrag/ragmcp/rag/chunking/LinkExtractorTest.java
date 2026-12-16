package com.smallrag.ragmcp.rag.chunking;

import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * {@link LinkExtractor} 的单元测试。
 *
 * @author zjk
 */
class LinkExtractorTest {

    @Test
    void extractsInlineMarkdownLinks() {
        List<String> links = LinkExtractor.extract(" see [guide](docs/guide.md) and [ref](./ref.markdown) ");

        assertThat(links).containsExactly("docs/guide.md", "ref.markdown");
    }

    @Test
    void ignoresLinksInIndentedCodeBlocks() {
        String text = """
                [real](real.md)

                    [fake](fake.md) [[fake-wiki]]

                \t[fake-tab](fake-tab.md)

                [[real-wiki]]
                """;

        // 缩进代码块（4 空格或 tab）与围栏代码一样不是文档的真实链接
        assertThat(LinkExtractor.extract(text)).containsExactly("real.md", "real-wiki");
        assertThat(LinkExtractor.extractWikilinks(text)).containsExactly("real-wiki");
    }

    @Test
    void truncatesToMaxLinks() {
        StringBuilder text = new StringBuilder();
        for (int i = 0; i < 40; i++) {
            text.append("[x](doc-").append(i).append(".md) ");
        }

        assertThat(LinkExtractor.extract(text.toString())).hasSize(32);
    }

    @Test
    void capsMixedInlineAndWikilinksAtMaxLinks() {
        StringBuilder text = new StringBuilder();
        for (int i = 0; i < 31; i++) {
            text.append("[x](doc-").append(i).append(".md) ");
        }
        for (int i = 0; i < 5; i++) {
            text.append("[[wiki-").append(i).append("]] ");
        }

        List<String> links = LinkExtractor.extract(text.toString());

        // 两种类型共享上限：inline 先收集，第 32 项是第一个 wikilink
        assertThat(links).hasSize(32);
        assertThat(links.get(31)).isEqualTo("wiki-0");
    }

    @Test
    void stripsFragmentAndQuery() {
        List<String> links = LinkExtractor.extract("[a](a.md#section?id=1&x=2)");

        assertThat(links).containsExactly("a.md");
    }

    @Test
    void decodesUrlEncodedPath() {
        List<String> links = LinkExtractor.extract("[a](dir%20name/a%20file.md)");

        assertThat(links).containsExactly("dir name/a file.md");
    }

    @Test
    void extractsWikilinks() {
        List<String> links = LinkExtractor.extract("另见 [[笔记A]] 与 [[笔记B|alias]] 还有 [[notes/c.md#anchor]]");

        assertThat(links).containsExactly("笔记A", "笔记B", "notes/c.md");
    }

    @Test
    void ignoresNonMarkdownAndRemoteLinks() {
        List<String> links = LinkExtractor.extract(
                "[img](img.png) [url](https://example.com/x.md) [mail](mailto:a@b.md) [script](app.js)");

        assertThat(links).isEmpty();
    }

    @Test
    void stripsLeadingDotSlash() {
        List<String> links = LinkExtractor.extract("[a](./docs/a.md)");

        assertThat(links).containsExactly("docs/a.md");
    }

    @Test
    void dedupesPreservingOrder() {
        List<String> links = LinkExtractor.extract("[a](a.md) [b](b.md) [a](a.md)");

        assertThat(links).containsExactly("a.md", "b.md");
    }

    @Test
    void inlineLinkWithTitleIsParsed() {
        // title 由正则的可选分组排除在目标之外，目标本身正常提取
        List<String> links = LinkExtractor.extract("[a](a.md \"title\")");

        assertThat(links).containsExactly("a.md");
    }

    @Test
    void emptyOrNullTextReturnsEmpty() {
        assertThat(LinkExtractor.extract(null)).isEmpty();
        assertThat(LinkExtractor.extract("")).isEmpty();
        assertThat(LinkExtractor.extract("no links here")).isEmpty();
    }

    @Test
    void plusInFileNameIsNotDecodedToSpace() {
        List<String> links = LinkExtractor.extract("[a](a+b.md)");

        assertThat(links).containsExactly("a+b.md");
    }

    @Test
    void encodedFragmentCharInFileNameIsNotTruncated() {
        List<String> links = LinkExtractor.extract("[a](a%23b.md)");

        assertThat(links).containsExactly("a#b.md");
    }

    @Test
    void chunkerWikilinksMetadataComesFromSharedExtraction() {
        String markdown = """
                # 笔记

                参见 [[笔记A]]、[[笔记B|别名]] 与 [[notes/c.md#anchor]]，重复 [[笔记A]]。
                """;

        List<TextChunk> chunks = MarkdownChunker.chunk(markdown, 500, 0, " > ", Map.of());

        assertThat(chunks).hasSize(1);
        // 数组形态：与 links 一致，避免逗号拼接的歧义
        assertThat(chunks.get(0).metadata().get("wikilinks"))
                .isEqualTo(LinkExtractor.extractWikilinks(markdown))
                .isEqualTo(List.of("笔记A", "笔记B", "notes/c.md"));
    }

    @Test
    void extractWikilinksKeepsRawTargetsDeduped() {
        assertThat(LinkExtractor.extractWikilinks("[[a]] [[b|alias]] [[a]] [[c#x]]"))
                .containsExactly("a", "b", "c");
        // 目标字符类排除换行：[[a\nb]] 不是单个目标
        assertThat(LinkExtractor.extractWikilinks("[[a\nb]] [[ok]]")).containsExactly("ok");
        assertThat(LinkExtractor.extractWikilinks(null)).isEmpty();
        assertThat(LinkExtractor.extractWikilinks("no links")).isEmpty();
    }

    @Test
    void ignoresLinksInsideFencedCode() {
        String text = """
                ```markdown
                [a](a.md)
                [[代码内笔记]]
                ```

                [b](b.md)
                """;

        assertThat(LinkExtractor.extract(text)).containsExactly("b.md");
    }

    @Test
    void ignoresLinksInsideInlineCode() {
        assertThat(LinkExtractor.extract("`[a](a.md)` 与 ``[[代码内]]`` 以及 [b](b.md)"))
                .containsExactly("b.md");
    }

    @Test
    void extractWikilinksIgnoresCode() {
        assertThat(LinkExtractor.extractWikilinks("`[[a]]` 与 [[b]]")).containsExactly("b");
    }

    @Test
    void extractsAngleBracketTarget() {
        assertThat(LinkExtractor.extract("[a](<my doc.md>)")).containsExactly("my doc.md");
    }

    @Test
    void extractsTargetWithBalancedParentheses() {
        assertThat(LinkExtractor.extract("[a](foo(1).md)")).containsExactly("foo(1).md");
    }

    @Test
    void extractsOuterLinkWhoseTextContainsNestedImage() {
        assertThat(LinkExtractor.extract("[![img](x.png)](a.md)")).containsExactly("a.md");
    }

    @Test
    void inlineLinkAcceptsSingleQuotedAndParenthesizedTitles() {
        // CommonMark 允许三种 title 形式；旧正则只认双引号，整条链接被丢弃
        assertThat(LinkExtractor.extract("[a](a.md 'title')")).containsExactly("a.md");
        assertThat(LinkExtractor.extract("[b](b.md (title))")).containsExactly("b.md");
    }

    @Test
    void crlfFenceStillExcludesCodeLinks() {
        // F-7-7：CRLF 文本按 \n 切行后每行带 \r，围栏行 (.*)$ 不匹配 \r 会让剔除失效
        String text = "```markdown\r\n[a](a.md)\r\n[[代码内]]\r\n```\r\n\r\n[b](b.md)\r\n";

        assertThat(LinkExtractor.extract(text)).containsExactly("b.md");
        assertThat(LinkExtractor.extractWikilinks(text)).isEmpty();
    }

    @Test
    void wikilinkTargetIsLiteralNoteNameNotUrl() {
        // F-7-9：wikilink 目标是字面量笔记名——不做百分号解码、不剥离 ? 查询
        // （#anchor/|alias 已由正则截断，无需 URL 归一化）
        assertThat(LinkExtractor.extract("[[a%20b]] [[Q&A?]] [[./notes/c]]"))
                .containsExactly("a%20b", "Q&A?", "notes/c");
        // inline 链接仍走 URL 归一化：%20 解码、? 查询剥离不变
        assertThat(LinkExtractor.extract("[a](x%20y.md?plain=1)"))
                .containsExactly("x y.md");
    }

    @Test
    void schemeTargetsAndProtocolRelativeUrlsAreNotLocalLinks() {
        assertThat(LinkExtractor.extract(
                "[a](//example.com/x.md) [b](file:///x/y.md) [c](obsidian://open?vault=x) [d](d.md)"))
                .containsExactly("d.md");
    }
}
