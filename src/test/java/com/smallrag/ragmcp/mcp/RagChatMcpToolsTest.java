package com.smallrag.ragmcp.mcp;

import com.smallrag.ragmcp.config.RagProperties;
import com.smallrag.ragmcp.rag.RagService;
import com.smallrag.ragmcp.rag.chat.ChatService;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.ai.document.Document;
import tools.jackson.databind.ObjectMapper;

import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * @author zjk
 */
class RagChatMcpToolsTest {

    private final ObjectMapper objectMapper = new ObjectMapper();

    @Test
    void delegatesAndSerializesAnswerSessionAndSources() {
        ChatService chatService = mock(ChatService.class);
        when(chatService.chat("s-1", "问题", 3, List.of("架构"), "运维"))
                .thenReturn(new ChatService.ChatResult("回答", "s-1", List.of("doc-1")));
        RagChatMcpTools tools = new RagChatMcpTools(chatService, objectMapper);

        String json = tools.ragChat("s-1", "问题", 3, List.of("架构"), "运维");

        assertThat(json)
                .contains("\"answer\":\"回答\"")
                .contains("\"sessionId\":\"s-1\"")
                .contains("\"sources\":[\"doc-1\"]");
    }

    @Test
    void chatFailureIsConvergedWithoutLeakingSecret() {
        ChatModel chatModel = mock(ChatModel.class);
        RagService ragService = mock(RagService.class);
        Document document = Document.builder()
                .id(UUID.randomUUID().toString())
                .text("片段")
                .metadata(Map.of("doc_id", "doc-1"))
                .score(0.9)
                .build();
        when(ragService.search(anyString(), any(), anyBoolean(), any(), any())).thenReturn(List.of(document));
        when(ragService.buildContext(any())).thenReturn("[1] 片段");
        when(chatModel.call(any(Prompt.class))).thenThrow(
                new RuntimeException("auth failed: sk-fake-secret", new IllegalStateException("模型调用超时")));
        RagChatMcpTools tools = new RagChatMcpTools(
                new ChatService(chatModel, ragService, new RagProperties()), objectMapper);

        String json = tools.ragChat(null, "问题", null, null, null);

        assertThat(json).contains("\"error\"").doesNotContain("sk-fake-secret");
    }
}
