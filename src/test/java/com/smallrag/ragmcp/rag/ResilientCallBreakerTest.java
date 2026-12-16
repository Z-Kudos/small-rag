package com.smallrag.ragmcp.rag;

import com.smallrag.ragmcp.config.RagProperties;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.function.Supplier;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * 父类 {@link ResilientCallBreaker} 的独立语义：关闭直通与注入工厂的拒绝翻译。
 *
 * <p>检索子类的状态机（打开/半开/慢调用）在 {@link QueryCircuitBreakerTest} 覆盖；
 * 本类只锁定与子类无关的通用行为，避免父类覆盖随子类测试一同消失（F-4-8）。
 *
 * @author zjk
 */
class ResilientCallBreakerTest {

    @Test
    void rejectedCallIsTranslatedByInjectedFactory() {
        ResilientCallBreaker breaker = new ResilientCallBreaker(config(true), "testShared",
                cause -> new QueryUnavailableException("自定义熔断提示", cause), true);

        assertThatThrownBy(() -> breaker.execute(failing())).isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> breaker.execute(failing())).isInstanceOf(IllegalStateException.class);

        assertThatThrownBy(() -> breaker.execute(failing()))
                .isInstanceOf(QueryUnavailableException.class)
                .hasMessageContaining("自定义熔断提示");
    }

    @Test
    void disabledBreakerCallsSupplierDirectly() {
        // 父类层禁用语义（子类 QueryCircuitBreakerTest 的同名用例覆盖 enabled 配置接线）
        ResilientCallBreaker breaker = new ResilientCallBreaker(config(false), "testDisabled",
                cause -> new QueryUnavailableException("不应出现", cause), false);

        assertThat(breaker.execute(() -> "ok")).isEqualTo("ok");
        assertThat(breaker.state()).isEqualTo("DISABLED");
        assertThat(breaker.failureRate()).isEqualTo(-1f);
        assertThat(breaker.isOpen()).isFalse();
        assertThatThrownBy(() -> breaker.execute(failing()))
                .isInstanceOf(IllegalStateException.class);
    }

    private static RagProperties.QueryBreaker config(boolean enabled) {
        RagProperties.QueryBreaker properties = new RagProperties.QueryBreaker();
        properties.setEnabled(enabled);
        properties.setSlidingWindowSize(2);
        properties.setMinimumNumberOfCalls(2);
        properties.setFailureRateThreshold(50f);
        properties.setWaitDurationInOpenState(Duration.ofMinutes(1));
        properties.setSlowCallDurationThreshold(Duration.ofMinutes(1));
        properties.setSlowCallRateThreshold(100f);
        return properties;
    }

    private static Supplier<String> failing() {
        return () -> {
            throw new IllegalStateException("embedding down");
        };
    }
}
