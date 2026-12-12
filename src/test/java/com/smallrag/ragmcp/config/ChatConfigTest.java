package com.smallrag.ragmcp.config;

import com.smallrag.ragmcp.rag.RagService;
import com.smallrag.ragmcp.rag.chat.ChatService;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.openai.http.okhttp.OpenAiHttpClientBuilderCustomizer;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;

/**
 * @author zjk
 */
class ChatConfigTest {

    private final ChatConfig config = new ChatConfig();
    private final OpenAiHttpClientBuilderCustomizer customizer = builder -> {
    };

    private final ApplicationContextRunner runner = new ApplicationContextRunner()
            .withUserConfiguration(CommonRagConfig.class, ChatConfig.class)
            .withBean(OpenAiHttpClientBuilderCustomizer.class, () -> customizer)
            .withBean(RagService.class, () -> mock(RagService.class));

    private static RagProperties properties(String baseUrl, String apiKey, String model) {
        RagProperties properties = new RagProperties();
        properties.getChat().setEnabled(true);
        properties.getChat().setBaseUrl(baseUrl);
        properties.getChat().setApiKey(apiKey);
        properties.getChat().setModel(model);
        return properties;
    }

    @Test
    void missingChatConfigFailsFast() {
        assertThatThrownBy(() -> config.chatModel(properties("", "test-key", "test-model"), customizer))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("CHAT_BASE_URL");
        assertThatThrownBy(() -> config.chatModel(properties("http://localhost:9/v1", " ", "test-model"), customizer))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("CHAT_API_KEY");
        assertThatThrownBy(() -> config.chatModel(properties("http://localhost:9/v1", "test-key", ""), customizer))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("CHAT_MODEL");
    }

    @Test
    void missingNamesAreListedTogether() {
        assertThatThrownBy(() -> config.chatModel(properties("", "", ""), customizer))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("CHAT_BASE_URL")
                .hasMessageContaining("CHAT_API_KEY")
                .hasMessageContaining("CHAT_MODEL");
    }

    @Test
    void completeConfigBuildsChatModel() {
        // 假 base-url：只验证客户端与模型可构建，不发起任何网络调用
        assertThat(config.chatModel(properties("http://localhost:9/v1", "test-key", "test-model"), customizer))
                .isNotNull();
    }

    @Test
    void chatBeansAreAbsentByDefault() {
        runner.run(context -> assertThat(context)
                .doesNotHaveBean(ChatModel.class)
                .doesNotHaveBean(ChatService.class));
    }

    @Test
    void enabledConfigRegistersChatModelAndService() {
        runner.withPropertyValues(
                        "rag.chat.enabled=true",
                        "rag.chat.base-url=http://localhost:9/v1",
                        "rag.chat.api-key=test-key",
                        "rag.chat.model=test-model")
                .run(context -> assertThat(context)
                        .hasSingleBean(ChatModel.class)
                        .hasSingleBean(ChatService.class));
    }
}
