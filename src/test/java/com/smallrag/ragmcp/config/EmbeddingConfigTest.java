package com.smallrag.ragmcp.config;

import com.openai.core.Timeout;
import com.smallrag.ragmcp.rag.reindex.CancellationScope;
import okhttp3.Call;
import okhttp3.Interceptor;
import okhttp3.Request;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.ai.openai.http.okhttp.SpringAiOpenAiHttpClient;
import org.springframework.core.env.Environment;

import java.time.Duration;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/**
 * @author zjk
 */
class EmbeddingConfigTest {

    @Test
    void appliesConfiguredTimeoutsToHttpClient() {
        RagProperties properties = new RagProperties();
        properties.getEmbedding().setConnectTimeoutMs(2_000);
        properties.getEmbedding().setReadTimeoutMs(3_000);

        SpringAiOpenAiHttpClient.Builder builder = mock(SpringAiOpenAiHttpClient.Builder.class);
        when(builder.timeout(any(Timeout.class))).thenReturn(builder);
        when(builder.interceptor(any(Interceptor.class))).thenReturn(builder);

        Environment environment = mock(Environment.class);
        when(environment.getProperty("spring.ai.openai.base-url")).thenReturn("https://api.openai.com/v1");
        new EmbeddingConfig().embeddingHttpTimeoutCustomizer(properties, environment).customize(builder);

        ArgumentCaptor<Timeout> captor = ArgumentCaptor.forClass(Timeout.class);
        verify(builder).timeout(captor.capture());
        Timeout timeout = captor.getValue();
        assertThat(timeout.connect()).isEqualTo(Duration.ofSeconds(2));
        assertThat(timeout.read()).isEqualTo(Duration.ofSeconds(3));
        assertThat(timeout.write()).isEqualTo(Duration.ofSeconds(3));
        assertThat(timeout.request()).isEqualTo(Duration.ofSeconds(5));

        // 任务级主动取消：拦截器必须注册到同一个 HTTP 客户端
        verify(builder).interceptor(any(Interceptor.class));
    }

    @Test
    void timeoutsAreClampedToAtLeastOneSecond() {
        RagProperties properties = new RagProperties();
        properties.getEmbedding().setConnectTimeoutMs(500);
        properties.getEmbedding().setReadTimeoutMs(500);

        SpringAiOpenAiHttpClient.Builder builder = mock(SpringAiOpenAiHttpClient.Builder.class);
        when(builder.timeout(any(Timeout.class))).thenReturn(builder);
        when(builder.interceptor(any(Interceptor.class))).thenReturn(builder);
        Environment environment = mock(Environment.class);
        when(environment.getProperty("spring.ai.openai.base-url")).thenReturn("https://api.openai.com/v1");

        new EmbeddingConfig().embeddingHttpTimeoutCustomizer(properties, environment).customize(builder);

        ArgumentCaptor<Timeout> captor = ArgumentCaptor.forClass(Timeout.class);
        verify(builder).timeout(captor.capture());
        Timeout timeout = captor.getValue();
        assertThat(timeout.connect()).isEqualTo(Duration.ofSeconds(1));
        assertThat(timeout.read()).isEqualTo(Duration.ofSeconds(1));
        assertThat(timeout.request()).isEqualTo(Duration.ofSeconds(2));
    }

    @Test
    void registeredInterceptorCancelsInFlightCallOnlyInsideScope() throws Exception {
        SpringAiOpenAiHttpClient.Builder builder = mock(SpringAiOpenAiHttpClient.Builder.class);
        when(builder.timeout(any(Timeout.class))).thenReturn(builder);
        when(builder.interceptor(any(Interceptor.class))).thenReturn(builder);
        Environment environment = mock(Environment.class);
        when(environment.getProperty("spring.ai.openai.base-url")).thenReturn("https://api.openai.com/v1");
        new EmbeddingConfig().embeddingHttpTimeoutCustomizer(new RagProperties(), environment).customize(builder);

        ArgumentCaptor<Interceptor> captor = ArgumentCaptor.forClass(Interceptor.class);
        verify(builder).interceptor(captor.capture());
        Interceptor interceptor = captor.getValue();
        Request request = new Request.Builder().url("http://localhost/v1/embeddings").build();

        // 有作用域：在途调用被登记，cancel 时真正取消
        Interceptor.Chain chain = mock(Interceptor.Chain.class);
        Call call = mock(Call.class);
        when(chain.call()).thenReturn(call);
        when(chain.request()).thenReturn(request);
        CancellationScope scope = CancellationScope.open();
        try {
            doAnswer(invocation -> {
                // proceed 期间调用仍登记在作用域内
                scope.cancel();
                return null;
            }).when(chain).proceed(request);
            interceptor.intercept(chain);
        } finally {
            scope.close();
        }
        verify(call).cancel();

        // 无作用域：直接放行，不碰 Call
        Interceptor.Chain plainChain = mock(Interceptor.Chain.class);
        Call plainCall = mock(Call.class);
        when(plainChain.call()).thenReturn(plainCall);
        when(plainChain.request()).thenReturn(request);
        when(plainChain.proceed(request)).thenReturn(null);
        interceptor.intercept(plainChain);
        verify(plainChain).proceed(request);
        verifyNoInteractions(plainCall);
    }

    @Test
    void baseUrlContainingV1Passes() {
        EmbeddingConfig.checkBaseUrl("https://api.openai.com/v1");
        EmbeddingConfig.checkBaseUrl("http://localhost:11434/v1");
        EmbeddingConfig.checkBaseUrl("http://localhost:11434/v1/");
        EmbeddingConfig.checkBaseUrl("http://localhost:11434/proxy/v1");
        // URI.getHost() 对含下划线的 Docker Compose 服务名为 null，但路径仍可解析
        EmbeddingConfig.checkBaseUrl("http://embedding_service:11434/v1");
    }

    @Test
    void nonUrlValuesAreRejected() {
        assertThatThrownBy(() -> EmbeddingConfig.checkBaseUrl("not-a-url"))
                .isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> EmbeddingConfig.checkBaseUrl("embedding_service:11434/v1"))
                .isInstanceOf(IllegalStateException.class);
    }

    @Test
    void baseUrlWithV1AsSubstringIsRejected() {
        // 路径段判定：/v10、/v1beta 不是 /v1
        assertThatThrownBy(() -> EmbeddingConfig.checkBaseUrl("http://localhost:11434/v10"))
                .isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> EmbeddingConfig.checkBaseUrl("http://localhost:11434/v1beta"))
                .isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> EmbeddingConfig.checkBaseUrl("http://localhost:11434 /v1"))
                .isInstanceOf(IllegalStateException.class);
    }

    @Test
    void baseUrlWithoutV1IsRejected() {
        assertThatThrownBy(
                () -> EmbeddingConfig.checkBaseUrl("http://localhost:11434"))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("/v1");
    }

    @Test
    void blankBaseUrlIsRejected() {
        assertThatThrownBy(() -> EmbeddingConfig.checkBaseUrl(null))
                .isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> EmbeddingConfig.checkBaseUrl(" "))
                .isInstanceOf(IllegalStateException.class);
    }
}
