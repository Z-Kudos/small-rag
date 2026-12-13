package com.smallrag.ragmcp.mcp;

import com.smallrag.ragmcp.rag.RagService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import tools.jackson.databind.ObjectMapper;

import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import java.util.function.Supplier;

/**
 * MCP 工具类共享的异常收敛与文本截断助手。
 *
 * <p>各工具类（{@code RagRetrievalTools}、{@code RagTaskTools}、{@code RagSourceTools}、
 * {@code RagGraphTools}、{@code TagMcpTools}、{@code RetentionMcpTools}、
 * {@code RagChatMcpTools}）都以 {@code {"error": "..."}} JSON 收敛运行期故障，
 * 此处的实现保持原有输出格式不变；{@link #call} 统一了各工具的日志与收敛策略。
 *
 * @author zjk
 */
final class McpToolSupport {

    private static final Logger log = LoggerFactory.getLogger(McpToolSupport.class);

    private McpToolSupport() {
    }

    /**
     * 执行工具主体并收敛异常。
     *
     * <p>参数/状态类异常（{@link IllegalArgumentException}、{@link IllegalStateException}）
     * 直接透出原始 message（用户可据此修正输入或稍后重试）；其余异常返回
     * {@code "<action>失败: <根因>"}，避免把无意义的包装信息丢给客户端。
     *
     * @param objectMapper JSON 序列化器
     * @param action       动作名，用于错误前缀与日志（如“入库”“检索”）
     * @param body         工具主体
     * @return 工具主体的返回值，或收敛后的错误 JSON
     */
    static String call(ObjectMapper objectMapper, String action, Supplier<String> body) {
        try {
            return body.get();
        } catch (IllegalArgumentException | IllegalStateException e) {
            log.debug("MCP {} 参数/状态错误: {}", action, e.toString());
            return error(objectMapper, e.getMessage());
        } catch (Exception e) {
            log.warn("MCP {} 失败: 原因={}", action, e.toString());
            return error(objectMapper, action + "失败: " + rootMessage(e));
        }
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
     * 校验必填字符串参数：null / 空白时返回统一的错误 JSON。
     *
     * @param objectMapper JSON 序列化器
     * @param name         参数名（写入错误文案）
     * @param value        参数值
     * @return 参数缺失时的错误 JSON；参数有效时返回 null
     */
    static String requireNonBlank(ObjectMapper objectMapper, String name, String value) {
        return value == null || value.isBlank() ? error(objectMapper, name + " 不能为空") : null;
    }

    /**
     * 把入库/更新/单篇重建的结果序列化为统一的 JSON 回执。
     *
     * @param objectMapper JSON 序列化器
     * @param result       服务层返回的文档与片段统计
     * @return 包含 documentId、chunkCount、parentCount 的 JSON
     */
    static String ingestResult(ObjectMapper objectMapper, RagService.IngestResult result) {
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("documentId", result.documentId());
        data.put("chunkCount", result.chunkCount());
        data.put("parentCount", result.parentCount());
        return objectMapper.writeValueAsString(data);
    }

    /**
     * 取异常链最深层的原因信息。
     *
     * <p>按对象身份去重，成环的 cause 链（A→B→A）也能终止。
     *
     * @param throwable 异常
     * @return 根因信息；为空时退回根因类型名
     */
    static String rootMessage(Throwable throwable) {
        Throwable cause = throwable;
        Set<Throwable> seen = Collections.newSetFromMap(new IdentityHashMap<>());
        seen.add(cause);
        while (cause.getCause() != null && seen.add(cause.getCause())) {
            cause = cause.getCause();
        }
        String message = cause.getMessage();
        return (message == null || message.isBlank()) ? cause.getClass().getSimpleName() : message;
    }

    /**
     * 截取文本摘要：先归一化空白再截断，超长时追加省略号。
     *
     * <p>不能先截断再归一化：前段大量空白会在归一化后变得很短，导致后文被静默丢弃
     * 且没有省略号；先截断还可能切断代理对。截断点回退到 code point 边界；
     * {@code maxChars <= 0} 返回空串。
     *
     * @param text     原文，可为 null
     * @param maxChars 摘要最大长度
     * @return 摘要
     */
    static String snippet(String text, int maxChars) {
        if (text == null || maxChars <= 0) {
            return "";
        }
        // 修正 \s 被 Java 当作空格转义的问题；chunk 正文通常只有几 KB，整段归一化可接受
        String cleaned = text.replaceAll("\\s+", " ").strip();
        if (cleaned.length() <= maxChars) {
            return cleaned;
        }
        int cut = maxChars;
        if (Character.isHighSurrogate(cleaned.charAt(cut - 1))) {
            cut--;
        }
        return cleaned.substring(0, cut) + "…";
    }
}
