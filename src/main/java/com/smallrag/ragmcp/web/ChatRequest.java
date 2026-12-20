package com.smallrag.ragmcp.web;

import java.util.List;

/**
 * Web 对话请求体（REST / SSE / WebSocket 共用）。
 *
 * @param message   用户问题，必填
 * @param sessionId 会话 id；为空时服务端生成
 * @param topK      检索片段数量；为空用默认值
 * @param tags      标签过滤（命中任一）
 * @param category  分类过滤（单值）
 * @author zjk
 */
public record ChatRequest(String message, String sessionId, Integer topK, List<String> tags, String category) {

    /**
     * 校验并返回问题文本。
     *
     * @return 非空白问题
     */
    public String requireMessage() {
        if (message == null || message.isBlank()) {
            throw new IllegalArgumentException("message 不能为空");
        }
        return message;
    }
}
