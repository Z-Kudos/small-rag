package com.smallrag.ragmcp.rag.chat;

import com.smallrag.ragmcp.config.RagProperties;
import com.smallrag.ragmcp.rag.RagService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.ArgumentCaptor;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.ai.document.Document;
import tools.jackson.databind.ObjectMapper;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Deque;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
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
 * @author zjk
 */
class ChatServiceTest {

    @TempDir
    Path tempDir;

    private final ChatModel chatModel = mock(ChatModel.class);
    private final RagService ragService = mock(RagService.class);
    private final RagProperties properties = new RagProperties();
    private final ObjectMapper objectMapper = new ObjectMapper();
    private ChatService service;

    @BeforeEach
    void setUp() {
        // 默认关闭持久化：普通用例只关心内存行为，也避免测试之间共享文件状态
        properties.setArchiveDir("");
        service = newService();
    }

    private ChatService newService() {
        return new ChatService(chatModel, ragService, properties, objectMapper);
    }

    private ChatService newPersistentService() {
        properties.setArchiveDir(tempDir.resolve("archive").toString());
        return newService();
    }

    private Path sessionFile() {
        return tempDir.resolve("archive").resolve(".chat").resolve("sessions.json");
    }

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
        List<Document> hits = List.of(document("doc-1", "片段A"), document("doc-1", "片段B"));
        when(ragService.search(anyString(), any(), anyBoolean(), any(), any())).thenReturn(hits);
        when(ragService.buildContext(any())).thenReturn("[1] source=a 片段A\n[2] source=b 片段B\n");
        stubChat("回答A");

        ChatService.ChatResult result = service.chat(null, "问题A", 3, List.of("架构"), "运维");

        String prompt = promptText(capturedPrompts(1).getFirst());
        assertThat(prompt).contains("片段A").contains("片段B").contains("问题A");
        assertThat(result.answer()).isEqualTo("回答A");
        assertThat(result.sources()).containsExactly("doc-1");
        assertThat(result.sessionId()).isNotBlank();

        // 参数原样透传：question/topK/expand=true/tags/category 都到达 RagService.search
        ArgumentCaptor<String> queryCaptor = ArgumentCaptor.forClass(String.class);
        ArgumentCaptor<Integer> topKCaptor = ArgumentCaptor.forClass(Integer.class);
        ArgumentCaptor<Boolean> expandCaptor = ArgumentCaptor.forClass(Boolean.class);
        @SuppressWarnings("unchecked")
        ArgumentCaptor<List<String>> tagsCaptor = ArgumentCaptor.forClass(List.class);
        ArgumentCaptor<String> categoryCaptor = ArgumentCaptor.forClass(String.class);
        verify(ragService).search(queryCaptor.capture(), topKCaptor.capture(), expandCaptor.capture(),
                tagsCaptor.capture(), categoryCaptor.capture());
        assertThat(queryCaptor.getValue()).isEqualTo("问题A");
        assertThat(topKCaptor.getValue()).isEqualTo(3);
        assertThat(expandCaptor.getValue()).isTrue();
        assertThat(tagsCaptor.getValue()).containsExactly("架构");
        assertThat(categoryCaptor.getValue()).isEqualTo("运维");

