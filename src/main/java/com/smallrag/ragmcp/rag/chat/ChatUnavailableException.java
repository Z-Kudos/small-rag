package com.smallrag.ragmcp.rag.chat;

/**
 * 对话模型熔断打开时抛出，调用方应返回可读提示而不是重试。
 *
 * @author zjk
 */
public class ChatUnavailableException extends RuntimeException {

    /**
     * @param message 提示信息
     * @param cause   原因
     */
    public ChatUnavailableException(String message, Throwable cause) {
        super(message, cause);
    }

    /**
     * @param message 提示信息
     */
    public ChatUnavailableException(String message) {
        super(message);
    }
}
