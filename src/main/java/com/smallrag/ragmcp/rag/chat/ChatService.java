package com.smallrag.ragmcp.rag.chat;

import com.smallrag.ragmcp.config.RagProperties;
import com.smallrag.ragmcp.rag.RagService;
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
import java.util.Deque;
import java.util.HashMap;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;

/**
 * 基于 RAG 的可选对话服务：先检索知识库拼装上下文，再调用独立的 Chat 模型生成回答。
 *
 * <p>会话历史只保存在内存中且仅有原始问答文本（不含检索上下文），每会话保留最近 10 轮
 * （20 条消息）且累计不超过 {@code rag.chat.max-history-chars}（默认 20,000 字符，单条先
 * 截断到 4,000），最多 100 个会话并按访问顺序淘汰最久未用者（正在模型调用中的会话不淘汰）；进程重启即丢失。
 * 对话模型调用经 {@link ChatCallBreaker} 熔断保护。
 * 不取索引活动锁：检索与 {@code rag_search} 同级，只读。
 *
 * @author zjk
 */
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

    /**
     * 单条历史消息的最大字符数：超长问答在追加时先截断，避免一条消息独占整个会话预算。
     */
    static final int MAX_MESSAGE_CHARS = 4_000;

    private static final String SYSTEM_PROMPT = """
            你是知识库问答助手。只依据用户消息中给出的参考资料回答，不要编造资料之外的事实。
            如果参考资料不足以回答，明确说明“知识库中没有足够信息”，并可以给出基于常识的谨慎补充。
            使用与问题相同的语言回答，保持简洁。""";

    private final ChatModel chatModel;
    private final RagService ragService;
    private final RagProperties properties;
    private final ChatCallBreaker callBreaker;

    /**
     * 会话历史：access-order 的 LinkedHashMap，读取即刷新访问顺序；超过上限时
     * 从最久未用端淘汰，但跳过正在模型调用中的会话（见 {@link #evictExcess()}）。
     */
    private final Map<String, Deque<Message>> sessions = new LinkedHashMap<>(16, 0.75f, true);

    /**
     * 正在模型调用中的会话引用计数：同一会话可能有多线程排队（history 锁串行），
     * 计数归零前不得被 LRU 淘汰。
     */
    private final Map<String, Integer> activeSessions = new HashMap<>();

    /**
     * @param chatModel  对话模型
     * @param ragService 检索服务
     * @param properties RAG 配置（读取 {@code rag.chat.*}）
     */
    public ChatService(ChatModel chatModel, RagService ragService, RagProperties properties) {
        this.chatModel = chatModel;
        this.ragService = ragService;
        this.properties = properties;
        this.callBreaker = new ChatCallBreaker(properties.getChat().getBreaker());
    }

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
        Deque<Message> history = acquireHistory(effectiveSessionId);
        String answer;
        // 单会话整轮互斥：快照→生成→写入全程持锁，历史顺序一致；代价是同会话串行且模型调用期间持锁。
        try {
            synchronized (history) {
                messages.addAll(history);
                messages.add(new UserMessage("参考资料：\n" + context + "\n问题：" + question));
                ChatResponse response = callBreaker.execute(() -> chatModel.call(new Prompt(messages)));
                answer = extractAnswer(response);
                appendToHistory(history, question, answer);
            }
        } finally {
            releaseHistory(effectiveSessionId);
        }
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

    /**
     * 取出（或创建）会话历史并标记为使用中；必须与 {@link #releaseHistory(String)} 成对调用。
     */
    private Deque<Message> acquireHistory(String sessionId) {
        synchronized (sessions) {
            // access-order：get 会把该会话移到队尾，淘汰时先丢最久未用者
            Deque<Message> history = sessions.get(sessionId);
            if (history == null) {
                history = new ArrayDeque<>();
                sessions.put(sessionId, history);
            }
            activeSessions.merge(sessionId, 1, Integer::sum);
            evictExcess();
            return history;
        }
    }

    /**
     * 解除使用中标记并补偿淘汰。
     */
    private void releaseHistory(String sessionId) {
        synchronized (sessions) {
            activeSessions.computeIfPresent(sessionId, (key, count) -> count <= 1 ? null : count - 1);
            evictExcess();
        }
    }

    /**
     * 把会话数压回上限：从最久未用端开始，跳过正在模型调用中的会话；
     * 全部在用则本轮不淘汰，等下一次 put/release 再试。
     */
    private void evictExcess() {
        Iterator<Map.Entry<String, Deque<Message>>> iterator = sessions.entrySet().iterator();
        while (sessions.size() > MAX_SESSIONS && iterator.hasNext()) {
            Map.Entry<String, Deque<Message>> eldest = iterator.next();
            if (activeSessions.containsKey(eldest.getKey())) {
                continue;
            }
            iterator.remove();
        }
    }

    /**
     * 追加一轮问答并按会话预算淘汰。
     *
     * <p>字符上限是软上限：至少保留最新一轮（单轮最多 {@code 2 × MAX_MESSAGE_CHARS}），
     * 即使它本身超过 {@code rag.chat.max-history-chars} 也不丢弃，避免刚生成的回答立刻丢失。
     */
    private void appendToHistory(Deque<Message> history, String question, String answer) {
        history.addLast(new UserMessage(truncate(question)));
        history.addLast(new AssistantMessage(truncate(answer)));
        while (history.size() > MAX_HISTORY_MESSAGES) {
            history.removeFirst();
        }
        int maxChars = properties.getChat().getMaxHistoryChars();
        // 成对丢弃最早的问答；至少保留当前这一轮，避免把刚生成的回答立刻丢掉
        while (history.size() > 2 && totalChars(history) > maxChars) {
            history.removeFirst();
            history.removeFirst();
        }
    }

    private static String truncate(String text) {
        if (text == null) {
            return "";
        }
        if (text.length() <= MAX_MESSAGE_CHARS) {
            return text;
        }
        int end = MAX_MESSAGE_CHARS;
        // 不在代理对中间截断：否则历史里会留下未配对代理，序列化到 Chat API 可能被拒绝
        if (Character.isLowSurrogate(text.charAt(end)) && Character.isHighSurrogate(text.charAt(end - 1))) {
            end--;
        }
        return text.substring(0, end);
    }

    private static int totalChars(Deque<Message> history) {
        int total = 0;
        for (Message message : history) {
            String text = message.getText();
            total += text == null ? 0 : text.length();
        }
        return total;
    }
}
