package com.smallrag.ragmcp.mcp;

import tools.jackson.databind.ObjectMapper;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * MCP 工具类共享的异常收敛与文本截断助手。
 *
 * <p>三个工具类（{@code RagMcpTools}、{@code TagMcpTools}、{@code RetentionMcpTools}）
 * 都以 {@code {"error": "..."}} JSON 收敛运行期故障，此处的实现保持原有输出格式不变。
 *
 * @author zjk
 */
final class McpToolSupport {

    private McpToolSupport() {
    }

    /**
     * 把错误信息序列化为 {@code {"error": "..."}}。
     *
     * @param objectMapper JSON 序列化器
     * @param message      错误信息，null 时使用“未知错误”
     * @return 错误 JSON
     */
    static String error(ObjectMapper objectMapper, String message) {
        try {
            Map<String, Object> data = new LinkedHashMap<>();
            data.put("error", message == null ? "未知错误" : message);
            return objectMapper.writeValueAsString(data);
        } catch (Exception e) {
            return "{\"error\":\"未知错误\"}";
        }
    }

    /**
     * 取异常链最深层的原因信息。
     *
     * @param throwable 异常
     * @return 根因信息；为空时退回根因类型名
     */
    static String rootMessage(Throwable throwable) {
        Throwable cause = throwable;
        while (cause.getCause() != null && cause.getCause() != cause) {
            cause = cause.getCause();
        }
        String message = cause.getMessage();
        return (message == null || message.isBlank()) ? cause.getClass().getSimpleName() : message;
    }

    /**
     * 截取文本摘要：先截断再归一化空白，超长时追加省略号。
     *
     * @param text     原文，可为 null
     * @param maxChars 摘要最大长度
     * @return 摘要
     */
    static String snippet(String text, int maxChars) {
        if (text == null) {
            return "";
        }
        // 先截断再归一化，避免为长文本创建整段副本；同时修正 \s 被 Java 当作空格转义的问题
        String head = text.length() <= maxChars * 2 ? text : text.substring(0, maxChars * 2);
        String cleaned = head.replaceAll("\\s+", " ").strip();
        return cleaned.length() <= maxChars ? cleaned : cleaned.substring(0, maxChars) + "…";
    }
}
