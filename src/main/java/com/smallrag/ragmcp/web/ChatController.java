package com.smallrag.ragmcp.web;

import com.smallrag.ragmcp.rag.chat.ChatService;
import com.smallrag.ragmcp.rag.chat.ChatUnavailableException;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.http.MediaType;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;
import reactor.core.Disposable;

import java.io.IOException;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Web 对话接口：一次性回答与 SSE 流式回答（WebSocket 见 {@link ChatWebSocketHandler}）。
 *
 * <p>对话是可选功能：未开启时返回 503 与可读提示，而不是 404，前端据此展示
 * “如何开启”的说明。SSE 事件：{@code sources}（命中文档 id）、{@code delta}
 * （增量文本）、{@code done}（会话 id）、{@code error}（错误消息）。
 *
 * @author zjk
 */
@Slf4j
@RestController
@RequestMapping("/api/chat")
public class ChatController {

    /**
     * SSE 连接最长存活时间：一次回答远短于此，超时后释放订阅。
     */
    private static final long SSE_TIMEOUT_MS = 300_000L;

    private final ObjectProvider<ChatService> chatService;
    private final ChatStreamCodec codec;

    /**
     * @param chatService 可选的对话服务（{@code rag.chat.enabled=true} 时才存在）
     * @param codec       SSE/WebSocket 共用的 JSON 编解码与错误收敛
     */
    public ChatController(ObjectProvider<ChatService> chatService, ChatStreamCodec codec) {
        this.chatService = chatService;
        this.codec = codec;
    }

    /**
     * 一次性回答（非流式）。
     *
     * @param request 对话请求
     * @return 回答、会话 id 与来源
     */
    @PostMapping
    public ChatService.ChatResult chat(@RequestBody ChatRequest request) {
        ChatService service = requireService();
        ChatRequest body = requireBody(request);
        return service.chat(body.sessionId(), body.requireMessage(),
                body.topK(), body.tags(), body.category());
    }

    /**
     * SSE 流式回答。
     *
     * @param request 对话请求
     * @return SSE 事件流
     */
    @PostMapping(value = "/stream", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public SseEmitter stream(@RequestBody ChatRequest request) {
        ChatService service = requireService();
        ChatRequest body = requireBody(request);
        ChatService.ChatStream stream = service.stream(body.sessionId(), body.requireMessage(),
                body.topK(), body.tags(), body.category());

        SseEmitter emitter = new SseEmitter(SSE_TIMEOUT_MS);
        AtomicReference<Disposable> subscription = new AtomicReference<>();
        emitter.onCompletion(() -> dispose(subscription));
        emitter.onTimeout(() -> dispose(subscription));
        emitter.onError(error -> dispose(subscription));

        send(emitter, "sources", Map.of("sources", stream.sources()));
        Disposable disposable = stream.deltas().subscribe(
                delta -> send(emitter, "delta", Map.of("text", delta)),
                error -> {
                    send(emitter, "error", Map.of("message", codec.errorMessage(error)));
                    emitter.complete();
                },
                () -> {
                    send(emitter, "done", Map.of("sessionId", stream.sessionId()));
                    emitter.complete();
                });
        subscription.set(disposable);
        if (disposable.isDisposed()) {
            // 同步完成的短流：complete 已触发，无需再持有引用
            subscription.compareAndSet(disposable, null);
        }
        return emitter;
    }

    private static ChatRequest requireBody(ChatRequest request) {
        if (request == null) {
            throw new IllegalArgumentException("请求体不能为空");
        }
        return request;
    }

    private ChatService requireService() {
        ChatService service = chatService.getIfAvailable();
        if (service == null) {
            throw new ChatUnavailableException(
                    "对话功能未启用：设置 CHAT_ENABLED=true 并提供 CHAT_BASE_URL / CHAT_API_KEY / CHAT_MODEL");
        }
        return service;
    }

    /**
     * 发送一个 SSE 事件；连接已断开时终止订阅，避免泄漏模型调用。
     */
    private void send(SseEmitter emitter, String event, Map<String, ?> data) {
        try {
            String json = codec.toJson(data);
            synchronized (emitter) {
                emitter.send(SseEmitter.event().name(event).data(json, MediaType.TEXT_PLAIN));
            }
        } catch (IOException | IllegalStateException e) {
            log.debug("SSE 发送失败，关闭连接: {}", e.toString());
            try {
                emitter.completeWithError(e);
            } catch (IllegalStateException ignored) {
                // 已经结束：无需处理
            }
        }
    }

    private static void dispose(AtomicReference<Disposable> subscription) {
        Disposable disposable = subscription.getAndSet(null);
        if (disposable != null) {
            disposable.dispose();
        }
    }
}
