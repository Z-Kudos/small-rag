package com.smallrag.ragmcp.mcp;

import com.smallrag.ragmcp.rag.chunking.TextTruncation;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.ObjectMapper;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * @author zjk
 */
class McpToolSupportTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    @Test
    void callReturnsRawMessageForIllegalArgument() {
        String json = McpToolSupport.call(MAPPER, "入库", () -> {
            throw new IllegalArgumentException("text 不能为空");
        });

        assertThat(json).isEqualTo("{\"error\":\"text 不能为空\"}");
    }

    @Test
    void callReturnsRawMessageForIllegalState() {
        String json = McpToolSupport.call(MAPPER, "入库", () -> {
            throw new IllegalStateException("索引活动进行中（reindex:task-9），请稍后重试");
        });

        assertThat(json)
                .contains("索引活动进行中")
                .doesNotContain("入库失败");
    }

    @Test
    void callPrefixesActionAndUsesRootCauseForOtherFailures() {
        String json = McpToolSupport.call(MAPPER, "入库", () -> {
            throw new RuntimeException("外层失败", new IllegalStateException("连接超时"));
        });

        assertThat(json).isEqualTo("{\"error\":\"入库失败: 连接超时\"}");
    }

    @Test
    void callRedactsSecretsInParameterExceptionMessage() {
        // F-2-4：参数/状态异常路径同样透出经出口脱敏的消息（userinfo URL + sk- 形态）
        String json = McpToolSupport.call(MAPPER, "对话", () -> {
            throw new IllegalArgumentException(
                    "调用失败 http://user:s3cr3t@host:11434/v1/embeddings auth=sk-fake-secret");
        });

        assertThat(json)
                .doesNotContain("s3cr3t")
                .doesNotContain("sk-fake-secret")
                .contains("***@host:11434");
    }

    @Test
    void callRedactsSecretsInRootCauseMessage() {
        // F-2-4：根因消息携带 userinfo URL、secret 赋值与长 token 时，回执不得原样透出
        String longToken = "abcdefghijklmnopqrstuvwxyz0123456789ABCD";
        String json = McpToolSupport.call(MAPPER, "对话", () -> {
            throw new RuntimeException("outer", new IllegalStateException(
                    "请求 http://user:s3cr3t@host/v1 失败 token=" + longToken
                            + " docId=123e4567-e89b-12d3-a456-426614174000"));
        });

        assertThat(json)
                .contains("对话失败")
                .doesNotContain("s3cr3t")
                .doesNotContain(longToken)
                .contains("token=***")
                .contains("***@host")
                // UUID 形态的 id 是正常诊断信息（36 字符），不得被长 token 策略误伤
                .contains("123e4567-e89b-12d3-a456-426614174000");
    }

    @Test
    void callRedactsBearerAndJwtShapedTokensInRootCause() {
        String jwt = "eyJhbGciOiJIUzI1NiJ9.eyJzdWIiOiIxIn0.signaturepart";
        String json = McpToolSupport.call(MAPPER, "检索", () -> {
            throw new RuntimeException("outer", new IllegalStateException(
                    "Authorization: Bearer abcdefghijklmnopqrst body=" + jwt));
        });

        assertThat(json)
                .doesNotContain("abcdefghijklmnopqrst")
                .doesNotContain(jwt)
                .doesNotContain("signaturepart");
    }

    /**
     * 以 DEBUG 级别捕获指定 logger 的日志文本（捕获后恢复原级别）；供 F-2-3 日志脱敏用例共用。
     */
    static String captureDebugLog(Class<?> loggerClass, Runnable action) {
        ch.qos.logback.classic.Logger logger =
                (ch.qos.logback.classic.Logger) org.slf4j.LoggerFactory.getLogger(loggerClass);
        ch.qos.logback.core.read.ListAppender<ch.qos.logback.classic.spi.ILoggingEvent> appender =
                new ch.qos.logback.core.read.ListAppender<>();
        appender.start();
        ch.qos.logback.classic.Level previous = logger.getLevel();
        logger.setLevel(ch.qos.logback.classic.Level.DEBUG);
        logger.addAppender(appender);
        try {
            action.run();
        } finally {
            logger.detachAppender(appender);
            logger.setLevel(previous);
            appender.stop();
        }
        return appender.list.stream()
                .map(ch.qos.logback.classic.spi.ILoggingEvent::getFormattedMessage)
                .collect(java.util.stream.Collectors.joining("\n"));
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
        assertThat(McpToolSupport.error(MAPPER, null)).isEqualTo("{\"error\":\"未知错误\"}");
    }

    @Test
    void requireNonBlankReturnsNullForValidValueAndErrorJsonOtherwise() {
        assertThat(McpToolSupport.requireNonBlank(MAPPER, "documentId", "doc-1")).isNull();
        assertThat(McpToolSupport.requireNonBlank(MAPPER, "documentId", "  "))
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
