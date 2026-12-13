package com.smallrag.ragmcp.config;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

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
}
