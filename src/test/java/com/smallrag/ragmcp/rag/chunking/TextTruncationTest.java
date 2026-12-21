package com.smallrag.ragmcp.rag.chunking;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * {@link TextTruncation}：码点边界与“先归一化后截断”的统一摘要语义。
 *
 * @author zjk
 */
class TextTruncationTest {

    @Test
    void atCodePointNeverSplitsSurrogatePair() {
        assertThat(TextTruncation.atCodePoint("😀😀", 3)).isEqualTo("😀");
        assertThat(TextTruncation.atCodePoint("😀😀", 4)).isEqualTo("😀😀");
        assertThat(TextTruncation.atCodePoint("abc", 2)).isEqualTo("ab");
        assertThat(TextTruncation.atCodePoint("abc", 3)).isEqualTo("abc");
        assertThat(TextTruncation.atCodePoint(null, 3)).isNull();
    }

    @Test
    void atCodePointRejectsNonPositiveLength() {
        assertThat(TextTruncation.atCodePoint("abc", 0)).isEmpty();
        assertThat(TextTruncation.atCodePoint("abc", -1)).isEmpty();
    }

    @Test
    void snippetNormalizesBeforeTruncating() {
        assertThat(TextTruncation.snippet("a   b\n\tc", 10)).isEqualTo("a b c");
        // 前段大量空白：先截断再归一化会得到空串并静默丢掉 hello
        assertThat(TextTruncation.snippet(" ".repeat(100) + "hello", 10)).isEqualTo("hello");
        assertThat(TextTruncation.snippet("abc", 2)).isEqualTo("ab…");
        assertThat(TextTruncation.snippet("abc", 3)).isEqualTo("abc");
    }

    @Test
    void snippetCollapsesUnicodeWhitespaceIncludingFullwidthSpace() {
        // F-6-2：预编译 Pattern 须覆盖全角空白（U+3000）、不换行空格（U+00A0）与行分隔符，
        // 与 Javadoc“连续空白折叠”的承诺一致（旧 \s+ 只匹配 ASCII 空白）
        assertThat(TextTruncation.snippet("甲\u3000\u3000乙\u00A0丙\u2028丁", 100))
                .isEqualTo("甲 乙 丙 丁");
        assertThat(TextTruncation.snippet("\u3000首尾折叠\u3000", 100)).isEqualTo("首尾折叠");
    }

    @Test
    void snippetKeepsWholeCodePointAtBoundary() {
        // 第 5 个 UTF-16 单元是 emoji 的低代理：必须回退到完整码点
        assertThat(TextTruncation.snippet("😀".repeat(20), 5)).isEqualTo("😀😀…");
    }

    @Test
    void snippetRejectsNullAndNonPositiveLength() {
        assertThat(TextTruncation.snippet(null, 5)).isEmpty();
        assertThat(TextTruncation.snippet("abc", 0)).isEmpty();
        assertThat(TextTruncation.snippet("abc", -1)).isEmpty();
    }
}
