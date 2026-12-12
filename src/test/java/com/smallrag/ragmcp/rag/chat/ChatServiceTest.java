package com.smallrag.ragmcp.rag.chat;

import com.smallrag.ragmcp.config.RagProperties;
import com.smallrag.ragmcp.rag.RagService;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.ai.document.Document;

import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.stream.Collectors;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/**
 * @author zjk
 */
class ChatServiceTest {

    private final ChatModel chatModel = mock(ChatModel.class);
    private final RagService ragService = mock(RagService.class);
    private final RagProperties properties = new RagProperties();
    private final ChatService service = new ChatService(chatModel, ragService, properties);

    private static Document document(String docId, String text) {
        return Document.builder()
                .id(UUID.randomUUID().toString())
                .text(text)
                .metadata(Map.of("doc_id", docId, "source", "test"))
                .score(0.9)
                .build();
    }

    private static ChatResponse response(String answer) {
        return new ChatResponse(List.of(new Generation(new AssistantMessage(answer))));
    }

    private static String promptText(Prompt prompt) {
        return prompt.getInstructions().stream()
                .map(Message::getText)
                .collect(Collectors.joining("\n"));
    }

    private void stubSearch(Document... documents) {
        when(ragService.search(anyString(), any(), anyBoolean(), any(), any()))
                .thenReturn(List.of(documents));
    }

    private void stubChat(String first, String... rest) {
        when(chatModel.call(any(Prompt.class))).thenReturn(response(first),
                Arrays.stream(rest).map(ChatServiceTest::response).toArray(ChatResponse[]::new));
    }

    private List<Prompt> capturedPrompts(int expectedCalls) {
        ArgumentCaptor<Prompt> captor = ArgumentCaptor.forClass(Prompt.class);
        verify(chatModel, times(expectedCalls)).call(captor.capture());
        return captor.getAllValues();
    }

    @Test
    void groundedAnswerIncludesContextAndSources() {
        stubSearch(document("doc-1", "片段A"), document("doc-1", "片段B"));
        when(ragService.buildContext(any())).thenReturn("[1] source=a 片段A\n[2] source=b 片段B\n");
        stubChat("回答A");

        ChatService.ChatResult result = service.chat(null, "问题A", 3, null, null);

        String prompt = promptText(capturedPrompts(1).getFirst());
        assertThat(prompt).contains("片段A").contains("片段B").contains("问题A");
        assertThat(result.answer()).isEqualTo("回答A");
        assertThat(result.sources()).containsExactly("doc-1");
        assertThat(result.sessionId()).isNotBlank();
    }

    @Test
    void emptyHitsShortCircuitsWithoutCallingChat() {
        stubSearch();

        ChatService.ChatResult result = service.chat(null, "问题A", 3, null, null);

        assertThat(result.answer()).isEqualTo(properties.getEmptyContextAnswer());
        assertThat(result.sources()).isEmpty();
        verifyNoInteractions(chatModel);
    }

    @Test
    void generatesSessionIdWhenOmitted() {
        stubSearch(document("doc-1", "片段"));
        when(ragService.buildContext(any())).thenReturn("CONTEXT-ONE", "CONTEXT-TWO");
        stubChat("ANSWER-ONE", "ANSWER-TWO");

        ChatService.ChatResult first = service.chat(null, "QUESTION-ONE", 3, null, null);
        assertThat(first.sessionId()).isNotBlank();

        service.chat(first.sessionId(), "QUESTION-TWO", 3, null, null);

        String secondPrompt = promptText(capturedPrompts(2).get(1));
        assertThat(secondPrompt)
                .contains("QUESTION-ONE")
                .contains("ANSWER-ONE")
                .contains("QUESTION-TWO")
                .contains("CONTEXT-TWO")
                .doesNotContain("CONTEXT-ONE");
    }

    @Test
    void historyIsBounded() {
        stubSearch(document("doc-1", "片段"));
        when(ragService.buildContext(any())).thenReturn("CTX");
        String[] answers = new String[12];
        for (int i = 0; i < answers.length; i++) {
            answers[i] = "ANSWER-" + i;
        }
        stubChat(answers[0], Arrays.copyOfRange(answers, 1, answers.length));

        for (int i = 0; i < 12; i++) {
            service.chat("session-1", "QUESTION-" + i, 3, null, null);
        }

        List<Prompt> prompts = capturedPrompts(12);
        // 第 11 轮（10 条历史消息）仍能看到最早一问；第 12 轮已被裁剪到最近 10 轮
        assertThat(promptText(prompts.get(10))).contains("QUESTION-0");
        assertThat(promptText(prompts.get(11))).doesNotContain("QUESTION-0");
    }

    @Test
    void leastRecentlyUsedSessionIsEvictedBeyondLimit() {
        stubSearch(document("doc-1", "片段"));
        when(ragService.buildContext(any())).thenReturn("CTX");
        when(chatModel.call(any(Prompt.class))).thenReturn(response("ANSWER"));

        service.chat("s-0", "FIRST-QUESTION", 3, null, null);
        for (int i = 1; i <= 100; i++) {
            service.chat("s-" + i, "QUESTION-" + i, 3, null, null);
        }
        // s-0 已被 100 个更新的会话挤出，历史从头开始
        service.chat("s-0", "AFTER-EVICTION", 3, null, null);

        String lastPrompt = promptText(capturedPrompts(102).getLast());
        assertThat(lastPrompt).doesNotContain("FIRST-QUESTION").contains("AFTER-EVICTION");
    }
}
