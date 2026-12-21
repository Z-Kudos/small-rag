package com.smallrag.ragmcp.web;

import org.springframework.context.annotation.Configuration;
import org.springframework.http.HttpStatus;
import org.springframework.http.server.ServerHttpRequest;
import org.springframework.http.server.ServerHttpResponse;
import org.springframework.http.server.ServletServerHttpRequest;
import org.springframework.web.socket.WebSocketHandler;
import org.springframework.web.socket.config.annotation.EnableWebSocket;
import org.springframework.web.socket.config.annotation.WebSocketConfigurer;
import org.springframework.web.socket.config.annotation.WebSocketHandlerRegistry;
import org.springframework.web.socket.server.HandshakeInterceptor;

import java.util.Map;

/**
 * WebSocket 端点注册：{@code /ws/chat}，握手阶段要求已登录。
 *
 * <p>浏览器 WebSocket 无法自定义请求头，因此复用登录会话 Cookie：
 * 握手请求经过安全过滤器链后，{@code getUserPrincipal()} 即当前
 * {@code Authentication}；未登录直接 401 拒绝握手。
 *
 * @author zjk
 */
@Configuration(proxyBeanMethods = false)
@EnableWebSocket
public class ChatWebSocketConfig implements WebSocketConfigurer {

    private final ChatWebSocketHandler handler;

    /**
     * @param handler 流式对话处理器
     */
    public ChatWebSocketConfig(ChatWebSocketHandler handler) {
        this.handler = handler;
    }

    @Override
    public void registerWebSocketHandlers(WebSocketHandlerRegistry registry) {
        // 默认只允许同源握手（不配置 allowedOrigins 即 Same Origin）
        registry.addHandler(handler, "/ws/chat")
                .addInterceptors(new LoginRequiredHandshakeInterceptor());
    }

    /**
     * 握手登录校验：只放行已认证的会话。
     */
    static final class LoginRequiredHandshakeInterceptor implements HandshakeInterceptor {

        @Override
        public boolean beforeHandshake(ServerHttpRequest request, ServerHttpResponse response,
                WebSocketHandler wsHandler, Map<String, Object> attributes) {
            if (request instanceof ServletServerHttpRequest servlet
                    && servlet.getServletRequest().getUserPrincipal() != null) {
                return true;
            }
            response.setStatusCode(HttpStatus.UNAUTHORIZED);
            return false;
        }

        @Override
        public void afterHandshake(ServerHttpRequest request, ServerHttpResponse response,
                WebSocketHandler wsHandler, Exception exception) {
            // 无需清理
        }
    }
}
