package com.smallrag.ragmcp.web;

import java.time.Duration;

/**
 * 登录被限速：窗口内失败次数过多，需要等待后重试（HTTP 429 + Retry-After）。
 *
 * @author zjk
 */
public class LoginRateLimitedException extends RuntimeException {

    private final long retryAfterSeconds;

    /**
     * @param retryAfter 还需要等待的时长
     */
    public LoginRateLimitedException(Duration retryAfter) {
        super("登录失败次数过多，请 " + Math.max(1, retryAfter.toSeconds()) + " 秒后重试");
        this.retryAfterSeconds = Math.max(1, retryAfter.toSeconds());
    }

    /**
     * @return 建议的重试等待秒数（Retry-After）
     */
    public long retryAfterSeconds() {
        return retryAfterSeconds;
    }
}
