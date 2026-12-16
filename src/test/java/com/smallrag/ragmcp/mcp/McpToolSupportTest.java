package com.smallrag.ragmcp.mcp;

import com.smallrag.ragmcp.rag.chunking.TextTruncation;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.ObjectMapper;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * @author zjk
 */
class McpToolSupportTest {

    private final ObjectMapper objectMapper = new ObjectMapper();

    @Test
    void callReturnsRawMessageForIllegalArgument() {
        String json = McpToolSupport.call(objectMapper, "入库", () -> {
            throw new IllegalArgumentException("text 不能为空");
        });

        assertThat(json).isEqualTo("{\"error\":\"text 不能为空\"}");
    }

    @Test
    void callReturnsRawMessageForIllegalState() {
        String json = McpToolSupport.call(objectMapper, "入库", () -> {
            throw new IllegalStateException("索引活动进行中（reindex:task-9），请稍后重试");
        });

        assertThat(json)
                .contains("索引活动进行中")
                .doesNotContain("入库失败");
    }

    @Test
    void callPrefixesActionAndUsesRootCauseForOtherFailures() {
        String json = McpToolSupport.call(objectMapper, "入库", () -> {
            throw new RuntimeException("外层失败", new IllegalStateException("连接超时"));
        });

        assertThat(json).isEqualTo("{\"error\":\"入库失败: 连接超时\"}");
    }

    @Test
    void snippetNeverSplitsSurrogatePairAndRejectsNonPositiveLength() {
        // 20 个 emoji（40 个 char）截到 5：第 5 个 char 是高代理项，必须回退一位
        assertThat(TextTruncation.snippet("😀".repeat(20), 5)).isEqualTo("😀😀…");
        // 混合文本：截断点恰好落在代理对之后，前缀仍是完整码点
        assertThat(TextTruncation.snippet("😀".repeat(3) + "abcdef", 4)).isEqualTo("😀😀…");
        assertThat(TextTruncation.snippet("a   b\n\tc", 10)).isEqualTo("a b c");
        assertThat(TextTruncation.snippet("abc", 2)).isEqualTo("ab…");
        assertThat(TextTruncation.snippet("abc", 3)).isEqualTo("abc");
        assertThat(TextTruncation.snippet("😀".repeat(20), 0)).isEmpty();
        assertThat(TextTruncation.snippet("😀".repeat(20), -1)).isEmpty();
        assertThat(TextTruncation.snippet(null, 10)).isEmpty();
    }

    @Test
    void errorUsesUnknownMessageForNull() {
        assertThat(McpToolSupport.error(objectMapper, null)).isEqualTo("{\"error\":\"未知错误\"}");
    }

    @Test
    void requireNonBlankReturnsNullForValidValueAndErrorJsonOtherwise() {
        assertThat(McpToolSupport.requireNonBlank(objectMapper, "documentId", "doc-1")).isNull();
        assertThat(McpToolSupport.requireNonBlank(objectMapper, "documentId", "  "))
                .isEqualTo("{\"error\":\"documentId 不能为空\"}");
    }

    @Test
    void snippetNormalizesBeforeTruncating() {
        // 前段大量空白：先按 maxChars*2 截断会得到空串并静默丢掉 hello
        assertThat(TextTruncation.snippet(" ".repeat(100) + "hello", 10)).isEqualTo("hello");
        // 归一化后只剩 2 个 char（一个代理对），maxChars=3 不触发截断：
        // 此用例锁定“先归一化再去空白”不会把代理对切成孤立代理项
        assertThat(TextTruncation.snippet("     😀", 3)).isEqualTo("😀");
    }
}
