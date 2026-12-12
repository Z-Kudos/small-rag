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
        String text = "😀".repeat(20);
        String snippet = McpToolSupport.snippet(text, 5);

        assertThat(snippet).endsWith("…");
        assertThat(snippet.codePoints().noneMatch(cp -> Character.isSurrogate((char) cp))).isTrue();
        assertThat(McpToolSupport.snippet(text, 0)).isEmpty();
        assertThat(McpToolSupport.snippet(text, -1)).isEmpty();
        assertThat(McpToolSupport.snippet(null, 10)).isEmpty();
    }
}
