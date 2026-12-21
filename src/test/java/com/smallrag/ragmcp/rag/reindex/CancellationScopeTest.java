package com.smallrag.ragmcp.rag.reindex;

import okhttp3.Call;
import okhttp3.Interceptor;
import okhttp3.Request;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * @author zjk
 */
class CancellationScopeTest {

    private static final Request REQUEST = new Request.Builder()
            .url("http://localhost:11434/v1/embeddings")
            .build();

    @Test
    void cancelsInFlightCall() throws Exception {
        Call call = mock(Call.class);
        Interceptor.Chain chain = mock(Interceptor.Chain.class);
        when(chain.call()).thenReturn(call);
        when(chain.request()).thenReturn(REQUEST);

        CountDownLatch proceedEntered = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        when(chain.proceed(any())).thenAnswer(invocation -> {
            proceedEntered.countDown();
            release.await(5, TimeUnit.SECONDS);
            return null;
        });

        AtomicReference<CancellationScope> scopeRef = new AtomicReference<>();
        CountDownLatch ready = new CountDownLatch(1);
        ExecutorService executor = Executors.newSingleThreadExecutor();
        try {
            Future<?> future = executor.submit(() -> {
                // 作用域绑定在线程上，因此必须在发起调用的同一线程 open
                try (CancellationScope scope = CancellationScope.open()) {
                    scopeRef.set(scope);
                    ready.countDown();
                    CancellationScope.interceptor().intercept(chain);
                } catch (IOException e) {
                    throw new UncheckedIOException(e);
                }
            });

            assertThat(ready.await(5, TimeUnit.SECONDS)).isTrue();
            assertThat(proceedEntered.await(5, TimeUnit.SECONDS)).isTrue();

            scopeRef.get().cancel();

            verify(call).cancel();
            release.countDown();
            future.get(5, TimeUnit.SECONDS);
        } finally {
            release.countDown();
            executor.shutdownNow();
        }
    }

    @Test
    void refusesToProceedAfterCancelled() throws Exception {
        Interceptor.Chain chain = mock(Interceptor.Chain.class);
        when(chain.request()).thenReturn(REQUEST);

        try (CancellationScope scope = CancellationScope.open()) {
            scope.cancel();

            assertThatThrownBy(() -> CancellationScope.interceptor().intercept(chain))
                    .isInstanceOf(IOException.class)
                    .hasMessageContaining("撤销");
            verify(chain, never()).proceed(any());
        }
    }

    @Test
    void passesThroughWithoutScope() throws Exception {
        Interceptor.Chain chain = mock(Interceptor.Chain.class);
        when(chain.request()).thenReturn(REQUEST);

        CancellationScope.interceptor().intercept(chain);

        verify(chain).proceed(REQUEST);
    }

    @Test
    void closeClearsThreadLocalBinding() throws Exception {
        CancellationScope.open().close();
        Interceptor.Chain chain = mock(Interceptor.Chain.class);
        when(chain.request()).thenReturn(REQUEST);

        // 关闭后线程不得再绑定该作用域：普通调用应直接放行
        CancellationScope.interceptor().intercept(chain);

        verify(chain).proceed(REQUEST);
    }

    @Test
    void outOfOrderCloseDoesNotLeaveThreadBoundToClosedScope() throws Exception {
        CancellationScope outer = CancellationScope.open();
        CancellationScope inner = CancellationScope.open();
        // 乱序关闭：外层先关，内层随后关时必须跳过已关闭的外层并清理绑定
        outer.close();
        inner.close();

        Interceptor.Chain chain = mock(Interceptor.Chain.class);
        when(chain.request()).thenReturn(REQUEST);
        CancellationScope.interceptor().intercept(chain);

        verify(chain).proceed(REQUEST);
    }

    @Test
    void nestedOpenCancelsPreviousScope() {
        CancellationScope outer = CancellationScope.open();
        try {
            CancellationScope inner = CancellationScope.open();
            try {
                // 同线程嵌套 open 必须先取消旧作用域，避免旧作用域的在途调用失管
                assertThat(outer.isCancelled()).isTrue();
            } finally {
                inner.close();
            }
        } finally {
            outer.close();
        }
    }

    @Test
    void nestedCloseRestoresOuterScopeBinding() throws Exception {
        Interceptor.Chain chain = mock(Interceptor.Chain.class);
        when(chain.request()).thenReturn(REQUEST);
        try (CancellationScope outer = CancellationScope.open()) {
            try (CancellationScope inner = CancellationScope.open()) {
                assertThat(inner.isCancelled()).isFalse();
            }
            // 内层 close 后必须恢复外层绑定：外层已被取消，拦截器应拒绝新调用，
            // 而不是因绑定丢失“无作用域直接放行”
            assertThatThrownBy(() -> CancellationScope.interceptor().intercept(chain))
                    .isInstanceOf(IOException.class)
                    .hasMessageContaining("撤销");
            verify(chain, never()).proceed(any());
        }
    }
}
