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

import java.time.Duration;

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
     * 构建独立的 Chat 模型（不参与 Embedding 端点、密钥与超时的回退）。
     *
     * @param properties RAG 配置（含 rag.chat.*）
     * @return ChatModel Bean
     */
    @Bean
    @ConditionalOnProperty(name = "rag.chat.enabled", havingValue = "true")
    public ChatModel chatModel(RagProperties properties) {
        RagProperties.Chat chat = properties.getChat();
        chat.validate();

        SpringAiOpenAiHttpClient.Builder httpClientBuilder = SpringAiOpenAiHttpClient.builder()
                .timeout(chatTimeout(chat))
                // 任务级主动取消是唯一共享项：看门狗硬超时需要能取消在途模型调用
                .interceptor(CancellationScope.interceptor());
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
     * Chat 专属 HTTP 超时：与 Embedding 相同的下限（1s），但取值独立。
     *
     * @param chat Chat 配置
     * @return connect/read/write/request 超时
     */
    static Timeout chatTimeout(RagProperties.Chat chat) {
        // 0 / 负数只会让请求立刻超时，不是有意义的配置
        Duration connect = Duration.ofMillis(Math.max(1_000, chat.getConnectTimeoutMs()));
        Duration read = Duration.ofMillis(Math.max(1_000, chat.getReadTimeoutMs()));
        return Timeout.builder()
                .connect(connect)
                .read(read)
                .write(read)
                .request(read.plus(connect))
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
