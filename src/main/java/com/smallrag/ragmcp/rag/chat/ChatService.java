package com.smallrag.ragmcp.rag.chat;

import com.smallrag.ragmcp.config.RagProperties;
import com.smallrag.ragmcp.rag.RagService;
import com.smallrag.ragmcp.rag.chunking.TextTruncation;
import lombok.extern.slf4j.Slf4j;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.messages.SystemMessage;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.ai.document.Document;
import reactor.core.publisher.Flux;
import reactor.core.publisher.SignalType;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardCopyOption;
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
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * 基于 RAG 的可选对话服务：先检索知识库拼装上下文，再调用独立的 Chat 模型生成回答。
 *
 * <p>会话历史只保存原始问答文本（不含检索上下文），每会话保留最近 10 轮
 * （20 条消息）且累计不超过 {@code rag.chat.max-history-chars}（默认 20,000 字符，单条先
 * 截断到 4,000），最多 100 个会话并按访问顺序淘汰最久未用者（正在模型调用中的会话不淘汰）。
 * 归档目录可用时，每轮问答后把全部会话原子写入 {@code <archive-dir>/.chat/sessions.json}，
 * 下次启动加载并套用与运行时相同的截断规则；归档禁用或不可写时只保留内存，重启即丢失。
 * 对话模型调用经 {@link ChatCallBreaker} 熔断保护。
 * 不取索引活动锁：检索与 {@code rag_search} 同级，只读。
 *
 * <p>持久化边界（F-10-3，评估后有意不扩展）：写入是“临时文件 + 原子 rename”，
 * 没有文件/目录 fsync——进程崩溃不会丢历史，掉电可能丢最近若干轮（非关键数据）；
 * 每轮重写全部会话，成本随总历史线性增长；启动加载整文件读入，文件大小不设上限
 * （解析后再按会话/消息/字符上限裁剪，畸形超大文件在解析阶段的内存峰值不受控）。
 * 需要更强耐久性或上限时再复用项目的状态文件原子写工具。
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

    /**
     * 归档目录下存放会话历史的子目录与文件名。
     */
    private static final String SESSION_DIRECTORY = ".chat";
    private static final String SESSION_FILE = "sessions.json";

    private final ChatModel chatModel;
    private final RagService ragService;
    private final RagProperties properties;
    private final ObjectMapper objectMapper;
    private final ChatCallBreaker callBreaker;

    /**
     * 会话历史持久化目录；归档目录不可用时为 {@code null}（只保留内存）。
     */
    private final Path sessionDirectory;

    /**
     * 会话历史文件；{@link #sessionDirectory} 为 {@code null} 时同样为 {@code null}。
     */
    private final Path sessionFile;

    /**
     * 串行化文件写入并保证快照顺序：后保存的快照不会先写、再被旧快照覆盖。
     */
    private final Object persistLock = new Object();

    /**
     * 会话历史：access-order 的 LinkedHashMap，读取即刷新访问顺序；超过上限时
     * 从最久未用端淘汰，但跳过正在模型调用中的会话（见 {@link #evictExcess()}）。
     *
     * <p>每个会话的 deque 只在它自己的 history 锁下访问（F-10-4：全部读写都在
     * {@code synchronized (history)} 内，故用非并发的 {@link ArrayDeque}；
     * 并发容器只会制造“存在无锁访问”的错觉）；持久化不读取 deque，
     * 而是读取追加时在锁内整体替换的不可变快照 {@link #latestSnapshots}。
     */
    private final Map<String, Deque<Message>> sessions = new LinkedHashMap<>(16, 0.75f, true);

    /**
     * 每会话最近一次完整历史的不可变快照：在 history 锁内随成对写入一起更新
     * （加载时同步填充、淘汰时移除），持久化只读它，绝不等待正在模型调用中的会话。
     */
    private final Map<String, List<StoredMessage>> latestSnapshots = new ConcurrentHashMap<>();

    /**
     * 正在模型调用中的会话引用计数：同一会话可能有多线程排队（history 锁串行），
     * 计数归零前不得被 LRU 淘汰。
     */
    private final Map<String, Integer> activeSessions = new HashMap<>();

    /**
     * @param chatModel    对话模型
     * @param ragService   检索服务
     * @param properties   RAG 配置（读取 {@code rag.chat.*} 与归档目录）
     * @param objectMapper 会话历史 JSON 序列化
     */
    public ChatService(ChatModel chatModel, RagService ragService, RagProperties properties,
            ObjectMapper objectMapper) {
        this.chatModel = chatModel;
        this.ragService = ragService;
        this.properties = properties;
        this.objectMapper = objectMapper;
        this.callBreaker = new ChatCallBreaker(properties.getChat().getBreaker());
        this.sessionDirectory = resolveSessionDirectory(properties.getArchiveDir());
        this.sessionFile = sessionDirectory == null ? null : sessionDirectory.resolve(SESSION_FILE);
        loadSessions();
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
            log.debug("对话检索未命中，questionLength={}", question == null ? 0 : question.length());
            return new ChatResult(properties.getEmptyContextAnswer(), effectiveSessionId, List.of());
        }

        String context = ragService.buildContext(documents);
        List<String> sources = sources(documents);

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
                appendToHistory(effectiveSessionId, history, question, answer);
            }
        } finally {
            releaseHistory(effectiveSessionId);
        }
        // 成功轮结束后落盘：此时淘汰已补偿完成，文件与内存状态一致；失败只告警
        persistSessions();
        return new ChatResult(answer, effectiveSessionId, sources);
    }

    /**
     * 流式一轮对话：与 {@link #chat} 相同的检索、上下文与会话历史，但回答以增量文本返回。
     *
     * <p>返回的 {@link ChatStream#deltas()} 是冷流，调用方必须订阅；订阅结束（完成/出错/取消）时
     * 释放会话占用，只有正常完成才把整轮问答写入历史并落盘。流进行中不持 history 锁，
     * 因此同一会话的并发流式请求可能交错写历史（浏览器 UI 每会话一次只发起一个流）。
     * 熔断只包住流的创建，订阅期错误不计入熔断统计。
     *
     * @param sessionId 会话 id；为空时服务端生成
     * @param question  用户问题
     * @param topK      检索片段数量，null 或非正数时使用默认值
     * @param tags      标签过滤（命中任一），可为空
     * @param category  分类过滤（单值），可为空
     * @return 会话 id、命中文档 id 与增量文本流
     */
    public ChatStream stream(String sessionId, String question, Integer topK, List<String> tags, String category) {
        String effectiveSessionId = (sessionId == null || sessionId.isBlank())
                ? UUID.randomUUID().toString()
                : sessionId;

        List<Document> documents = ragService.search(question, topK, true, tags, category);
        if (documents.isEmpty()) {
            log.debug("流式对话检索未命中，questionLength={}", question == null ? 0 : question.length());
            return new ChatStream(effectiveSessionId, List.of(), Flux.just(properties.getEmptyContextAnswer()));
        }

        String context = ragService.buildContext(documents);
        List<String> sources = sources(documents);

        List<Message> messages = new ArrayList<>();
        messages.add(new SystemMessage(SYSTEM_PROMPT));
        Deque<Message> history = acquireHistory(effectiveSessionId);
        synchronized (history) {
            messages.addAll(history);
        }
        messages.add(new UserMessage("参考资料：\n" + context + "\n问题：" + question));

        StringBuilder answer = new StringBuilder();
        AtomicBoolean finished = new AtomicBoolean();
        Flux<ChatResponse> modelStream;
        try {
            modelStream = callBreaker.execute(() -> chatModel.stream(new Prompt(messages)));
        } catch (RuntimeException e) {
            // 熔断打开等同步失败：流不会订阅，必须在此释放会话占用
            releaseHistory(effectiveSessionId);
            throw e;
        }
        Flux<String> deltas = modelStream
                .filter(response -> response != null && response.getResult() != null
                        && response.getResult().getOutput() != null)
                .map(response -> response.getResult().getOutput().getText())
                .filter(text -> text != null && !text.isEmpty())
                .doOnNext(answer::append)
                .doFinally(signal -> finishStream(effectiveSessionId, history, question, answer, signal, finished));
        return new ChatStream(effectiveSessionId, sources, deltas);
    }

    /**
     * 流结束的统一收尾：只在首次回调生效，正常完成才写历史；无论成败都释放会话占用。
     */
    private void finishStream(String sessionId, Deque<Message> history, String question,
            StringBuilder answer, SignalType signal, AtomicBoolean finished) {
        if (!finished.compareAndSet(false, true)) {
            return;
        }
        try {
            if (signal == SignalType.ON_COMPLETE) {
                synchronized (history) {
                    appendToHistory(sessionId, history, question, answer.toString());
                }
                persistSessions();
            }
        } finally {
            releaseHistory(sessionId);
        }
    }

    private static List<String> sources(List<Document> documents) {
        return documents.stream()
                .map(document -> document.getMetadata().get("doc_id"))
                .filter(Objects::nonNull)
                .map(String::valueOf)
                .filter(source -> !source.isBlank())
                .distinct()
                .toList();
    }

    /**
     * 流式对话句柄。
     *
     * @param sessionId 会话 id（缺省时由服务端生成）
     * @param sources   命中文档 id 去重列表
     * @param deltas    增量回答文本（冷流，需订阅）
     */
    public record ChatStream(String sessionId, List<String> sources, Flux<String> deltas) {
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
            latestSnapshots.remove(eldest.getKey());
        }
    }

    /**
     * 追加一轮问答并按会话预算淘汰，最后在 history 锁内整体替换该会话的持久化快照。
     *
     * <p>字符上限是软上限：至少保留最新一轮（单轮最多 {@code 2 × MAX_MESSAGE_CHARS}），
     * 即使它本身超过 {@code rag.chat.max-history-chars} 也不丢弃，避免刚生成的回答立刻丢失。
     */
    private void appendToHistory(String sessionId, Deque<Message> history, String question, String answer) {
        // 成对写入在调用方的 history 锁内完成；快照也在同一把锁内更新，绝不会落盘半轮
        history.addLast(new UserMessage(truncate(question)));
        history.addLast(new AssistantMessage(truncate(answer)));
        trim(history, properties.getChat().getMaxHistoryChars());
        latestSnapshots.put(sessionId, toStoredMessages(history));
    }

    /**
     * 把历史转成不可变的可序列化快照：只保留 user / assistant 的角色与原始文本。
     */
    private static List<StoredMessage> toStoredMessages(Deque<Message> history) {
        List<StoredMessage> messages = new ArrayList<>(history.size());
        for (Message message : history) {
            String role = message instanceof UserMessage ? "user"
                    : message instanceof AssistantMessage ? "assistant" : null;
            if (role != null) {
                messages.add(new StoredMessage(role, message.getText() == null ? "" : message.getText()));
            }
        }
        return List.copyOf(messages);
    }

    /**
     * 按会话预算裁剪历史：先压到消息上限，再在字符上限内成对丢弃最早的问答。
     *
     * <p>字符上限是软上限：至少保留最新一轮（单轮最多 {@code 2 × MAX_MESSAGE_CHARS}），
     * 即使它本身超过 {@code rag.chat.max-history-chars} 也不丢弃。运行时追加与启动加载
     * 共用同一规则，保证从文件恢复的会话不会超过内存中的既有上限。
     */
    private static void trim(Deque<Message> history, int maxChars) {
        // 不变式：历史以 user 开头、user/assistant 交替；异常来源（旧文件、手工编辑）先规范化
        normalizeHistory(history);
        while (history.size() > MAX_HISTORY_MESSAGES) {
            history.removeFirst();
        }
        // 成对丢弃最早的问答；至少保留当前这一轮，避免把刚生成的回答立刻丢掉
        while (history.size() > 2 && totalChars(history) > maxChars) {
            history.removeFirst();
            history.removeFirst();
        }
        normalizeHistory(history);
    }

    /**
     * 把历史规范化为“以 user 开头、user/assistant 交替、末尾不留半轮”：
     * 丢弃开头的非 user 消息与末尾无回答的 user；同角色相邻时只保留后者。
     *
     * <p>旧版本文件、手工编辑或（修复前的）半轮快照都可能破坏该结构；
     * 部分 OpenAI 兼容端点会直接拒绝 assistant 开头或连续 user 的消息序列。
     *
     * @param history 待规范化的历史（原地修改）
     */
    private static void normalizeHistory(Deque<Message> history) {
        List<Message> normalized = new ArrayList<>(history.size());
        for (Message message : history) {
            boolean user = message instanceof UserMessage;
            if (!user && !(message instanceof AssistantMessage)) {
                continue;
            }
            if (normalized.isEmpty()) {
                if (user) {
                    normalized.add(message);
                }
                continue;
            }
            boolean lastUser = normalized.getLast() instanceof UserMessage;
            if (lastUser == user) {
                // 同角色相邻：保留较新的一条（后一个 user 通常才是有效问题）
                normalized.set(normalized.size() - 1, message);
            } else {
                normalized.add(message);
            }
        }
        if (!normalized.isEmpty() && normalized.getLast() instanceof UserMessage) {
            normalized.removeLast();
        }
        history.clear();
        history.addAll(normalized);
    }

    private static String truncate(String text) {
        if (text == null) {
            return "";
        }
        // 不在代理对中间截断：否则历史里会留下未配对代理，序列化到 Chat API 可能被拒绝
        return TextTruncation.atCodePoint(text, MAX_MESSAGE_CHARS);
    }

    private static int totalChars(Deque<Message> history) {
        int total = 0;
        for (Message message : history) {
            String text = message.getText();
            total += text == null ? 0 : text.length();
        }
        return total;
    }

    /**
     * 解析会话持久化目录 {@code <archive-dir>/.chat}：与归档相同，以真实写入探测可用性，
     * 目录不可用时只告警并降级为仅内存（不影响对话本身）。
     *
     * @param archiveDir 归档目录配置；空白视为未启用归档
     * @return 可写的会话目录，或 {@code null}
     */
    private static Path resolveSessionDirectory(String archiveDir) {
        if (archiveDir == null || archiveDir.isBlank()) {
            return null;
        }
        Path directory = Paths.get(archiveDir).toAbsolutePath().normalize().resolve(SESSION_DIRECTORY);
        Path probe = null;
        try {
            Files.createDirectories(directory);
            // 仅创建目录不代表可写（只读挂载已存在目录），做一次真实写入探测
            probe = Files.createTempFile(directory, ".write-test", ".tmp");
            return directory;
        } catch (IOException e) {
            log.warn("Chat 会话持久化不可用，仅保留内存: {} ({})", directory, e.toString());
            return null;
        } finally {
            if (probe != null) {
                try {
                    Files.deleteIfExists(probe);
                } catch (IOException e) {
                    log.debug("清理 Chat 会话写探测文件失败: {}", probe, e);
                }
            }
        }
    }

    /**
     * 构造时加载一次会话历史：文件缺失时静默跳过，损坏或不可读时只告警并从空开始，
     * 不让持久化文件阻止服务启动。
     *
     * <p>文件按访问顺序（最旧在前）保存；加载时套用与运行时相同的单条截断、
     * 每会话消息/字符上限与全局会话数上限，超出部分只保留最近的。
     */
    private void loadSessions() {
        if (sessionFile == null || !Files.isRegularFile(sessionFile)) {
            return;
        }
        Map<String, List<StoredMessage>> stored;
        try {
            stored = objectMapper.readValue(sessionFile,
                    new TypeReference<LinkedHashMap<String, List<StoredMessage>>>() { });
        } catch (Exception e) {
            log.warn("加载 Chat 会话历史失败，从空历史开始: {} ({})", sessionFile, e.toString());
            return;
        }
        if (stored == null) {
            return;
        }
        List<Map.Entry<String, List<StoredMessage>>> entries = stored.entrySet().stream()
                .filter(entry -> entry.getKey() != null && !entry.getKey().isBlank())
                .filter(entry -> entry.getValue() != null)
                .toList();
        int maxChars = properties.getChat().getMaxHistoryChars();
        for (Map.Entry<String, List<StoredMessage>> entry
                : entries.subList(Math.max(0, entries.size() - MAX_SESSIONS), entries.size())) {
            Deque<Message> history = new ArrayDeque<>();
            for (StoredMessage message : entry.getValue()) {
                Message restored = restore(message);
                if (restored != null) {
                    history.addLast(restored);
                }
            }
            trim(history, maxChars);
            if (!history.isEmpty()) {
                // 按文件顺序 put：LinkedHashMap 为 access-order，最新会话自然落在队尾
                sessions.put(entry.getKey(), history);
                // 快照与 deque 同步填充：否则下一次其他会话落盘会丢掉刚加载的会话
                latestSnapshots.put(entry.getKey(), toStoredMessages(history));
            }
        }
    }

    /**
     * 把持久化的单条消息重建为 Spring AI 消息：只认 user / assistant 两种角色，
     * 未知角色与缺失文本直接跳过。
     */
    private static Message restore(StoredMessage message) {
        if (message == null || message.text() == null) {
            return null;
        }
        String text = truncate(message.text());
        return switch (message.role() == null ? "" : message.role()) {
            case "user" -> new UserMessage(text);
            case "assistant" -> new AssistantMessage(text);
            default -> null;
        };
    }

    /**
     * 保存全部会话：在 sessions 监视器内按 LRU 顺序收集各会话的不可变快照，
     * 锁外写临时文件并原子替换。
     *
     * <p>整个快照 + 写入由 {@link #persistLock} 串行化，避免并发会话的快照乱序落盘；
     * 失败只告警，内存中的历史继续可用。LRU 淘汰是整表重写，下一次保存即反映到文件。
     */
    private void persistSessions() {
        if (sessionFile == null) {
            return;
        }
        synchronized (persistLock) {
            Map<String, List<StoredMessage>> snapshot = snapshotSessions();
            Path temporary = null;
            try {
                temporary = Files.createTempFile(sessionDirectory, "sessions", ".json.tmp");
                objectMapper.writeValue(temporary, snapshot);
                try {
                    Files.move(temporary, sessionFile,
                            StandardCopyOption.REPLACE_EXISTING,
                            StandardCopyOption.ATOMIC_MOVE);
                } catch (AtomicMoveNotSupportedException e) {
                    Files.move(temporary, sessionFile, StandardCopyOption.REPLACE_EXISTING);
                }
                temporary = null;
            } catch (Exception e) {
                log.warn("保存 Chat 会话历史失败（仅内存继续可用）: {} ({})", sessionFile, e.toString());
            } finally {
                if (temporary != null) {
                    try {
                        Files.deleteIfExists(temporary);
                    } catch (IOException e) {
                        log.debug("清理 Chat 会话临时文件失败: {}", temporary, e);
                    }
                }
            }
        }
    }

    /**
     * 复制一份可序列化快照：只保留角色与原始文本。
     *
     * <p>只在 sessions 监视器内读取 LRU 键序与 {@link #latestSnapshots}；各会话快照已在
     * 成对写入的 history 锁内整体替换，因此看不到“有问无答”的半轮，也不会等待其他
     * 会话正在进行的模型调用。
     */
    private Map<String, List<StoredMessage>> snapshotSessions() {
        Map<String, List<StoredMessage>> snapshot = new LinkedHashMap<>();
        synchronized (sessions) {
            for (String sessionId : sessions.keySet()) {
                List<StoredMessage> messages = latestSnapshots.get(sessionId);
                if (messages != null && !messages.isEmpty()) {
                    snapshot.put(sessionId, messages);
                }
            }
        }
        return snapshot;
    }

    /**
     * 持久化的单条会话消息：只保留角色与原始问答文本，加载时重建为 Spring AI 消息。
     */
    record StoredMessage(String role, String text) {
    }
}
