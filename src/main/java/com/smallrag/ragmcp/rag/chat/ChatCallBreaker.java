package com.smallrag.ragmcp.rag.chat;

import com.smallrag.ragmcp.config.RagProperties;
import com.smallrag.ragmcp.rag.ResilientCallBreaker;

/**
 * 对话模型调用熔断器：共享 {@link ResilientCallBreaker} 的装配，仅提供对话配置与异常翻译。
 *
 * <p>只包住 {@code chatModel.call}：连续失败或慢调用达到阈值后打开熔断，后续对话请求快速失败，
 * 避免请求线程被慢调用占满；配置关闭时退化为直接调用。熔断打开时抛
 * {@link ChatUnavailableException}。慢调用阈值由 {@code rag.chat.breaker.slow-call-duration-threshold}
 * 配置：默认沿用检索熔断器的 10s（{@code RagProperties.QueryBreaker}），
 * 仓库自带的 {@code application.yml} 不再单独覆盖（design §3.5“默认同值”）。
 * 对话生成确实较慢时需显式调大该项，否则长回答可能被记为慢调用。
 *
 * <p>实例由 {@link ChatService} 在构造时创建（可选对话功能不进入 Spring Bean 图）；
 * 继承自 {@link ResilientCallBreaker} 的 {@code isOpen()} / {@code state()} 保留，
 * 与检索熔断器对称，供诊断与测试使用。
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
