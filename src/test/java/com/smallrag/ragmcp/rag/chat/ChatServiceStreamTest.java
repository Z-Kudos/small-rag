package com.smallrag.ragmcp.rag.chat;

import com.smallrag.ragmcp.config.RagProperties;
import com.smallrag.ragmcp.rag.RagService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.ai.document.Document;
import reactor.core.publisher.Flux;
import tools.jackson.databind.ObjectMapper;

import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.stream.Collectors;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/**
 * 流式对话：增量输出、无命中短路、失败不写历史。
 *
 * @author zjk
 */
class ChatServiceStreamTest {

    private final ChatModel chatModel = mock(ChatModel.class);
    private final RagService ragService = mock(RagService.class);
    private final RagProperties properties = new RagProperties();
    private ChatService service;

    @BeforeEach
    void setUp() {
        properties.setArchiveDir("");
        service = new ChatService(chatModel, ragService, properties, new ObjectMapper());
    }

    private static Document document(String docId) {
        return Document.builder()
                .id(UUID.randomUUID().toString())
                .text("片段")
                .metadata(Map.of("doc_id", docId))
                .score(0.9)
                .build();
    }

    private static ChatResponse response(String text) {
        return new ChatResponse(List.of(new Generation(new AssistantMessage(text))));
    }

    private static String promptText(Prompt prompt) {
        return prompt.getInstructions().stream()
                .map(Message::getText)
                .collect(Collectors.joining("\n"));
    }

    private void stubSearch(Document... documents) {
        when(ragService.search(anyString(), any(), anyBoolean(), any(), any()))
                .thenReturn(List.of(documents));
        when(ragService.buildContext(any())).thenReturn("CTX");
    }

    @Test
    void streamsDeltasAndRecordsHistoryOnCompletion() {
        stubSearch(document("doc-1"));
        when(chatModel.stream(any(Prompt.class)))
                .thenReturn(Flux.just(response("回答"), response("续写")));
        when(chatModel.call(any(Prompt.class))).thenReturn(response("下一轮"));

        ChatService.ChatStream stream = service.stream("session-1", "问题A", 3, null, null);
        List<String> deltas = stream.deltas().collectList().block();

        assertThat(deltas).containsExactly("回答", "续写");
        assertThat(stream.sources()).containsExactly("doc-1");
        assertThat(stream.sessionId()).isEqualTo("session-1");

        // 流完成后整轮问答进入历史：下一次调用的 prompt 能看到它
        service.chat("session-1", "问题B", 3, null, null);
        ArgumentCaptor<Prompt> captor = ArgumentCaptor.forClass(Prompt.class);
        verify(chatModel).call(captor.capture());
        assertThat(promptText(captor.getValue()))
                .contains("问题A")
                .contains("回答续写")
                .contains("问题B");
    }

    @Test
    void emptyHitsShortCircuitWithoutCallingModel() {
        when(ragService.search(anyString(), any(), anyBoolean(), any(), any())).thenReturn(List.of());

        ChatService.ChatStream stream = service.stream(null, "问题A", 3, null, null);
        List<String> deltas = stream.deltas().collectList().block();

        assertThat(deltas).containsExactly(properties.getEmptyContextAnswer());
        assertThat(stream.sources()).isEmpty();
        verifyNoInteractions(chatModel);
    }

    @Test
    void failedStreamDoesNotRecordHistory() {
        stubSearch(document("doc-1"));
        when(chatModel.stream(any(Prompt.class)))
                .thenReturn(Flux.error(new IllegalStateException("boom")))
                .thenReturn(Flux.just(response("ok")));
        when(chatModel.call(any(Prompt.class))).thenReturn(response("下一轮"));

        ChatService.ChatStream failed = service.stream("session-1", "失败的问题", 3, null, null);
        assertThatThrownBy(() -> failed.deltas().collectList().block())
                .isInstanceOf(IllegalStateException.class);

        service.chat("session-1", "问题B", 3, null, null);
        ArgumentCaptor<Prompt> captor = ArgumentCaptor.forClass(Prompt.class);
        verify(chatModel, times(1)).call(captor.capture());
        assertThat(promptText(captor.getValue()))
                .doesNotContain("失败的问题")
                .contains("问题B");
    }
}
