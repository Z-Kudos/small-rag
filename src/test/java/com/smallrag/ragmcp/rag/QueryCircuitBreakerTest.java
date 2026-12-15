package com.smallrag.ragmcp.rag;

import com.smallrag.ragmcp.config.RagProperties;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.function.Supplier;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * {@link QueryCircuitBreaker} 的打开/半开/关闭状态迁移与诊断指标。
 *
 * @author zjk
 */
class QueryCircuitBreakerTest {

    @Test
    void opensAfterFailureThresholdAndFailsFast() {
        QueryCircuitBreaker breaker = new QueryCircuitBreaker(config(true));

        assertThat(breaker.failureRate()).isEqualTo(-1f);
        assertThatThrownBy(() -> breaker.execute(failing()))
                .isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> breaker.execute(failing()))
                .isInstanceOf(IllegalStateException.class);

        assertThat(breaker.isOpen()).isTrue();
        assertThat(breaker.state()).isEqualTo("OPEN");
        // 滑动窗口 2 次调用全部失败：失败率 100%
        assertThat(breaker.failureRate()).isEqualTo(100f);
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
        assertThat(breaker.failureRate()).isEqualTo(-1f);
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

        // 等待超过 waitDurationInOpenState：自动转入 HALF_OPEN，一次成功探测后关闭。
        // 轮询状态而不是固定 sleep，CI 高负载下不会因睡不够而假失败。
        awaitState(breaker, "HALF_OPEN");

        assertThat(breaker.execute(() -> "ok")).isEqualTo("ok");
        assertThat(breaker.isOpen()).isFalse();
        assertThat(breaker.state()).isEqualTo("CLOSED");
    }

    @Test
    void halfOpenFailureReopensBreaker() throws InterruptedException {
        RagProperties.QueryBreaker properties = config(true);
        // 1s 窗口：从 HALF_OPEN 到断言之间不会自动再次转入 HALF_OPEN（100ms 时 CI 停顿会让断言假失败）
        properties.setWaitDurationInOpenState(Duration.ofSeconds(1));
        properties.setPermittedNumberOfCallsInHalfOpenState(1);
        QueryCircuitBreaker breaker = new QueryCircuitBreaker(properties);

        assertThatThrownBy(() -> breaker.execute(failing())).isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> breaker.execute(failing())).isInstanceOf(IllegalStateException.class);
        awaitState(breaker, "HALF_OPEN");

        // 半开探测失败：必须重新打开，而不是回到 CLOSED 或停留在 HALF_OPEN
        assertThatThrownBy(() -> breaker.execute(failing())).isInstanceOf(IllegalStateException.class);

        assertThat(breaker.state()).isEqualTo("OPEN");
        // 拒绝行为已由 opensAfterFailureThresholdAndFailsFast 覆盖，这里不再在 1s 窗口边缘追加调用
    }

    @Test
    void slowCallsOpenBreaker() {
        RagProperties.QueryBreaker properties = config(true);
        // 阈值 10ms、实际耗时 100ms：留足余量，避免高负载 CI 上“不够慢”导致抖动
        properties.setSlowCallDurationThreshold(Duration.ofMillis(10));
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
    void sharedBreakerParentClassTranslatesRejectionWithFactory() {
        // 该用例验证父类 ResilientCallBreaker 的工厂翻译，不涉及 QueryCircuitBreaker 的状态机
        ResilientCallBreaker breaker = new ResilientCallBreaker(config(true), "testShared",
                cause -> new QueryUnavailableException("自定义熔断提示", cause), true);

        assertThatThrownBy(() -> breaker.execute(failing())).isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> breaker.execute(failing())).isInstanceOf(IllegalStateException.class);

        assertThatThrownBy(() -> breaker.execute(failing()))
                .isInstanceOf(QueryUnavailableException.class)
                .hasMessageContaining("自定义熔断提示");
    }

    /** 轮询等待熔断进入目标状态：固定 sleep 在高负载 CI 上可能睡不够。 */
    private static void awaitState(QueryCircuitBreaker breaker, String expected) throws InterruptedException {
        long deadline = System.nanoTime() + Duration.ofSeconds(5).toNanos();
        while (System.nanoTime() < deadline) {
            if (expected.equals(breaker.state())) {
                return;
            }
            Thread.sleep(10);
        }
        assertThat(breaker.state()).as("等待熔断状态 %s 超时", expected).isEqualTo(expected);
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

    private static Supplier<String> slow(String value) {
        return () -> {
            try {
                Thread.sleep(100);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            return value;
        };
    }
}
