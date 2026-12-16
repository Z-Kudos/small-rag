package com.smallrag.ragmcp.mcp;

import com.smallrag.ragmcp.rag.QueryUnavailableException;
import com.smallrag.ragmcp.rag.chat.ChatService;
import com.smallrag.ragmcp.rag.chat.ChatUnavailableException;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.ObjectMapper;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/**
 * @author zjk
 */
class RagChatMcpToolsTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    @Test
    void delegatesAndSerializesAnswerSessionAndSources() {
        ChatService chatService = mock(ChatService.class);
        when(chatService.chat("s-1", "问题", 3, List.of("架构"), "运维"))
                .thenReturn(new ChatService.ChatResult("回答", "s-1", List.of("doc-1")));
        RagChatMcpTools tools = new RagChatMcpTools(chatService, MAPPER);

        String json = tools.ragChat("s-1", "问题", 3, List.of("架构"), "运维");

        assertThat(json)
                .contains("\"answer\":\"回答\"")
                .contains("\"sessionId\":\"s-1\"")
                .contains("\"sources\":[\"doc-1\"]");
    }

    @Test
    void chatFailureConvergesToRootCauseWithoutLeakingOuterSecret() {
        ChatService chatService = mock(ChatService.class);
        when(chatService.chat(isNull(), eq("问题"), isNull(), isNull(), isNull())).thenThrow(
                new RuntimeException("auth failed: sk-fake-secret", new IllegalStateException("模型调用超时")));
        RagChatMcpTools tools = new RagChatMcpTools(chatService, MAPPER);

        String json = tools.ragChat(null, "问题", null, null, null);

        // 收敛到根因文案，而不是只证明“有 error 且没泄漏密钥”；
        // 注意本断言只证明外层消息不透出（根因层见下邻用例），不主张根因文本被脱敏
        assertThat(json).contains("\"error\"").contains("模型调用超时")
                .doesNotContain("sk-fake-secret");
    }

    @Test
    void chatFailureSurfacesOnlyInnermostCauseMessage() {
        ChatService chatService = mock(ChatService.class);
        // 密钥分布在外层与中间层、根因干净：收敛必须只透出最内层 cause（F-2-4 根因消息层）
        when(chatService.chat(isNull(), eq("问题"), isNull(), isNull(), isNull())).thenThrow(
                new RuntimeException("auth failed: sk-outer-secret",
                        new IllegalStateException("调用失败: sk-middle-secret",
                                new IllegalArgumentException("模型调用超时"))));
        RagChatMcpTools tools = new RagChatMcpTools(chatService, MAPPER);

        String json = tools.ragChat(null, "问题", null, null, null);

        assertThat(json).contains("\"error\"").contains("模型调用超时")
                .doesNotContain("sk-outer-secret")
                .doesNotContain("sk-middle-secret");
    }

    @Test
    void blankQuestionIsRejectedBeforeCallingChat() {
        ChatService chatService = mock(ChatService.class);
        RagChatMcpTools tools = new RagChatMcpTools(chatService, MAPPER);

        // 空白问题不能返回空库提示答案并占用 sessionId，必须在边界报参数错误
        for (String question : new String[] {"", "   ", null}) {
            assertThat(tools.ragChat("s-1", question, null, null, null))
                    .contains("\"error\"")
                    .contains("question 不能为空");
        }
        verifyNoInteractions(chatService);
    }

    @Test
    void chatBreakerOpenKeepsFriendlyMessageAndHidesRootCause() {
        ChatService chatService = mock(ChatService.class);
        when(chatService.chat(isNull(), eq("问题"), isNull(), isNull(), isNull())).thenThrow(
                new ChatUnavailableException("对话模型暂时不可用（熔断已打开，请稍后重试）",
                        new RuntimeException("CircuitBreaker 'ragChat' is OPEN and does not permit further calls")));
        RagChatMcpTools tools = new RagChatMcpTools(chatService, MAPPER);

        String json = tools.ragChat(null, "问题", null, null, null);

        // 熔断打开是 rag_chat 最典型的失败路径：必须保留中文友好提示，而不是下钻到英文根因
        assertThat(json).contains("\"error\"")
                .contains("对话模型暂时不可用（熔断已打开，请稍后重试）")
                .doesNotContain("CircuitBreaker")
                .doesNotContain("OPEN");
    }

    @Test
    void retrievalBreakerOpenKeepsFriendlyMessageAndHidesRootCause() {
        ChatService chatService = mock(ChatService.class);
        // rag_chat 先走检索：检索熔断打开时抛出的也是“中文外层 + 英文根因”的领域异常
        when(chatService.chat(isNull(), eq("问题"), isNull(), isNull(), isNull())).thenThrow(
                new QueryUnavailableException("知识库检索暂时不可用（熔断已打开，请稍后重试）",
                        new RuntimeException("CircuitBreaker 'ragQuery' is OPEN and does not permit further calls")));
        RagChatMcpTools tools = new RagChatMcpTools(chatService, MAPPER);

        String json = tools.ragChat(null, "问题", null, null, null);

        assertThat(json).contains("\"error\"")
                .contains("知识库检索暂时不可用（熔断已打开，请稍后重试）")
                .doesNotContain("CircuitBreaker")
                .doesNotContain("OPEN");
    }
}
