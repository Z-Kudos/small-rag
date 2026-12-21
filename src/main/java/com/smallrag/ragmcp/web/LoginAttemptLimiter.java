package com.smallrag.ragmcp.web;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;

/**
 * 登录失败限速：按客户端地址维护滑动窗口，连续失败超过阈值后暂时拒绝登录。
 *
 * <p>单用户系统没有账户锁定（会把唯一用户锁在门外），而是对来源地址限速：
 * 超过阈值返回 429 + Retry-After，窗口内成功登录立即清零。
 * 反向代理后所有请求共享代理地址（等于全局限速），需要按真实地址限速时配置
 * {@code server.forward-headers-strategy}。
 *
 * <p>内存实现、单实例即可：进程重启后计数清零。条目数有上限，避免伪造地址撑爆内存。
 *
 * @author zjk
 */
public class LoginAttemptLimiter {

    /**
     * 最多跟踪的来源数；超出后淘汰最久未访问的条目。
     */
    static final int MAX_TRACKED_CLIENTS = 1_000;

    private final int maxFailures;
    private final Duration window;

    /**
     * access-order：超上限时淘汰最久未访问的来源。
     */
    private final Map<String, Deque<Instant>> failures = new LinkedHashMap<>(16, 0.75f, true);

    private final Clock clock;

    /**
     * @param maxFailures 窗口内允许的失败次数；{@code <= 0} 关闭限速
     * @param window      滑动窗口长度
     */
    public LoginAttemptLimiter(int maxFailures, Duration window) {
        this(maxFailures, window, Clock.systemUTC());
    }

    /**
     * 可注入时钟的构造器（测试）。
     *
     * @param maxFailures 失败阈值
     * @param window      窗口
     * @param clock       时钟
     */
    LoginAttemptLimiter(int maxFailures, Duration window, Clock clock) {
        this.maxFailures = maxFailures;
        this.window = window;
        this.clock = clock;
    }

    /**
     * @return 是否启用限速
     */
    public boolean enabled() {
        return maxFailures > 0;
    }

    /**
     * 检查来源是否已被限速。
     *
     * @param client 客户端地址
     * @return 需要等待的时长（空表示允许尝试）
     */
    public synchronized Optional<Duration> retryAfter(String client) {
        if (!enabled()) {
            return Optional.empty();
        }
        Deque<Instant> attempts = failures.get(client);
        if (attempts == null) {
            return Optional.empty();
        }
        prune(attempts);
        if (attempts.isEmpty()) {
            failures.remove(client);
            return Optional.empty();
        }
        if (attempts.size() < maxFailures) {
            return Optional.empty();
        }
        Instant retryAt = attempts.peekFirst().plus(window);
        Duration remaining = Duration.between(clock.instant(), retryAt);
        return remaining.isNegative() || remaining.isZero() ? Optional.empty() : Optional.of(remaining);
    }

    /**
     * 记录一次失败。
     *
     * @param client 客户端地址
     */
    public synchronized void recordFailure(String client) {
        if (!enabled()) {
            return;
        }
        Deque<Instant> attempts = failures.computeIfAbsent(client, key -> new ArrayDeque<>());
        prune(attempts);
        attempts.addLast(clock.instant());
        while (failures.size() > MAX_TRACKED_CLIENTS) {
            failures.remove(failures.keySet().iterator().next());
        }
    }

    /**
     * 登录成功后清零。
     *
     * @param client 客户端地址
     */
    public synchronized void reset(String client) {
        failures.remove(client);
    }

    private void prune(Deque<Instant> attempts) {
        Instant threshold = clock.instant().minus(window);
        while (!attempts.isEmpty() && attempts.peekFirst().isBefore(threshold)) {
            attempts.removeFirst();
        }
    }
}
