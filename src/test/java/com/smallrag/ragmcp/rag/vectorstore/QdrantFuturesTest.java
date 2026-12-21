package com.smallrag.ragmcp.rag.vectorstore;

import com.google.common.util.concurrent.SettableFuture;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * {@link QdrantFutures#await} 的取消纪律（F-8-3）：超时与中断两种放弃等待都必须取消底层调用。
 *
 * @author zjk
 */
class QdrantFuturesTest {

    @Test
    void awaitCancelsFutureOnTimeout() {
        SettableFuture<String> pending = SettableFuture.create();

        assertThatThrownBy(() -> QdrantFutures.await(pending, 1))
                .isInstanceOf(java.util.concurrent.TimeoutException.class);
        assertThat(pending).isCancelled();
    }

    @Test
    void awaitCancelsFutureOnInterruptAndRestoresFlag() {
        SettableFuture<String> pending = SettableFuture.create();
        Thread.currentThread().interrupt();
        try {
            assertThatThrownBy(() -> QdrantFutures.await(pending, 5_000))
                    .isInstanceOf(InterruptedException.class);
            // 中断放弃等待同样必须取消在途调用，并恢复中断标志交给上层
            assertThat(pending).isCancelled();
            assertThat(Thread.currentThread().isInterrupted()).isTrue();
        } finally {
            Thread.interrupted();
        }
    }
}
