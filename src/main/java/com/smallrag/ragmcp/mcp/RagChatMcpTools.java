package com.smallrag.ragmcp.mcp;

import com.smallrag.ragmcp.rag.QueryUnavailableException;
import com.smallrag.ragmcp.rag.chat.ChatService;
import com.smallrag.ragmcp.rag.chat.ChatUnavailableException;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.ai.mcp.annotation.McpTool;
import org.springframework.ai.mcp.annotation.McpToolParam;
import tools.jackson.databind.ObjectMapper;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 可选的多轮对话 MCP 工具（仅在 {@code rag.chat.enabled=true} 时注册）。
 *
 * <p>回答由独立的 Chat 模型基于知识库检索结果生成；异常一律收敛为
 * {@code {"error": "..."}}，且不包含密钥。熔断打开时保留
 * {@link ChatUnavailableException}（对话熔断）或 {@link QueryUnavailableException}
 * （检索熔断）的中文提示，不透出底层熔断器的英文根因。
 *
 * @author zjk
 */
@RequiredArgsConstructor
@Slf4j
public class RagChatMcpTools {

    private final ChatService chatService;
    private final ObjectMapper objectMapper;

    /**
     * 基于知识库的多轮对话：先检索相关资料，再由 Chat 模型生成回答。
     *
     * @param sessionId 会话 id，用于延续多轮对话；缺省时服务端生成并在结果中返回
     * @param question  用户问题（必填，不能为空白）
     * @param topK      检索片段数量，缺省使用服务端默认值
     * @param tags      标签过滤（命中任一）；可用 rag_list_tags 查看可用标签
     * @param category  分类过滤（单值）；可用 rag_list_tags 查看
     * @return 包含 answer、sessionId 与 sources 的 JSON
     */
    @McpTool(name = "rag_chat", description = "基于知识库的多轮对话：先检索相关资料再生成回答，返回 answer/sessionId/sources；复用 sessionId 延续会话（每会话保留最近 10 轮；归档目录可用时持久化，否则仅内存、重启即失）")
    public String ragChat(
            @McpToolParam(description = "会话 id，用于延续多轮对话；缺省时服务端生成并在结果中返回", required = false) String sessionId,
            @McpToolParam(description = "用户问题", required = true) String question,
            @McpToolParam(description = "检索片段数量，缺省使用服务端配置（默认 4，非正数按默认值）", required = false) Integer topK,
            @McpToolParam(description = "标签列表，命中任一即保留；可用 rag_list_tags 查看", required = false) List<String> tags,
            @McpToolParam(description = "分类过滤（单值），可用 rag_list_tags 查看", required = false) String category) {
        log.debug("MCP rag_chat 调用，sessionId={}, questionLength={}, topK={}, tags={}, category={}",
                sessionId, question == null ? 0 : question.length(), topK, tags, category);
        String invalidQuestion = McpToolSupport.requireNonBlank(objectMapper, "question", question);
        if (invalidQuestion != null) {
            // 空白问题不能被当成正常对话：否则会返回空库提示答案并占用一个会话 id
            return invalidQuestion;
        }
        return McpToolSupport.call(objectMapper, "对话", () -> {
            try {
                ChatService.ChatResult result = chatService.chat(sessionId, question, topK, tags, category);
                Map<String, Object> data = new LinkedHashMap<>();
                data.put("answer", result.answer());
                data.put("sessionId", result.sessionId());
                data.put("sources", result.sources());
                return objectMapper.writeValueAsString(data);
            } catch (ChatUnavailableException | QueryUnavailableException e) {
                // 对话或检索熔断打开：保留中文友好提示，不下钻到 Resilience4j 的英文根因
                log.warn("MCP rag_chat 不可用: 原因={}", e.getMessage());
                return McpToolSupport.error(objectMapper, e.getMessage());
            }
        });
    }
}
