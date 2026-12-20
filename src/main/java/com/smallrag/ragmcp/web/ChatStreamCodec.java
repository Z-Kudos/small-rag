package com.smallrag.ragmcp.web;

import com.smallrag.ragmcp.rag.Exceptions;
import org.springframework.stereotype.Component;
import tools.jackson.databind.ObjectMapper;

/**
 * Web 对话通道（SSE / WebSocket）共用的 JSON 编解码与错误收敛。
 *
 * @author zjk
 */
@Component
public class ChatStreamCodec {

    private final ObjectMapper objectMapper;

    /**
     * @param objectMapper JSON 序列化器
     */
    public ChatStreamCodec(ObjectMapper objectMapper) {
        this.objectMapper = objectMapper;
    }

    /**
     * 序列化为 JSON 文本。
     *
     * @param value 任意可序列化值
     * @return JSON 字符串
     */
    public String toJson(Object value) {
        return objectMapper.writeValueAsString(value);
    }

    /**
     * 解析 WebSocket 客户端消息。
     *
     * @param payload JSON 文本
     * @return 对话请求
     * @throws IllegalArgumentException 报文不是合法请求
     */
    public ChatRequest parse(String payload) {
        try {
            ChatRequest request = objectMapper.readValue(payload, ChatRequest.class);
            if (request == null) {
                throw new IllegalArgumentException("请求体不能为空");
            }
            return request;
        } catch (IllegalArgumentException e) {
            throw e;
        } catch (Exception e) {
            throw new IllegalArgumentException("请求体不是合法的对话 JSON: " + e.getMessage());
        }
    }

    /**
     * 异常转可读消息：取根因并脱敏，不把堆栈或密钥发给前端。
     *
     * @param error 异常
     * @return 可读错误消息
     */
    public String errorMessage(Throwable error) {
        String message = Exceptions.redactSecrets(Exceptions.rootMessage(error));
        return message == null || message.isBlank() ? error.getClass().getSimpleName() : message;
    }
}