        // buildContext 收到的正是检索命中列表，而不是别的来源
        @SuppressWarnings("unchecked")
        ArgumentCaptor<List<Document>> contextCaptor = ArgumentCaptor.forClass(List.class);
        verify(ragService).buildContext(contextCaptor.capture());
        assertThat(contextCaptor.getValue()).containsExactlyElementsOf(hits);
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
        // 第 11 轮仍能看到最早一问（前 10 轮的问答共 20 条消息）；第 12 轮已被裁剪到最近 10 轮
        assertThat(promptText(prompts.get(10))).contains("QUESTION-0");
        assertThat(promptText(prompts.get(11))).doesNotContain("QUESTION-0");
    }

    @Test
    void historyIsBoundedByTotalChars() {
        properties.getChat().setMaxHistoryChars(100);
        stubSearch(document("doc-1", "片段"));
        when(ragService.buildContext(any())).thenReturn("CTX");
        when(chatModel.call(any(Prompt.class))).thenReturn(response("A".repeat(60)));

        service.chat("session-bytes", "Q".repeat(60), 3, null, null);
        service.chat("session-bytes", "R".repeat(60), 3, null, null);
        service.chat("session-bytes", "S".repeat(60), 3, null, null);

        List<Prompt> prompts = capturedPrompts(3);
        // 每轮问答各 60 字符：两轮后超过 100，成对丢弃最早一轮
        assertThat(promptText(prompts.get(2)))
                .contains("R".repeat(60))
                .doesNotContain("Q".repeat(60));
    }

    @Test
    void oversizedHistoryMessageIsTruncatedBeforeStoring() {
        stubSearch(document("doc-1", "片段"));
        when(ragService.buildContext(any())).thenReturn("CTX");
        stubChat("A".repeat(5000), "second");

        service.chat("session-truncate", "q1", 3, null, null);
        service.chat("session-truncate", "q2", 3, null, null);

        String secondPrompt = promptText(capturedPrompts(2).get(1));
        assertThat(secondPrompt).contains("A".repeat(4000)).doesNotContain("A".repeat(4001));
    }

    @Test
    void truncationKeepsCodePointBoundary() {
        stubSearch(document("doc-1", "片段"));
        when(ragService.buildContext(any())).thenReturn("CTX");
        // emoji 恰好横跨第 4000 个 UTF-16 单元（高代理在 3999，低代理在 4000）
        String answer = "a".repeat(ChatService.MAX_MESSAGE_CHARS - 1) + "😀" + "tail";
        stubChat(answer, "second");

        service.chat("session-codepoint", "q1", 3, null, null);
        service.chat("session-codepoint", "q2", 3, null, null);

        String secondPrompt = promptText(capturedPrompts(2).get(1));
        assertThat(secondPrompt).contains("a".repeat(ChatService.MAX_MESSAGE_CHARS - 1));
        // 不得留下未配对的高代理（Chat API 序列化会拒绝）
        assertThat(secondPrompt).doesNotContain("\uD83D");
    }

    @Test
    void disabledBreakerCallsModelDirectly() {
        properties.getChat().getBreaker().setEnabled(false);
        properties.getChat().getBreaker().setMinimumNumberOfCalls(1);
        ChatService directService = newService();
        stubSearch(document("doc-1", "片段"));
        when(ragService.buildContext(any())).thenReturn("CTX");
        when(chatModel.call(any(Prompt.class))).thenThrow(new IllegalStateException("chat down"));

        // 关闭熔断：失败原样抛出，连续失败也不会被包装成 ChatUnavailableException
        assertThatThrownBy(() -> directService.chat("s-disabled", "q1", 3, null, null))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("chat down");
        assertThatThrownBy(() -> directService.chat("s-disabled", "q2", 3, null, null))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("chat down");
    }

    @Test
    void openBreakerFailsFastWithoutCallingModel() {
        properties.getChat().getBreaker().setSlidingWindowSize(2);
        properties.getChat().getBreaker().setMinimumNumberOfCalls(1);
        properties.getChat().getBreaker().setFailureRateThreshold(50f);
        ChatService breakerService = newService();
        stubSearch(document("doc-1", "片段"));
        when(ragService.buildContext(any())).thenReturn("CTX");
        when(chatModel.call(any(Prompt.class)))
                .thenThrow(new IllegalStateException("chat down"))
                .thenReturn(response("OK"));

        assertThatThrownBy(() -> breakerService.chat("s-breaker", "q1", 3, null, null))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("chat down");
        assertThatThrownBy(() -> breakerService.chat("s-breaker", "q2", 3, null, null))
                .isInstanceOf(ChatUnavailableException.class)
                .hasMessageContaining("熔断");
        verify(chatModel, times(1)).call(any(Prompt.class));
    }

    @Test
    void emptyHitsDoNotWriteHistory() {
        stubSearch();
        service.chat("session-empty", "QUESTION-EMPTY", 3, null, null);

        stubSearch(document("doc-1", "片段"));
        when(ragService.buildContext(any())).thenReturn("CTX");
        stubChat("ANSWER");
        service.chat("session-empty", "QUESTION-NEXT", 3, null, null);

        // 未命中检索不产生模型调用，也不写入历史
        assertThat(promptText(capturedPrompts(1).getFirst()))
                .doesNotContain("QUESTION-EMPTY")
                .contains("QUESTION-NEXT");
    }

    @Test
    void nullModelResponseYieldsEmptyAnswerButRecordsTurn() {
        stubSearch(document("doc-1", "片段"));
        when(ragService.buildContext(any())).thenReturn("CTX");
        when(chatModel.call(any(Prompt.class))).thenReturn(null, response("SECOND"));

        ChatService.ChatResult result = service.chat("session-null", "QUESTION-NULL", 3, null, null);
        assertThat(result.answer()).isEmpty();

        service.chat("session-null", "QUESTION-AFTER", 3, null, null);
        assertThat(promptText(capturedPrompts(2).get(1)))
                .contains("QUESTION-NULL")
                .contains("QUESTION-AFTER");
    }

    @Test
    void sameSessionCallsAreSerialized() throws Exception {
        stubSearch(document("doc-1", "片段"));
        CountDownLatch firstEntered = new CountDownLatch(1);
        CountDownLatch releaseFirst = new CountDownLatch(1);
        CountDownLatch secondPreModel = new CountDownLatch(1);
        CountDownLatch secondEntered = new CountDownLatch(1);
        java.util.concurrent.atomic.AtomicInteger buildCalls = new java.util.concurrent.atomic.AtomicInteger();
        // 第二次调用完成“检索 + 拼装”后只会阻塞在会话锁上：以此作为观察点，不靠 sleep 猜时机
        when(ragService.buildContext(any())).thenAnswer(invocation -> {
            if (buildCalls.incrementAndGet() == 2) {
                secondPreModel.countDown();
            }
            return "CTX";
        });
        java.util.concurrent.atomic.AtomicInteger concurrent = new java.util.concurrent.atomic.AtomicInteger();
        java.util.concurrent.atomic.AtomicInteger maxConcurrent =
                new java.util.concurrent.atomic.AtomicInteger();
        when(chatModel.call(any(Prompt.class))).thenAnswer(invocation -> {
            int now = concurrent.incrementAndGet();
            maxConcurrent.accumulateAndGet(now, Math::max);
            try {
                if (firstEntered.getCount() > 0) {
                    firstEntered.countDown();
                    releaseFirst.await(5, TimeUnit.SECONDS);
                } else {
                    secondEntered.countDown();
                }
                return response("ANSWER");
            } finally {
                concurrent.decrementAndGet();
            }
        });

        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            Future<ChatService.ChatResult> first = pool.submit(
                    () -> service.chat("same-session", "Q-FIRST", 3, null, null));
            assertThat(firstEntered.await(5, TimeUnit.SECONDS)).isTrue();
            Future<ChatService.ChatResult> second = pool.submit(
                    () -> service.chat("same-session", "Q-SECOND", 3, null, null));
            assertThat(secondPreModel.await(5, TimeUnit.SECONDS)).isTrue();

            // 同会话整轮互斥：第一次仍阻塞在模型调用中，第二次不得进入模型
            assertThat(secondEntered.await(300, TimeUnit.MILLISECONDS)).isFalse();
            assertThat(maxConcurrent.get()).isEqualTo(1);

            releaseFirst.countDown();
            first.get(5, TimeUnit.SECONDS);
            second.get(5, TimeUnit.SECONDS);
        } finally {
            releaseFirst.countDown();
            pool.shutdownNow();
        }
        // 释放后第二次确实进入过模型，且从未与第一次并发
        assertThat(secondEntered.getCount()).isZero();
        assertThat(maxConcurrent.get()).isEqualTo(1);
    }

    @Test
    void differentSessionsAreNotSerialized() throws Exception {
        stubSearch(document("doc-1", "片段"));
        when(ragService.buildContext(any())).thenReturn("CTX");
        CountDownLatch firstEntered = new CountDownLatch(1);
        CountDownLatch releaseFirst = new CountDownLatch(1);
        CountDownLatch secondEntered = new CountDownLatch(1);
        java.util.concurrent.atomic.AtomicInteger concurrent = new java.util.concurrent.atomic.AtomicInteger();
        java.util.concurrent.atomic.AtomicInteger maxConcurrent =
                new java.util.concurrent.atomic.AtomicInteger();
        when(chatModel.call(any(Prompt.class))).thenAnswer(invocation -> {
            int now = concurrent.incrementAndGet();
            maxConcurrent.accumulateAndGet(now, Math::max);
            try {
                if (firstEntered.getCount() > 0) {
                    firstEntered.countDown();
                    releaseFirst.await(5, TimeUnit.SECONDS);
                } else {
                    secondEntered.countDown();
                }
                return response("ANSWER");
            } finally {
                concurrent.decrementAndGet();
            }
        });

        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            Future<ChatService.ChatResult> first = pool.submit(
                    () -> service.chat("session-a", "Q-A", 3, null, null));
            assertThat(firstEntered.await(5, TimeUnit.SECONDS)).isTrue();
            Future<ChatService.ChatResult> second = pool.submit(
                    () -> service.chat("session-b", "Q-B", 3, null, null));

            // 锁按会话划分：第一个会话仍阻塞在模型调用时，第二个会话必须能并发进入
            assertThat(secondEntered.await(5, TimeUnit.SECONDS)).isTrue();

            releaseFirst.countDown();
            first.get(5, TimeUnit.SECONDS);
            second.get(5, TimeUnit.SECONDS);
        } finally {
            releaseFirst.countDown();
            pool.shutdownNow();
        }
        assertThat(maxConcurrent.get()).isEqualTo(2);
    }

    @Test
    void modelFailureReleasesHistoryAndDoesNotRecordTheFailedTurn() {
        stubSearch(document("doc-1", "片段"));
        when(ragService.buildContext(any())).thenReturn("CTX");
        when(chatModel.call(any(Prompt.class)))
                .thenThrow(new IllegalStateException("model down"))
                .thenReturn(response("ANSWER"));

        assertThatThrownBy(() -> service.chat("s-1", "Q-FAILED", 3, null, null))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("model down");

        // 失败轮必须释放会话（active 计数归零、历史不写入），同一会话仍可继续
        ChatService.ChatResult result = service.chat("s-1", "Q-SECOND", 3, null, null);

        assertThat(result.answer()).isEqualTo("ANSWER");
        List<Prompt> prompts = capturedPrompts(2);
        assertThat(promptText(prompts.get(1))).contains("Q-SECOND").doesNotContain("Q-FAILED");
    }

    @Test
    void failedTurnReleasesSessionForLruEviction() {
        stubSearch(document("doc-1", "片段"));
        when(ragService.buildContext(any())).thenReturn("CTX");
        when(chatModel.call(any(Prompt.class)))
                .thenReturn(response("FIRST"))
                .thenThrow(new IllegalStateException("model down"))
                .thenReturn(response("ANSWER"));

        service.chat("s-fail", "KEEP-QUESTION", 3, null, null);
        assertThatThrownBy(() -> service.chat("s-fail", "FAILED-QUESTION", 3, null, null))
                .isInstanceOf(IllegalStateException.class);

        // 撑满 LRU 上限：失败轮若泄漏 active 计数，s-fail 将永远无法被淘汰
        for (int i = 0; i < ChatService.MAX_SESSIONS; i++) {
            service.chat("o-" + i, "QUESTION-" + i, 3, null, null);
        }
        service.chat("s-fail", "AFTER", 3, null, null);

        List<Prompt> prompts = capturedPrompts(ChatService.MAX_SESSIONS + 3);
        assertThat(promptText(prompts.getLast())).doesNotContain("KEEP-QUESTION");
    }

    @Test
    void inUseSessionIsNotEvictedByLru() throws Exception {
        stubSearch(document("doc-1", "片段"));
        when(ragService.buildContext(any())).thenReturn("CTX");

        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        List<Prompt> prompts = Collections.synchronizedList(new ArrayList<>());
        when(chatModel.call(any(Prompt.class))).thenAnswer(invocation -> {
            Prompt prompt = invocation.getArgument(0);
            prompts.add(prompt);
            if (promptText(prompt).contains("BLOCK-QUESTION")) {
                entered.countDown();
                release.await(5, TimeUnit.SECONDS);
            }
            return response("ANSWER");
        });

        for (int i = 0; i < ChatService.MAX_SESSIONS; i++) {
            service.chat("s-" + i, "QUESTION-" + i, 3, null, null);
        }

        ExecutorService executor = Executors.newSingleThreadExecutor();
        try {
            Future<ChatService.ChatResult> blocked = executor.submit(
                    () -> service.chat("s-0", "BLOCK-QUESTION", 3, null, null));
            assertThat(entered.await(5, TimeUnit.SECONDS)).isTrue();

            // s-0 正在模型调用中：访问其余会话，使它成为最久未用（普通 LRU 会先淘汰它）
            for (int i = 1; i < ChatService.MAX_SESSIONS; i++) {
                service.chat("s-" + i, "TOUCH-" + i, 3, null, null);
            }
            // 第 101 个会话触发淘汰：必须跳过使用中的 s-0
            service.chat("s-overflow", "OVERFLOW", 3, null, null);

            release.countDown();
            blocked.get(5, TimeUnit.SECONDS);
        } finally {
            release.countDown();
            executor.shutdownNow();
        }

        // s-0 整轮历史仍完整
        service.chat("s-0", "AFTER-QUESTION", 3, null, null);
        assertThat(promptText(prompts.getLast())).contains("BLOCK-QUESTION").contains("ANSWER");
        // 淘汰确实发生：最久未用的 s-1 已被移出
        service.chat("s-1", "CHECK-S1", 3, null, null);
        assertThat(promptText(prompts.getLast())).doesNotContain("TOUCH-1");
    }

    @Test
    void leastRecentlyUsedSessionIsEvictedBeyondLimit() {
        stubSearch(document("doc-1", "片段"));
        when(ragService.buildContext(any())).thenReturn("CTX");
        when(chatModel.call(any(Prompt.class))).thenReturn(response("ANSWER"));

        service.chat("s-0", "FIRST-QUESTION", 3, null, null);
        for (int i = 1; i <= 99; i++) {
            service.chat("s-" + i, "QUESTION-" + i, 3, null, null);
        }
        // 重新访问 s-0：access-order 下它移到最近使用端；若按插入顺序则仍在最旧端
        service.chat("s-0", "REACCESS-QUESTION", 3, null, null);
        // 溢出插入：应淘汰最久未用的 s-1，s-0 必须存活
        service.chat("s-100", "OVERFLOW-QUESTION", 3, null, null);

        service.chat("s-0", "AFTER-QUESTION", 3, null, null);
        service.chat("s-1", "CHECK-S1", 3, null, null);

        // 调用序列：0=s-0 首轮，1..99=s-1..s-99，100=s-0 复访，101=s-100 溢出，102=s-0 校验，103=s-1 校验
        List<Prompt> prompts = capturedPrompts(104);
        assertThat(promptText(prompts.get(102)))
                .contains("FIRST-QUESTION")
                .contains("REACCESS-QUESTION");
        assertThat(promptText(prompts.get(103))).doesNotContain("QUESTION-1");
    }

    @Test
    void sessionHistoryIsPersistedAndReloaded() throws Exception {
        stubSearch(document("doc-1", "片段"));
        when(ragService.buildContext(any())).thenReturn("CTX");
        stubChat("ANSWER-ONE", "ANSWER-TWO");

        ChatService first = newPersistentService();
        first.chat("persisted", "QUESTION-ONE", 3, null, null);

        assertThat(sessionFile()).exists();
        String stored = Files.readString(sessionFile());
        assertThat(stored).contains("persisted").contains("QUESTION-ONE").contains("ANSWER-ONE");
        // 原子写只留下目标文件，不残留临时文件
        try (var files = Files.list(sessionFile().getParent())) {
            assertThat(files.map(path -> path.getFileName().toString()))
                    .containsExactly("sessions.json");
        }

        // 新实例（模拟重启）加载文件后，追问必须能看到上一轮问答
        ChatService reloaded = newService();
        reloaded.chat("persisted", "QUESTION-TWO", 3, null, null);

        String secondPrompt = promptText(capturedPrompts(2).get(1));
        assertThat(secondPrompt)
                .contains("QUESTION-ONE")
                .contains("ANSWER-ONE")
                .contains("QUESTION-TWO");
    }

    @Test
    void archiveDisabledKeepsHistoryInMemoryOnly() throws Exception {
        Path blocker = tempDir.resolve("not-a-directory");
        Files.writeString(blocker, "x");
        properties.setArchiveDir(blocker.toString());
        stubSearch(document("doc-1", "片段"));
        when(ragService.buildContext(any())).thenReturn("CTX");
        stubChat("ANSWER-ONE", "ANSWER-TWO");

        ChatService memoryOnly = newService();
        memoryOnly.chat("memory", "QUESTION-ONE", 3, null, null);
        memoryOnly.chat("memory", "QUESTION-TWO", 3, null, null);

        // 内存中仍有历史（第二轮能看到第一轮），但归档不可用时绝不写文件
        assertThat(promptText(capturedPrompts(2).get(1)))
                .contains("QUESTION-ONE")
                .contains("ANSWER-ONE");
        assertThat(sessionFile()).doesNotExist();
    }

    @Test
    void corruptSessionFileIsIgnoredOnLoad() throws Exception {
        Path chatDir = tempDir.resolve("archive").resolve(".chat");
        Files.createDirectories(chatDir);
        Files.writeString(chatDir.resolve("sessions.json"), "{not-json");
        stubSearch(document("doc-1", "片段"));
        when(ragService.buildContext(any())).thenReturn("CTX");
        stubChat("ANSWER");

        // 损坏文件只告警：服务正常构造，并从空历史开始
        ChatService recovered = newPersistentService();
        recovered.chat("fresh", "QUESTION", 3, null, null);

        assertThat(promptText(capturedPrompts(1).getFirst())).doesNotContain("not-json");
        // 下一轮保存会把损坏文件覆盖为合法内容
        assertThat(Files.readString(sessionFile())).contains("fresh").contains("QUESTION");
    }

    @Test
    void sessionsBeyondLimitKeepOnlyMostRecentOnLoadAndSave() throws Exception {
        Path chatDir = tempDir.resolve("archive").resolve(".chat");
        Files.createDirectories(chatDir);
        Map<String, List<Map<String, String>>> stored = new LinkedHashMap<>();
        for (int i = 0; i <= ChatService.MAX_SESSIONS; i++) {
            // 成对历史：加载会规范化并丢弃无回答的半轮
            stored.put("s-" + i, List.of(
                    Map.of("role", "user", "text", "QUESTION-" + i),
                    Map.of("role", "assistant", "text", "ANSWER-" + i)));
        }
        objectMapper.writeValue(chatDir.resolve("sessions.json"), stored);
        stubSearch(document("doc-1", "片段"));
        when(ragService.buildContext(any())).thenReturn("CTX");
        when(chatModel.call(any(Prompt.class))).thenReturn(response("ANSWER"));

        ChatService loaded = newPersistentService();
        loaded.chat("s-100", "AFTER", 3, null, null);
        loaded.chat("s-0", "CHECK", 3, null, null);

        List<Prompt> prompts = capturedPrompts(2);
        assertThat(promptText(prompts.get(0))).contains("QUESTION-100");
        // s-0 是最旧的会话：加载时已按上限淘汰，追问看不到旧历史
        assertThat(promptText(prompts.get(1))).doesNotContain("QUESTION-0");

        // 保存同样只保留最近的 MAX_SESSIONS 个会话（s-1 在本轮被 LRU 淘汰）
        Map<String, Object> persisted = objectMapper.readValue(sessionFile(),
                new tools.jackson.core.type.TypeReference<Map<String, Object>>() { });
        assertThat(persisted).hasSize(ChatService.MAX_SESSIONS).doesNotContainKey("s-1");
    }

    @Test
    void loadedHistoryIsTruncatedToMessageAndCharBudgets() throws Exception {
        properties.getChat().setMaxHistoryChars(100);
        Path chatDir = tempDir.resolve("archive").resolve(".chat");
        Files.createDirectories(chatDir);
        List<Map<String, String>> messages = new ArrayList<>();
        for (int i = 0; i < 24; i++) {
            messages.add(Map.of("role", i % 2 == 0 ? "user" : "assistant", "text", "M-" + i + "-" + "x".repeat(50)));
        }
        objectMapper.writeValue(chatDir.resolve("sessions.json"), Map.of("long", messages));
        stubSearch(document("doc-1", "片段"));
        when(ragService.buildContext(any())).thenReturn("CTX");
        when(chatModel.call(any(Prompt.class))).thenReturn(response("ANSWER"));

        ChatService loaded = newPersistentService();
        loaded.chat("long", "AFTER", 3, null, null);

        String prompt = promptText(capturedPrompts(1).getFirst());
        // 24 条先压到最近 20 条（M-4..M-23），再按 100 字符上限成对丢弃到只剩最近一轮
        assertThat(prompt)
                .doesNotContain("M-3-")
                .doesNotContain("M-21-")
                .contains("M-22-")
                .contains("M-23-");
    }

    @Test
    void loadedHistoryIsNormalizedToAlternatingTurnsStartingWithUser() throws Exception {
        Path chatDir = tempDir.resolve("archive").resolve(".chat");
        Files.createDirectories(chatDir);
        // 旧文件/手工编辑可能留下：assistant 开头、连续 user、末尾半轮（user 无回答）
        objectMapper.writeValue(chatDir.resolve("sessions.json"), Map.of("odd", List.of(
                Map.of("role", "assistant", "text", "ORPHAN-ASSISTANT"),
                Map.of("role", "user", "text", "Q1"),
                Map.of("role", "user", "text", "Q2"),
                Map.of("role", "assistant", "text", "A2"),
                Map.of("role", "user", "text", "HALF-TURN"))));
        stubSearch(document("doc-1", "片段"));
        when(ragService.buildContext(any())).thenReturn("CTX");
        when(chatModel.call(any(Prompt.class))).thenReturn(response("ANSWER"));

        ChatService loaded = newPersistentService();
        loaded.chat("odd", "NEW", 3, null, null);

        List<Message> instructions = capturedPrompts(1).getFirst().getInstructions();
        // 去掉开头的 System 与末尾的新问题，只看恢复的历史
        List<Message> history = instructions.subList(1, instructions.size() - 1);
        assertThat(history).isNotEmpty();
        assertThat(history.getFirst()).isInstanceOf(UserMessage.class);
        for (int i = 0; i < history.size(); i++) {
            assertThat(history.get(i))
                    .isInstanceOf(i % 2 == 0 ? UserMessage.class : AssistantMessage.class);
        }
        // 孤儿 assistant 与半轮 user 被丢弃；连续 user 只保留后者（后一个问题对应 A2）
        assertThat(history).extracting(Message::getText)
                .containsExactly("Q2", "A2");
    }

    @Test
    void persistenceOfOneSessionDoesNotWaitForAnotherSessionsInFlightCall() throws Exception {
        stubSearch(document("doc-1", "片段"));
        when(ragService.buildContext(any())).thenReturn("CTX");
        CountDownLatch aEntered = new CountDownLatch(1);
        CountDownLatch releaseA = new CountDownLatch(1);
        when(chatModel.call(any(Prompt.class))).thenAnswer(invocation -> {
            Prompt prompt = invocation.getArgument(0);
            if (promptText(prompt).contains("QUESTION-A")) {
                aEntered.countDown();
                releaseA.await(30, TimeUnit.SECONDS);
                return response("ANSWER-A");
            }
            return response("ANSWER-B");
        });

        ChatService persistent = newPersistentService();
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            // A 持 history 锁阻塞在模型调用中（旧实现下 B 的落盘要等这把锁）
            Future<ChatService.ChatResult> a = pool.submit(
                    () -> persistent.chat("session-a", "QUESTION-A", 3, null, null));
            assertThat(aEntered.await(5, TimeUnit.SECONDS)).isTrue();

            Future<ChatService.ChatResult> b = pool.submit(
                    () -> persistent.chat("session-b", "QUESTION-B", 3, null, null));
            // 确定性证明“B 不等 A”：A 仍阻塞在 releaseA 闩锁上时 B 已完成（F-10-10）；
            // get 的限时只是完成信号的调度界限，正常路径不消耗该等待
            b.get(5, TimeUnit.SECONDS);
            assertThat(a.isDone()).as("A 仍被闩锁阻塞时 B 已完成，证明 B 没有等 A").isFalse();

            String stored = Files.readString(sessionFile());
            assertThat(stored).contains("session-b").contains("QUESTION-B").contains("ANSWER-B");

            releaseA.countDown();
            a.get(5, TimeUnit.SECONDS);

            // F-10-11 落盘顺序：A 后完成时按最新快照落盘，不得把先完成的 B 整表覆盖丢弃
            String settled = Files.readString(sessionFile());
            assertThat(settled)
                    .contains("session-a").contains("QUESTION-A").contains("ANSWER-A")
                    .contains("session-b").contains("QUESTION-B").contains("ANSWER-B");
        } finally {
            releaseA.countDown();
            pool.shutdownNow();
            assertThat(pool.awaitTermination(5, TimeUnit.SECONDS)).isTrue();
        }
    }

    @Test
    void persistenceDoesNotAcquireHistoryLocks() throws Exception {
        stubSearch(document("doc-1", "片段"));
        when(ragService.buildContext(any())).thenReturn("CTX");
        when(chatModel.call(any(Prompt.class))).thenReturn(response("ANSWER"));

        ChatService persistent = newPersistentService();
        persistent.chat("held", "QUESTION", 3, null, null);
        Deque<Message> history = sessionHistory(persistent, "held");

        CountDownLatch locked = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        Thread holder = new Thread(() -> {
            synchronized (history) {
                locked.countDown();
                try {
                    release.await(5, TimeUnit.SECONDS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }
        });
        holder.start();
        assertThat(locked.await(5, TimeUnit.SECONDS)).isTrue();

        ExecutorService executor = Executors.newSingleThreadExecutor();
        try {
            Future<?> persist = executor.submit(() -> {
                try {
                    persistSessions(persistent);
                } catch (Exception e) {
                    throw new IllegalStateException(e);
                }
            });
            // history 锁被外部持有（holder 仍在闩锁内）：持久化只读不可变快照即可完成，
            // 限时只是完成信号的调度界限，正常路径不消耗（F-10-10 同类处理）
            persist.get(5, TimeUnit.SECONDS);
            assertThat(release.getCount()).as("持久化完成时原闩锁仍被持有").isEqualTo(1);
        } finally {
            release.countDown();
            holder.join(5_000);
            executor.shutdownNow();
        }
        assertThat(holder.isAlive()).isFalse();
        assertThat(Files.readString(sessionFile())).contains("QUESTION").contains("ANSWER");
    }

    @Test
    void persistenceUsesLastCompleteSnapshotAndNeverAHalfTurn() throws Exception {
        stubSearch(document("doc-1", "片段"));
        when(ragService.buildContext(any())).thenReturn("CTX");
        when(chatModel.call(any(Prompt.class))).thenReturn(response("ANSWER"));

        ChatService persistent = newPersistentService();
        persistent.chat("pair", "QUESTION", 3, null, null);
        Deque<Message> history = sessionHistory(persistent, "pair");

        // 模拟 appendToHistory 的两步写入中间：只有问句，回答尚未加入
        synchronized (history) {
            history.addLast(new UserMessage("HALF-QUESTION"));
        }
        persistSessions(persistent);

        // 快照只在成对写入完成时整体替换，落盘永远是最近一次完整问答
        String stored = Files.readString(sessionFile());
        assertThat(stored).contains("QUESTION").contains("ANSWER").doesNotContain("HALF-QUESTION");
    }

    @SuppressWarnings("unchecked")
    private static Deque<Message> sessionHistory(ChatService chatService, String sessionId) throws Exception {
        Field field = ChatService.class.getDeclaredField("sessions");
        field.setAccessible(true);
        Map<String, Deque<Message>> sessions = (Map<String, Deque<Message>>) field.get(chatService);
        return sessions.get(sessionId);
    }

    private static void persistSessions(ChatService chatService) throws Exception {
        Method method = ChatService.class.getDeclaredMethod("persistSessions");
        method.setAccessible(true);
        method.invoke(chatService);
    }
}
