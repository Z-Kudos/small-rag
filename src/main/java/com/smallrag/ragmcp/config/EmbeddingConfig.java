package com.smallrag.ragmcp.config;

import com.openai.core.Timeout;
import com.smallrag.ragmcp.rag.reindex.CancellationScope;
import lombok.extern.slf4j.Slf4j;
import org.springframework.ai.openai.http.okhttp.OpenAiHttpClientBuilderCustomizer;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.env.Environment;

import java.time.Duration;

/**
 * Embedding（OpenAI 兼容）HTTP 调用：超时 + 任务级主动取消。
 *
 * <p>Spring AI 2.x 使用 OpenAI 官方 SDK + OkHttp，{@code spring.http.client.*} 不生效；
 * 通过 {@link OpenAiHttpClientBuilderCustomizer} 设置 connect/read/write/request 超时，
 * 避免 Embedding 服务假死时重建线程被永久占用；同时注册
 * {@link CancellationScope#interceptor()}，让看门狗硬超时能直接取消在途调用。
 *
 * @author zjk
 */
@Configuration(proxyBeanMethods = false)
@Slf4j
public class EmbeddingConfig {

    @Bean
    public OpenAiHttpClientBuilderCustomizer embeddingHttpTimeoutCustomizer(RagProperties properties,
            Environment environment) {
        String springBaseUrl = environment.getProperty("spring.ai.openai.base-url");
        checkBaseUrl(springBaseUrl);
        warnOnDivergentSignatureSource(properties, springBaseUrl,
                environment.getProperty("spring.ai.openai.embedding.model"));
        Duration connect = Duration.ofMillis(Math.max(1_000, properties.getEmbedding().getConnectTimeoutMs()));
        Duration read = Duration.ofMillis(Math.max(1_000, properties.getEmbedding().getReadTimeoutMs()));
        Timeout timeout = Timeout.builder()
                .connect(connect)
                .read(read)
                .write(read)
                .request(read.plus(connect))
                .build();
        return builder -> builder.timeout(timeout).interceptor(CancellationScope.interceptor());
    }

    /**
     * 切分签名使用 {@code rag.embedding.*}，而实际调用使用 {@code spring.ai.openai.*}：
     * 两处不一致时签名不会随真实模型/端点变化，可能漏触发重切。启动时告警（不阻断），
     * 提示把两者改为同一来源。
     */
    private static void warnOnDivergentSignatureSource(RagProperties properties,
            String springBaseUrl, String springModel) {
        String signatureBaseUrl = properties.getEmbedding().getBaseUrl();
        if (springBaseUrl != null && signatureBaseUrl != null
                && !normalizeUrl(springBaseUrl).equals(normalizeUrl(signatureBaseUrl))) {
            log.warn("Embedding 端点不一致：spring.ai.openai.base-url={} 与 rag.embedding.base-url={}；"
                    + "切分签名只读取后者，换端点可能漏触发重切", springBaseUrl, signatureBaseUrl);
        }
        String signatureModel = properties.getEmbedding().getModel();
        if (springModel != null && signatureModel != null && !springModel.equals(signatureModel)) {
            log.warn("Embedding 模型不一致：spring.ai.openai.embedding.model={} 与 rag.embedding.model={}；"
                    + "切分签名只读取后者，换模型可能漏触发重切", springModel, signatureModel);
        }
    }

    private static String normalizeUrl(String url) {
        String value = url.strip();
        while (value.endsWith("/")) {
            value = value.substring(0, value.length() - 1);
        }
        return value;
    }

    /**
     * base-url 必须是合法的 http(s) URL 且包含 {@code /v1} 路径段（AGENTS 硬约束）：否则
     * Spring AI 向其后拼接 {@code /embeddings} 会得到错误路径，运行期以难定位的 404 失败，
     * 故启动时快速失败。
     *
     * @param baseUrl 配置值，可能为 null
     */
    static void checkBaseUrl(String baseUrl) {
        String problem = OpenAiEndpoint.problem(baseUrl);
        if (problem != null) {
            throw new IllegalStateException(
                    "Embedding base-url（spring.ai.openai.base-url / EMBEDDING_BASE_URL）无效: "
                            + problem + "，当前值: " + baseUrl);
        }
    }
}
