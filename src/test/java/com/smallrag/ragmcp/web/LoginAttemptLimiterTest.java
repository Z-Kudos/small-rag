package com.smallrag.ragmcp.web;

import org.junit.jupiter.api.Test;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 登录失败限速：阈值、窗口过期、成功清零、来源隔离与关闭开关。
 *
 * @author zjk
 */
class LoginAttemptLimiterTest {

    /**
     * 可推进的测试时钟。
     */
    static final class MutableClock extends Clock {

        private Instant instant;

        MutableClock(Instant instant) {
            this.instant = instant;
        }

        void advance(Duration duration) {
            instant = instant.plus(duration);
        }

        @Override
        public ZoneId getZone() {
            return ZoneOffset.UTC;
        }

        @Override
        public Clock withZone(ZoneId zone) {
            return this;
        }

        @Override
        public Instant instant() {
            return instant;
        }
    }

    private final MutableClock clock = new MutableClock(Instant.parse("2026-01-01T00:00:00Z"));

    @Test
    void blocksAfterThresholdUntilWindowPasses() {
        LoginAttemptLimiter limiter = new LoginAttemptLimiter(3, Duration.ofMinutes(10), clock);

        limiter.recordFailure("ip-1");
        limiter.recordFailure("ip-1");
        assertThat(limiter.retryAfter("ip-1")).isEmpty(); // 第 3 次仍允许尝试

        limiter.recordFailure("ip-1");
        assertThat(limiter.retryAfter("ip-1")).isPresent();

        clock.advance(Duration.ofMinutes(11));
        assertThat(limiter.retryAfter("ip-1")).isEmpty();
    }

    @Test
    void successResetsCounter() {
        LoginAttemptLimiter limiter = new LoginAttemptLimiter(2, Duration.ofMinutes(10), clock);
        limiter.recordFailure("ip-1");
        limiter.recordFailure("ip-1");
        assertThat(limiter.retryAfter("ip-1")).isPresent();

        limiter.reset("ip-1");

        assertThat(limiter.retryAfter("ip-1")).isEmpty();
    }

    @Test
    void clientsAreIndependent() {
        LoginAttemptLimiter limiter = new LoginAttemptLimiter(1, Duration.ofMinutes(10), clock);
        limiter.recordFailure("ip-1");

        assertThat(limiter.retryAfter("ip-1")).isPresent();
        assertThat(limiter.retryAfter("ip-2")).isEmpty();
    }

    @Test
    void nonPositiveThresholdDisablesLimiting() {
        LoginAttemptLimiter limiter = new LoginAttemptLimiter(0, Duration.ofMinutes(10), clock);
        limiter.recordFailure("ip-1");
        limiter.recordFailure("ip-1");

        assertThat(limiter.enabled()).isFalse();
        assertThat(limiter.retryAfter("ip-1")).isEmpty();
    }
}
