package com.smallrag.ragmcp.rag;

import com.smallrag.ragmcp.config.RagProperties;
import org.junit.jupiter.api.Test;

import java.time.Duration;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class QueryCircuitBreakerTest {

    @Test
    void opensAfterFailureThresholdAndFailsFast() {
        QueryCircuitBreaker breaker = new QueryCircuitBreaker(config(true));

        assertThatThrownBy(() -> breaker.execute(failing()))
                .isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> breaker.execute(failing()))
                .isInstanceOf(IllegalStateException.class);

        assertThat(breaker.isOpen()).isTrue();
        assertThat(breaker.state()).isEqualTo("OPEN");
        assertThatThrownBy(() -> breaker.execute(failing()))
                .isInstanceOf(QueryUnavailableException.class)
                .hasMessageContaining("熔断");
    }

    @Test
    void successPassesThrough() {
        QueryCircuitBreaker breaker = new QueryCircuitBreaker(config(true));

        assertThat(breaker.execute(() -> "ok")).isEqualTo("ok");
        assertThat(breaker.isOpen()).isFalse();
        assertThat(breaker.state()).isEqualTo("CLOSED");
    }

    @Test
    void disabledBreakerCallsSupplierDirectly() {
        QueryCircuitBreaker breaker = new QueryCircuitBreaker(config(false));

        assertThat(breaker.execute(() -> "ok")).isEqualTo("ok");
        assertThat(breaker.state()).isEqualTo("DISABLED");
        assertThatThrownBy(() -> breaker.execute(failing()))
                .isInstanceOf(IllegalStateException.class);
    }

    @Test
    void halfOpenSuccessClosesBreakerAfterWait() throws InterruptedException {
        RagProperties.QueryBreaker properties = config(true);
        properties.setWaitDurationInOpenState(Duration.ofMillis(100));
        properties.setPermittedNumberOfCallsInHalfOpenState(1);
        QueryCircuitBreaker breaker = new QueryCircuitBreaker(properties);

        assertThatThrownBy(() -> breaker.execute(failing())).isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> breaker.execute(failing())).isInstanceOf(IllegalStateException.class);
        assertThat(breaker.isOpen()).isTrue();

        // 等待超过 waitDurationInOpenState：自动转入 HALF_OPEN，一次成功探测后关闭
        Thread.sleep(250);

        assertThat(breaker.execute(() -> "ok")).isEqualTo("ok");
        assertThat(breaker.isOpen()).isFalse();
        assertThat(breaker.state()).isEqualTo("CLOSED");
    }

    @Test
    void slowCallsOpenBreaker() {
        RagProperties.QueryBreaker properties = config(true);
        properties.setSlowCallDurationThreshold(Duration.ofMillis(50));
        properties.setSlowCallRateThreshold(100f);
        QueryCircuitBreaker breaker = new QueryCircuitBreaker(properties);

        assertThat(breaker.execute(slow("first"))).isEqualTo("first");
        assertThat(breaker.execute(slow("second"))).isEqualTo("second");

        assertThat(breaker.isOpen()).isTrue();
        assertThatThrownBy(() -> breaker.execute(failing()))
                .isInstanceOf(QueryUnavailableException.class)
                .hasMessageContaining("熔断");
    }

    @Test
    void sharedBreakerTranslatesRejectionWithFactory() {
        ResilientCallBreaker breaker = new ResilientCallBreaker(config(true), "testShared",
                cause -> new QueryUnavailableException("自定义熔断提示", cause), true);

        assertThatThrownBy(() -> breaker.execute(failing())).isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> breaker.execute(failing())).isInstanceOf(IllegalStateException.class);

        assertThatThrownBy(() -> breaker.execute(failing()))
                .isInstanceOf(QueryUnavailableException.class)
                .hasMessageContaining("自定义熔断提示");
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

    private static java.util.function.Supplier<String> failing() {
        return () -> {
            throw new IllegalStateException("embedding down");
        };
    }

    private static java.util.function.Supplier<String> slow(String value) {
        return () -> {
            try {
                Thread.sleep(80);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            return value;
        };
    }
}
