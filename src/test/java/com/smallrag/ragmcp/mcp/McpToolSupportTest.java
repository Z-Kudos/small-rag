package com.smallrag.ragmcp.mcp;

import org.junit.jupiter.api.Test;
import tools.jackson.databind.ObjectMapper;

import java.time.Duration;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;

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
    void rootMessageTerminatesOnCyclicCauseChain() {
        RuntimeException first = new RuntimeException("first");
        RuntimeException second = new RuntimeException("second", first);
        first.initCause(second);

        String message = assertTimeoutPreemptively(Duration.ofSeconds(1),
                () -> McpToolSupport.rootMessage(first));

        assertThat(message).isEqualTo("second");
    }

    @Test
    void snippetNeverSplitsSurrogatePairAndRejectsNonPositiveLength() {
        // 5 个 emoji（10 个 char）截到 5：第 5 个 char 是高代理项，必须回退一位
        assertThat(McpToolSupport.snippet("😀".repeat(20), 5)).isEqualTo("😀😀…");
        // 混合文本：截断点恰好落在代理对之后，前缀仍是完整码点
        assertThat(McpToolSupport.snippet("😀".repeat(3) + "abcdef", 4)).isEqualTo("😀😀…");
        assertThat(McpToolSupport.snippet("a   b\n\tc", 10)).isEqualTo("a b c");
        assertThat(McpToolSupport.snippet("abc", 2)).isEqualTo("ab…");
        assertThat(McpToolSupport.snippet("abc", 3)).isEqualTo("abc");
        assertThat(McpToolSupport.snippet("😀".repeat(20), 0)).isEmpty();
        assertThat(McpToolSupport.snippet("😀".repeat(20), -1)).isEmpty();
        assertThat(McpToolSupport.snippet(null, 10)).isEmpty();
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
        assertThat(McpToolSupport.snippet(" ".repeat(100) + "hello", 10)).isEqualTo("hello");
        // 归一化后只剩 2 个 char（一个代理对），maxChars=3 不触发截断：
        // 此用例锁定“先归一化再去空白”不会把代理对切成孤立代理项
        assertThat(McpToolSupport.snippet("     😀", 3)).isEqualTo("😀");
    }
}
