package com.smallrag.ragmcp.mcp;

import com.smallrag.ragmcp.rag.Exceptions;
import com.smallrag.ragmcp.rag.RagService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import tools.jackson.databind.ObjectMapper;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.function.Supplier;

/**
 * MCP 工具类共享的异常收敛助手（文本截断直接调用 chunking 包的 TextTruncation，不在此转发）。
 *
 * <p>各工具类（{@code RagRetrievalTools}、{@code RagTaskTools}、{@code RagSourceTools}、
 * {@code RagGraphTools}、{@code TagMcpTools}、{@code RetentionMcpTools}、
 * {@code RagChatMcpTools}）都以 {@code {"error": "..."}} JSON 收敛运行期故障，
 * 此处的实现保持原有输出格式不变；{@link #call} 统一了各工具的日志与收敛策略。
 *
 * <p>例外：{@code rag_query} 保持纯文本契约（{@code 查询失败: ...}），不走 {@link #call}，
 * 因为该工具的既有客户端按纯文本解析。
 *
 * @author zjk
 */
final class McpToolSupport {

    private static final Logger log = LoggerFactory.getLogger(McpToolSupport.class);

    private McpToolSupport() {
    }

    /**
     * 脱敏错误文本中的密钥形态片段。模式与实现已下沉至共享的
     * {@link Exceptions#redactSecrets(String)}（服务层直接返回的失败字符串与状态字段
     * 写入点同样必须脱敏，单一来源避免口径漂移，I-1）；此处保留转发以维持既有调用面。
     *
     * @param text 原始错误文本，可为 null
     * @return 脱敏后的文本；null 输入返回 null；无命中时原样返回
     */
    static String redactSecrets(String text) {
        return Exceptions.redactSecrets(text);
    }

    /**
     * 执行工具主体并收敛异常。
     *
     * <p>参数/状态类异常（{@link IllegalArgumentException}、{@link IllegalStateException}）
     * 直接透出原始 message（用户可据此修正输入或稍后重试）；其余异常返回
     * {@code "<action>失败: <根因>"}，避免把无意义的包装信息丢给客户端。
     * 两条路径的消息都在 {@link #error} 出口经 {@link #redactSecrets} 脱敏（F-2-4）。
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
            return error(objectMapper, action + "失败: " + Exceptions.rootMessage(e));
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
            data.put("error", message == null ? "未知错误" : redactSecrets(message));
            return objectMapper.writeValueAsString(data);
        } catch (Exception e) {
            log.warn("错误 JSON 序列化失败: 原因={}", e.toString());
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
}
