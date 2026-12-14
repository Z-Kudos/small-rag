package com.smallrag.ragmcp.rag;

import com.smallrag.ragmcp.config.RagProperties;
import io.github.resilience4j.circuitbreaker.CallNotPermittedException;
import io.github.resilience4j.circuitbreaker.CircuitBreaker;
import io.github.resilience4j.circuitbreaker.CircuitBreakerConfig;
import lombok.extern.slf4j.Slf4j;

import java.util.function.Function;
import java.util.function.Supplier;

/**
 * 通用 Resilience4j 熔断器封装：检索与对话共用同一套配置装配、直通与诊断语义。
 *
 * <p>滑动窗口内的失败率或慢调用率达到阈值后打开熔断，后续调用快速失败，避免请求线程被慢调用占满。
 * 被拒绝的调用由构造时注入的工厂翻译成调用方的领域异常（检索
 * {@link QueryUnavailableException}、对话 {@code ChatUnavailableException}），熔断本身不感知业务。
 * 配置关闭时退化为直接调用，保持单机部署的简单行为。
 *
 * @author zjk
 */
@Slf4j
public class ResilientCallBreaker {

    private final boolean enabled;
    private final CircuitBreaker breaker;
    private final Function<CallNotPermittedException, RuntimeException> onRejected;

    /**
     * @param properties 熔断配置（{@code rag.query-breaker.*} 或 {@code rag.chat.breaker.*}）
     * @param name       Resilience4j 熔断器名称（同时用于状态变化日志）
     * @param onRejected 熔断打开时的异常翻译工厂
     * @param enabled    是否启用熔断；关闭时直接调用
     */
    public ResilientCallBreaker(RagProperties.QueryBreaker properties, String name,
                                Function<CallNotPermittedException, RuntimeException> onRejected,
                                boolean enabled) {
        this.enabled = enabled;
        this.onRejected = onRejected;
        if (!enabled) {
            this.breaker = null;
            return;
        }
        CircuitBreakerConfig config = CircuitBreakerConfig.custom()
                .slidingWindowSize(properties.effectiveSlidingWindowSize())
                .minimumNumberOfCalls(properties.effectiveMinimumNumberOfCalls())
                .failureRateThreshold(properties.effectiveFailureRateThreshold())
                .waitDurationInOpenState(properties.effectiveWaitDurationInOpenState())
                .permittedNumberOfCallsInHalfOpenState(properties.effectivePermittedCalls())
                .slowCallDurationThreshold(properties.effectiveSlowCallDurationThreshold())
                .slowCallRateThreshold(properties.effectiveSlowCallRateThreshold())
                .automaticTransitionFromOpenToHalfOpenEnabled(true)
                .build();
        this.breaker = CircuitBreaker.of(name, config);
        breaker.getEventPublisher().onStateTransition(event -> log.warn(
                "熔断状态变化[{}]: {} -> {}, 失败率={}%",
                name,
                event.getStateTransition().getFromState(),
                event.getStateTransition().getToState(),
                breaker.getMetrics().getFailureRate()));
    }

    /**
     * 执行一次受保护的调用。
     *
     * @param supplier 调用逻辑
     * @param <T>      返回类型
     * @return 调用结果
     * @throws RuntimeException 熔断已打开时由 {@code onRejected} 翻译出的领域异常
     */
    public <T> T execute(Supplier<T> supplier) {
        if (!enabled || breaker == null) {
            return supplier.get();
        }
        try {
            return breaker.executeSupplier(supplier);
        } catch (CallNotPermittedException e) {
            throw onRejected.apply(e);
        }
    }

    /**
     * @return 熔断是否打开（诊断用）
     */
    public boolean isOpen() {
        return breaker != null && breaker.getState() == CircuitBreaker.State.OPEN;
    }

    /**
     * @return 当前失败率百分比；无统计数据或未启用时为 -1
     */
    public float failureRate() {
        if (breaker == null) {
            return -1f;
        }
        return breaker.getMetrics().getFailureRate();
    }

    /**
     * @return 当前熔断状态；未启用时为 {@code DISABLED}
     */
    public String state() {
        return breaker == null ? "DISABLED" : breaker.getState().name();
    }
}
