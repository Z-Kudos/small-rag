package com.smallrag.ragmcp.config;

import org.junit.jupiter.api.Test;

import java.time.Duration;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * @author zjk
 */
class RagPropertiesTest {

    @Test
    void apiKeysAreExcludedFromToString() {
        QdrantProperties qdrant = new QdrantProperties();
        qdrant.setApiKey("super-secret");
        assertThat(qdrant.toString()).doesNotContain("super-secret").contains("host=");

        RagProperties properties = new RagProperties();
        properties.getChat().setApiKey("chat-secret");
        assertThat(properties.getChat().toString()).doesNotContain("chat-secret").contains("enabled=");
    }

    @Test
    void recoveryGraceRoundsUpAndSaturatesOnOverflow() {
        RagProperties.Reindex reindex = new RagProperties.Reindex();
        reindex.setRecoveryGraceSeconds(0);

        // 1499ms 的 2 倍是 2.998s：向上取整到 3s，而不是整除的 2s
        assertThat(reindex.effectiveRecoveryGraceSeconds(1_499)).isEqualTo(3);
        // 极大 deadline 不得溢出成负数后退化为 1s
        assertThat(reindex.effectiveRecoveryGraceSeconds(Long.MAX_VALUE))
                .isGreaterThanOrEqualTo(Long.MAX_VALUE / 1000);
    }

    @Test
    void recoveryGraceKeepsConfiguredValueWhenLarger() {
        RagProperties.Reindex reindex = new RagProperties.Reindex();
        reindex.setRecoveryGraceSeconds(120);
        assertThat(reindex.effectiveRecoveryGraceSeconds(1_000)).isEqualTo(120);
    }

    @Test
    void checkIntervalIsClampedToAtLeastOneSecond() {
        RagProperties.Reindex reindex = new RagProperties.Reindex();
        assertThat(reindex.effectiveCheckIntervalSeconds()).isEqualTo(30);

        reindex.setCheckIntervalSeconds(0);
        assertThat(reindex.effectiveCheckIntervalSeconds()).isEqualTo(1);
        reindex.setCheckIntervalSeconds(-5);
        assertThat(reindex.effectiveCheckIntervalSeconds()).isEqualTo(1);
        reindex.setCheckIntervalSeconds(7);
        assertThat(reindex.effectiveCheckIntervalSeconds()).isEqualTo(7);
    }

    @Test
    void queryBreakerEffectiveValuesKeepResilience4jConfigLegal() {
        RagProperties.QueryBreaker breaker = new RagProperties.QueryBreaker();

        // 默认值原样生效
        assertThat(breaker.effectiveSlidingWindowSize()).isEqualTo(20);
        assertThat(breaker.effectiveMinimumNumberOfCalls()).isEqualTo(10);
        assertThat(breaker.effectivePermittedCalls()).isEqualTo(3);

        // 窗口下限 2：Resilience4j 不接受 < 2 的滑动窗口
        breaker.setSlidingWindowSize(0);
        assertThat(breaker.effectiveSlidingWindowSize()).isEqualTo(2);
        breaker.setSlidingWindowSize(-3);
        assertThat(breaker.effectiveSlidingWindowSize()).isEqualTo(2);

        // 最小调用数下限 1，且不得超过窗口（否则 Resilience4j 配置异常）
        breaker.setMinimumNumberOfCalls(0);
        assertThat(breaker.effectiveMinimumNumberOfCalls()).isEqualTo(1);
        breaker.setMinimumNumberOfCalls(-1);
        assertThat(breaker.effectiveMinimumNumberOfCalls()).isEqualTo(1);
        breaker.setSlidingWindowSize(5);
        breaker.setMinimumNumberOfCalls(50);
        assertThat(breaker.effectiveMinimumNumberOfCalls()).isEqualTo(5);
        breaker.setMinimumNumberOfCalls(3);
        assertThat(breaker.effectiveMinimumNumberOfCalls()).isEqualTo(3);

        // 半开探测数下限 1
        breaker.setPermittedNumberOfCallsInHalfOpenState(0);
        assertThat(breaker.effectivePermittedCalls()).isEqualTo(1);
        breaker.setPermittedNumberOfCallsInHalfOpenState(-2);
        assertThat(breaker.effectivePermittedCalls()).isEqualTo(1);
        breaker.setPermittedNumberOfCallsInHalfOpenState(4);
        assertThat(breaker.effectivePermittedCalls()).isEqualTo(4);
    }

    @Test
    void queryBreakerEffectiveThresholdsAndDurationsAreLegal() {
        RagProperties.QueryBreaker breaker = new RagProperties.QueryBreaker();
        assertThat(breaker.effectiveFailureRateThreshold()).isEqualTo(50f);
        assertThat(breaker.effectiveSlowCallRateThreshold()).isEqualTo(100f);
        assertThat(breaker.effectiveWaitDurationInOpenState()).isEqualTo(Duration.ofSeconds(30));
        assertThat(breaker.effectiveSlowCallDurationThreshold()).isEqualTo(Duration.ofSeconds(10));

        // Resilience4j 要求百分比阈值在 1..100：越界钳制而不是让框架抛无字段名的异常
        breaker.setFailureRateThreshold(0f);
        breaker.setSlowCallRateThreshold(-5f);
        assertThat(breaker.effectiveFailureRateThreshold()).isEqualTo(1f);
        assertThat(breaker.effectiveSlowCallRateThreshold()).isEqualTo(1f);
        breaker.setFailureRateThreshold(150f);
        breaker.setSlowCallRateThreshold(101f);
        assertThat(breaker.effectiveFailureRateThreshold()).isEqualTo(100f);
        assertThat(breaker.effectiveSlowCallRateThreshold()).isEqualTo(100f);
        // NaN 参与比较恒为 false，不能原样传给 Resilience4j（属性绑定可解析 "NaN"）
        breaker.setFailureRateThreshold(Float.NaN);
        breaker.setSlowCallRateThreshold(Float.NaN);
        assertThat(breaker.effectiveFailureRateThreshold()).isEqualTo(50f);
        assertThat(breaker.effectiveSlowCallRateThreshold()).isEqualTo(100f);

        // 时长必须为正：null / 0 / 负数回退默认值
        breaker.setWaitDurationInOpenState(null);
        breaker.setSlowCallDurationThreshold(Duration.ZERO);
        assertThat(breaker.effectiveWaitDurationInOpenState()).isEqualTo(Duration.ofSeconds(30));
        assertThat(breaker.effectiveSlowCallDurationThreshold()).isEqualTo(Duration.ofSeconds(10));
        breaker.setWaitDurationInOpenState(Duration.ofSeconds(5));
        breaker.setSlowCallDurationThreshold(Duration.ofMillis(500));
        assertThat(breaker.effectiveWaitDurationInOpenState()).isEqualTo(Duration.ofSeconds(5));
        assertThat(breaker.effectiveSlowCallDurationThreshold()).isEqualTo(Duration.ofMillis(500));
    }

    @Test
    void qdrantValidationMessagesNameTheEnvironmentVariable() {
        QdrantProperties properties = new QdrantProperties();
        properties.setPort(0);
        assertThatThrownBy(properties::validate)
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("QDRANT_PORT");

        properties = new QdrantProperties();
        properties.setInitTimeoutMs(0);
        assertThatThrownBy(properties::validate)
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("QDRANT_INIT_TIMEOUT_MS");

        properties = new QdrantProperties();
        properties.setRequestTimeoutMs(0);
        assertThatThrownBy(properties::validate)
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("QDRANT_REQUEST_TIMEOUT_MS");
    }
}
