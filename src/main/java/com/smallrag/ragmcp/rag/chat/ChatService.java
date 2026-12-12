package com.smallrag.ragmcp.rag.chat;

import com.smallrag.ragmcp.config.RagProperties;
import com.smallrag.ragmcp.rag.RagService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.messages.SystemMessage;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.ai.document.Document;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Deque;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;

/**
 * 基于 RAG 的可选对话服务：先检索知识库拼装上下文，再调用独立的 Chat 模型生成回答。
 *
 * <p>会话历史只保存在内存中且仅有原始问答文本（不含检索上下文），每会话保留最近 10 轮
 * （20 条消息），最多 100 个会话并按访问顺序淘汰最久未用者；进程重启即丢失。
 * 不取索引活动锁：检索与 {@code rag_search} 同级，只读。
 *
 * @author zjk
 */
@RequiredArgsConstructor
@Slf4j
public class ChatService {

    /**
     * 内存中保留的最大会话数，超出后淘汰最久未访问的会话。
     */
    static final int MAX_SESSIONS = 100;

    /**
     * 单会话保留的最大消息数（10 轮问答）。
     */
    static final int MAX_HISTORY_MESSAGES = 20;

    private static final String SYSTEM_PROMPT = """
            你是知识库问答助手。只依据用户消息中给出的参考资料回答，不要编造资料之外的事实。
            如果参考资料不足以回答，明确说明“知识库中没有足够信息”，并可以给出基于常识的谨慎补充。
            使用与问题相同的语言回答，保持简洁。""";

    private final ChatModel chatModel;
    private final RagService ragService;
    private final RagProperties properties;

    /**
     * 会话历史：access-order 的 LinkedHashMap，读取即刷新访问顺序，超过上限淘汰最久未用。
     */
    private final Map<String, Deque<Message>> sessions = Collections.synchronizedMap(
            new LinkedHashMap<>(16, 0.75f, true) {
                @Override
                protected boolean removeEldestEntry(Map.Entry<String, Deque<Message>> eldest) {
                    return size() > MAX_SESSIONS;
                }
            });

    /**
     * 一轮对话：检索 → 拼装上下文与历史 → 调用 Chat 模型 → 记录原始问答。
     *
     * @param sessionId 会话 id；为空时服务端生成并在结果中返回
     * @param question  用户问题
     * @param topK      检索片段数量，null 或非正数时使用默认值
     * @param tags      标签过滤（命中任一），可为空
     * @param category  分类过滤（单值），可为空
     * @return 回答、会话 id 与命中文档 id（去重）
     */
    public ChatResult chat(String sessionId, String question, Integer topK, List<String> tags, String category) {
        String effectiveSessionId = (sessionId == null || sessionId.isBlank())
                ? UUID.randomUUID().toString()
                : sessionId;

        List<Document> documents = ragService.search(question, topK, true, tags, category);
        if (documents.isEmpty()) {
            log.debug("对话检索未命中，question={}", question);
            return new ChatResult(properties.getEmptyContextAnswer(), effectiveSessionId, List.of());
        }

        String context = ragService.buildContext(documents);
        List<String> sources = documents.stream()
                .map(document -> document.getMetadata().get("doc_id"))
                .filter(Objects::nonNull)
                .map(String::valueOf)
                .filter(source -> !source.isBlank())
                .distinct()
                .toList();

        List<Message> messages = new ArrayList<>();
        messages.add(new SystemMessage(SYSTEM_PROMPT));
        messages.addAll(historySnapshot(effectiveSessionId));
        messages.add(new UserMessage("参考资料：\n" + context + "\n问题：" + question));

        ChatResponse response = chatModel.call(new Prompt(messages));
        String answer = extractAnswer(response);
        appendHistory(effectiveSessionId, question, answer);
        return new ChatResult(answer, effectiveSessionId, sources);
    }

    /**
     * 对话结果。
     *
     * @param answer    模型回答；无命中时为固定的空库提示
     * @param sessionId 会话 id（缺省时由服务端生成）
     * @param sources   命中文档 id 去重列表，便于溯源
     */
    public record ChatResult(String answer, String sessionId, List<String> sources) {
    }

    private static String extractAnswer(ChatResponse response) {
        if (response == null || response.getResult() == null || response.getResult().getOutput() == null) {
            return "";
        }
        String text = response.getResult().getOutput().getText();
        return text == null ? "" : text;
    }

    private Deque<Message> sessionHistory(String sessionId) {
        synchronized (sessions) {
            // access-order：get 会把该会话移到队尾，淘汰时先丢最久未用者
            Deque<Message> history = sessions.get(sessionId);
            if (history == null) {
                history = new ArrayDeque<>();
                sessions.put(sessionId, history);
            }
            return history;
        }
    }
    private List<Message> historySnapshot(String sessionId) {
        Deque<Message> history = sessionHistory(sessionId);
        synchronized (history) {
            return new ArrayList<>(history);
        }
    }

    private void appendHistory(String sessionId, String question, String answer) {
        Deque<Message> history = sessionHistory(sessionId);
        synchronized (history) {
            history.addLast(new UserMessage(question));
            history.addLast(new AssistantMessage(answer));
            while (history.size() > MAX_HISTORY_MESSAGES) {
                history.removeFirst();
            }
        }
    }
}
