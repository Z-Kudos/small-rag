package com.smallrag.ragmcp.config;

import com.openai.client.OpenAIClient;
import com.openai.client.OpenAIClientImpl;
import com.openai.core.ClientOptions;
import com.smallrag.ragmcp.rag.RagService;
import com.smallrag.ragmcp.rag.chat.ChatService;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.openai.OpenAiChatModel;
import org.springframework.ai.openai.OpenAiChatOptions;
import org.springframework.ai.openai.http.okhttp.OpenAiHttpClientBuilderCustomizer;
import org.springframework.ai.openai.http.okhttp.SpringAiOpenAiHttpClient;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * 可选 Chat 模型的显式装配（{@code rag.chat.enabled=true} 时生效）。
 *
 * <p>{@code spring.ai.model.chat} 保持 {@code none}，不走自动装配：此处用官方 OpenAI SDK
 * 手工构建客户端，并复用 Embedding 的 {@link OpenAiHttpClientBuilderCustomizer}
 * （超时与任务级取消同源），避免影响既有向量模型装配。Chat 配置独立无回退：
 * 开启但缺少 base-url / api-key / model 时启动失败。
 *
 * @author zjk
 */
@Configuration(proxyBeanMethods = false)
public class ChatConfig {

    /**
     * 构建独立的 Chat 模型（不参与 Embedding 端点与密钥的回退）。
     *
     * @param properties           RAG 配置（含 rag.chat.*）
     * @param httpClientCustomizer 既有 HTTP 客户端定制器（超时与取消拦截器）
     * @return ChatModel Bean
     */
    @Bean
    @ConditionalOnProperty(name = "rag.chat.enabled", havingValue = "true")
    public ChatModel chatModel(RagProperties properties, OpenAiHttpClientBuilderCustomizer httpClientCustomizer) {
        RagProperties.Chat chat = properties.getChat();
        chat.validate();

        SpringAiOpenAiHttpClient.Builder httpClientBuilder = SpringAiOpenAiHttpClient.builder();
        httpClientCustomizer.customize(httpClientBuilder);
        ClientOptions clientOptions = ClientOptions.builder()
                .baseUrl(chat.getBaseUrl())
                .apiKey(chat.getApiKey())
                .httpClient(httpClientBuilder.build())
                .build();
        OpenAIClient client = new OpenAIClientImpl(clientOptions);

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
     * 对话服务 Bean：仅在 Chat 开启时注册，默认关闭时上下文与之前完全一致。
     *
     * @param chatModel  条件装配的 Chat 模型
     * @param ragService 检索服务
     * @param properties RAG 配置
     * @return ChatService Bean
     */
    @Bean
    @ConditionalOnProperty(name = "rag.chat.enabled", havingValue = "true")
    public ChatService chatService(ChatModel chatModel, RagService ragService, RagProperties properties) {
        return new ChatService(chatModel, ragService, properties);
    }
}
