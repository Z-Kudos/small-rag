package com.smallrag.ragmcp.config;

import com.openai.client.OpenAIClient;
import com.openai.client.OpenAIClientImpl;
import com.openai.core.ClientOptions;
import com.openai.core.Timeout;
import com.smallrag.ragmcp.rag.RagService;
import com.smallrag.ragmcp.rag.chat.ChatService;
import com.smallrag.ragmcp.rag.reindex.CancellationScope;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.openai.OpenAiChatModel;
import org.springframework.ai.openai.OpenAiChatOptions;
import org.springframework.ai.openai.http.okhttp.SpringAiOpenAiHttpClient;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import tools.jackson.databind.ObjectMapper;

/**
 * 可选 Chat 模型的显式装配（{@code rag.chat.enabled=true} 时生效）。
 *
 * <p>{@code spring.ai.model.chat} 保持 {@code none}，不走自动装配：此处用官方 OpenAI SDK
 * 手工构建客户端，HTTP 超时取自独立的 {@code rag.chat.*}（生成式响应比 Embedding 慢，
 * 两者不能互相牵制），只与 Embedding 共享任务级取消拦截器。Chat 配置独立无回退：
 * 开启但缺少 base-url / api-key / model 时启动失败。
 *
 * @author zjk
 */
@Configuration(proxyBeanMethods = false)
public class ChatConfig {

    /**
     * 构建独立的 Chat 客户端（不参与 Embedding 端点、密钥与超时的回退）。
     *
     * <p>注册为独立 Bean 并声明 {@code destroyMethod = "close"}：{@link OpenAIClient}
     * 持有 OkHttp 连接池与调度线程，而 {@link ChatModel} 不实现 {@code Closeable}，
     * Spring 无法从模型 Bean 推断出关闭方法。
     *
     * @param properties RAG 配置（含 rag.chat.*）
     * @return OpenAIClient Bean，应用关闭时自动 close
     */
    @Bean(destroyMethod = "close")
    @ConditionalOnProperty(name = "rag.chat.enabled", havingValue = "true")
    public OpenAIClient openAiClient(RagProperties properties) {
        RagProperties.Chat chat = properties.getChat();
        chat.validate();

        SpringAiOpenAiHttpClient.Builder httpClientBuilder = SpringAiOpenAiHttpClient.builder()
                .timeout(chatTimeout(chat))
                // 任务级主动取消是唯一共享项：看门狗硬超时需要能取消在途模型调用
                .interceptor(CancellationScope.interceptor());
        ClientOptions clientOptions = ClientOptions.builder()
                .baseUrl(normalizedBaseUrl(chat.getBaseUrl()))
                .apiKey(chat.getApiKey())
                .httpClient(httpClientBuilder.build())
                .build();
        return new OpenAIClientImpl(clientOptions);
    }

    /**
     * 构建独立的 Chat 模型（复用已装配并受生命周期管理的 {@link OpenAIClient}）。
     *
     * @param client     Chat 客户端
     * @param properties RAG 配置（含 rag.chat.*）
     * @return ChatModel Bean
     */
    @Bean
    @ConditionalOnProperty(name = "rag.chat.enabled", havingValue = "true")
    public ChatModel chatModel(OpenAIClient client, RagProperties properties) {
        // 配置校验只在 openAiClient 的装配点执行一次：本 Bean 依赖已校验的客户端，
        // 重复校验只会让两处逻辑随演进不同步
        RagProperties.Chat chat = properties.getChat();
        return OpenAiChatModel.builder()
                .openAiClient(client)
                .openAiClientAsync(client.async())
                .options(OpenAiChatOptions.builder()
                        .model(chat.getModel())
                        .temperature(chat.getTemperature())
                        .build())
                .build();
    }

    /**
     * 去掉首尾空白与尾部斜杠：{@link OpenAiEndpoint} 校验时同样忽略尾斜杠，但 SDK 用
     * {@code baseUrl + "/" + path} 拼装请求，原样传入会得到 {@code //chat/completions}。
     *
     * @param baseUrl 配置的 base-url，可为 null
     * @return 交给 SDK 的规范化 base-url
     */
    static String normalizedBaseUrl(String baseUrl) {
        String normalized = baseUrl == null ? "" : baseUrl.strip();
        while (normalized.length() > 1 && normalized.endsWith("/")) {
            normalized = normalized.substring(0, normalized.length() - 1);
        }
        return normalized;
    }

    /**
     * Chat 专属 HTTP 超时：与 Embedding 相同的形状与下限（1s），但取值独立。
     *
     * @param chat Chat 配置
     * @return connect/read/write/request 超时
     */
    static Timeout chatTimeout(RagProperties.Chat chat) {
        return OpenAiHttpTimeouts.of(chat.getConnectTimeoutMs(), chat.getReadTimeoutMs());
    }

    /**
     * 对话服务 Bean：仅在 Chat 开启时注册，默认关闭时上下文与之前完全一致。
     *
     * @param chatModel    条件装配的 Chat 模型
     * @param ragService   检索服务
     * @param properties   RAG 配置
     * @param objectMapper 会话历史持久化
     * @return ChatService Bean
     */
    @Bean
    @ConditionalOnProperty(name = "rag.chat.enabled", havingValue = "true")
    public ChatService chatService(ChatModel chatModel, RagService ragService, RagProperties properties,
            ObjectMapper objectMapper) {
        return new ChatService(chatModel, ragService, properties, objectMapper);
    }
}
