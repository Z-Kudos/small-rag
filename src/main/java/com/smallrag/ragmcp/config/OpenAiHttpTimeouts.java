package com.smallrag.ragmcp.config;

import com.openai.core.Timeout;

import java.time.Duration;

/**
 * Chat 与 Embedding 共用的 OpenAI SDK HTTP 超时构造。
 *
 * <p>两个客户端各用自己的配置值，但超时形状必须一致：connect/read 各自不低于
 * 1 秒，write 跟随 read，request 为 read + connect（覆盖“连接后读满”的最坏情况）。
 *
 * @author zjk
 */
final class OpenAiHttpTimeouts {

    /** 0 / 负数只会让请求立刻超时，不是有意义的配置。 */
    private static final long MIN_TIMEOUT_MS = 1_000L;

    private OpenAiHttpTimeouts() {
    }

    /**
     * @param connectMs 连接超时（毫秒），低于 1 秒按下限处理
     * @param readMs    读超时（毫秒），同时用于 read/write，低于 1 秒按下限处理
     * @return connect/read/write/request 四段超时
     */
    static Timeout of(long connectMs, long readMs) {
        Duration connect = Duration.ofMillis(Math.max(MIN_TIMEOUT_MS, connectMs));
        Duration read = Duration.ofMillis(Math.max(MIN_TIMEOUT_MS, readMs));
        return Timeout.builder()
                .connect(connect)
                .read(read)
                .write(read)
                .request(read.plus(connect))
                .build();
    }
}
