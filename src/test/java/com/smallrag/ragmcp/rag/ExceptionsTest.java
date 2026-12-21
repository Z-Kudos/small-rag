package com.smallrag.ragmcp.rag;

import org.junit.jupiter.api.Test;

import java.time.Duration;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;

/**
 * {@link Exceptions#rootMessage(Throwable)} 的根因提取与成环 cause 链。
 *
 * @author zjk
 */
class ExceptionsTest {

    @Test
    void returnsInnermostMessage() {
        RuntimeException error = new RuntimeException("外层失败", new IllegalStateException("连接超时"));

        assertThat(Exceptions.rootMessage(error)).isEqualTo("连接超时");
    }

    @Test
    void fallsBackToSimpleClassNameWhenMessageIsBlank() {
        RuntimeException error = new RuntimeException(new IllegalStateException());

        assertThat(Exceptions.rootMessage(error)).isEqualTo("IllegalStateException");
        assertThat(Exceptions.rootMessage(new RuntimeException("  "))).isEqualTo("RuntimeException");
    }

    @Test
    void nullReturnsUnknownError() {
        assertThat(Exceptions.rootMessage(null)).isEqualTo("未知错误");
    }

    @Test
    void terminatesOnCyclicCauseChain() {
        RuntimeException first = new RuntimeException("first");
        RuntimeException second = new RuntimeException("second", first);
        first.initCause(second);

        String message = assertTimeoutPreemptively(Duration.ofSeconds(1),
                () -> Exceptions.rootMessage(first));

        assertThat(message).isEqualTo("second");
    }

    @Test
    void redactsMultiAtUserinfoUpToLastAtSign() {
        // 口令本身含 @：userinfo 必须遮盖到 authority 的最后一个 @，
        // 与 OpenAiEndpoint.redacted 的 lastIndexOf('@') 口径一致
        assertThat(Exceptions.redactSecrets("https://user:p@ss@host/v1"))
                .isEqualTo("https://***@host/v1");
    }
}
