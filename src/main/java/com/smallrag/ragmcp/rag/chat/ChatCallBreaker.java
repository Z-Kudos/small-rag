package com.smallrag.ragmcp.rag.chat;

import com.smallrag.ragmcp.config.RagProperties;
import com.smallrag.ragmcp.rag.ResilientCallBreaker;

/**
 * 对话模型调用熔断器：共享 {@link ResilientCallBreaker} 的装配，仅提供对话配置与异常翻译。
 *
 * <p>只包住 {@code chatModel.call}：连续失败或慢调用达到阈值后打开熔断，后续对话请求快速失败，
 * 避免请求线程被慢调用占满；配置关闭时退化为直接调用。熔断打开时抛
 * {@link ChatUnavailableException}。慢调用阈值由 {@code rag.chat.breaker.slow-call-duration-threshold}
 * 单独配置（默认 60s，对话生成天然比检索慢）。
 *
 * @author zjk
 */
public class ChatCallBreaker extends ResilientCallBreaker {

    private static final String NAME = "ragChat";

    /**
     * @param properties 熔断配置（{@code rag.chat.breaker.*}）
     */
    public ChatCallBreaker(RagProperties.QueryBreaker properties) {
        super(properties, NAME,
                cause -> new ChatUnavailableException("对话模型暂时不可用（熔断已打开，请稍后重试）", cause),
                properties.isEnabled());
    }
}
