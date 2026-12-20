package com.smallrag.ragmcp.web;

import com.smallrag.ragmcp.rag.chat.ChatService;
import com.smallrag.ragmcp.rag.chat.ChatUnavailableException;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Component;
import org.springframework.web.socket.CloseStatus;
import org.springframework.web.socket.TextMessage;
import org.springframework.web.socket.WebSocketSession;
import org.springframework.web.socket.handler.TextWebSocketHandler;
import reactor.core.Disposable;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * WebSocket 流式对话：客户端发一条 {@link ChatRequest} JSON，服务端依次推送
 * {@code sources} / {@code delta} / {@code done} 或 {@code error} JSON 帧。
 *
 * <p>登录由握手拦截器校验（见 {@link ChatWebSocketConfig}）。同一连接同时只保留一个
 * 在途流：新请求先取消旧流；连接关闭时取消在途流，避免泄漏模型调用。
 * 发送端按会话加锁，因为流式回调可能来自不同线程。
 *
 * @author zjk
 */
@Slf4j
@Component
public class ChatWebSocketHandler extends TextWebSocketHandler {

    private final ObjectProvider<ChatService> chatService;
    private final ChatStreamCodec codec;

    /**
     * 连接 id → 在途流订阅。
     */
    private final Map<String, Disposable> subscriptions = new ConcurrentHashMap<>();

    /**
     * @param chatService 可选的对话服务
     * @param codec       JSON 编解码与错误收敛
     */
    public ChatWebSocketHandler(ObjectProvider<ChatService> chatService, ChatStreamCodec codec) {
        this.chatService = chatService;
        this.codec = codec;
    }

    @Override
    protected void handleTextMessage(WebSocketSession session, TextMessage message) {
        ChatService service = chatService.getIfAvailable();
        if (service == null) {
            send(session, Map.of("type", "error", "message",
                    "对话功能未启用：设置 CHAT_ENABLED=true 并提供 CHAT_BASE_URL / CHAT_API_KEY / CHAT_MODEL"));
            return;
        }
        ChatRequest request;
        try {
            request = codec.parse(message.getPayload());
            request.requireMessage();
        } catch (IllegalArgumentException e) {
            send(session, Map.of("type", "error", "message", e.getMessage()));
            return;
        }

        Disposable previous = subscriptions.remove(session.getId());
        if (previous != null) {
            previous.dispose();
        }

        ChatService.ChatStream stream;
        try {
            stream = service.stream(request.sessionId(), request.message(), request.topK(),
                    request.tags(), request.category());
        } catch (ChatUnavailableException | IllegalArgumentException | IllegalStateException e) {
            send(session, Map.of("type", "error", "message", codec.errorMessage(e)));
            return;
        }

        send(session, Map.of("type", "sources", "sources", stream.sources()));
        Disposable subscription = stream.deltas().subscribe(
                delta -> send(session, Map.of("type", "delta", "text", delta)),
                error -> send(session, Map.of("type", "error", "message", codec.errorMessage(error))),
                () -> send(session, Map.of("type", "done", "sessionId", stream.sessionId())));
        subscriptions.put(session.getId(), subscription);
        if (subscription.isDisposed()) {
            subscriptions.remove(session.getId(), subscription);
        }
    }

    @Override
    public void afterConnectionClosed(WebSocketSession session, CloseStatus status) {
        Disposable subscription = subscriptions.remove(session.getId());
        if (subscription != null) {
            subscription.dispose();
        }
    }

    private void send(WebSocketSession session, Map<String, ?> payload) {
        if (!session.isOpen()) {
            return;
        }
        String json = codec.toJson(payload);
        // WebSocketSession 不是线程安全的：流式回调可能来自多个线程
        synchronized (session) {
            try {
                if (session.isOpen()) {
                    session.sendMessage(new TextMessage(json));
                }
            } catch (Exception e) {
                log.debug("WebSocket 发送失败: {}", e.toString());
            }
        }
    }
}
