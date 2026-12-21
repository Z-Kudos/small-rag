package com.smallrag.ragmcp.config;

import com.openai.client.OpenAIClient;
import com.openai.client.OpenAIClientAsync;
import com.openai.client.OpenAIClientImpl;
import com.openai.core.ClientOptions;
import com.openai.core.Timeout;
import com.smallrag.ragmcp.mcp.RagChatMcpTools;
import com.smallrag.ragmcp.rag.RagService;
import com.smallrag.ragmcp.rag.chat.ChatService;
import com.smallrag.ragmcp.rag.edit.ChunkEditService;
import com.smallrag.ragmcp.rag.metadata.TagService;
import com.smallrag.ragmcp.rag.reindex.ReindexTaskService;
import com.smallrag.ragmcp.rag.retention.RetentionCleanupService;
import com.smallrag.ragmcp.rag.sources.SourceSyncService;
import com.smallrag.ragmcp.rag.vectorstore.ChunkCatalog;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.MockedConstruction;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.prompt.ChatOptions;
import org.springframework.ai.openai.OpenAiChatModel;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import tools.jackson.databind.ObjectMapper;

import java.nio.file.Path;
import java.time.Duration;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockConstruction;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * @author zjk
 */
class ChatConfigTest {

    @TempDir
    Path tempDir;

    private final ChatConfig config = new ChatConfig();
    private final RagService ragService = mock(RagService.class);

    private final ApplicationContextRunner runner = new ApplicationContextRunner()
            .withUserConfiguration(CommonRagConfig.class, ChatConfig.class)
            .withBean(RagService.class, () -> ragService)
            .withBean(ObjectMapper.class, ObjectMapper::new);

    private final ApplicationContextRunner mcpRunner = new ApplicationContextRunner()
            .withUserConfiguration(McpServerConfig.class)
            .withBean(RagService.class, () -> ragService)
            .withBean(ReindexTaskService.class, () -> mock(ReindexTaskService.class))
            .withBean(SourceSyncService.class, () -> mock(SourceSyncService.class))
            .withBean(ChunkEditService.class, () -> mock(ChunkEditService.class))
            .withBean(ChunkCatalog.class, () -> mock(ChunkCatalog.class))
            .withBean(TagService.class, () -> mock(TagService.class))
            .withBean(RetentionCleanupService.class, () -> mock(RetentionCleanupService.class))
            .withBean(ObjectMapper.class, ObjectMapper::new);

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
        assertThatThrownBy(() -> config.openAiClient(properties("", "test-key", "test-model")))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("CHAT_BASE_URL");
        assertThatThrownBy(() -> config.openAiClient(properties("http://localhost:9/v1", " ", "test-model")))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("CHAT_API_KEY");
        assertThatThrownBy(() -> config.openAiClient(properties("http://localhost:9/v1", "test-key", "")))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("CHAT_MODEL");
    }

    @Test
    void chatBaseUrlMustContainV1() {
        assertThatThrownBy(() -> config.openAiClient(
                properties("http://localhost:9", "test-key", "test-model")))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("CHAT_BASE_URL")
                .hasMessageContaining("/v1");
        // 路径段判定：/v10 与 /v1beta 不是 /v1
        assertThatThrownBy(() -> config.openAiClient(
                properties("http://localhost:9/v10", "test-key", "test-model")))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("/v1");
        assertThatThrownBy(() -> config.openAiClient(
                properties("http://localhost:9/v1beta", "test-key", "test-model")))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("/v1");
    }

    @Test
    void chatBaseUrlWithoutSchemeGetsSpecificError() {
        assertThatThrownBy(() -> config.openAiClient(
                properties("localhost:11434/v1", "test-key", "test-model")))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("CHAT_BASE_URL")
                .hasMessageContaining("缺少 //");
    }

    @Test
    void invalidChatBaseUrlExceptionRedactsUserinfoPassword() {
        assertThatThrownBy(() -> config.openAiClient(
                properties("http://user:s3cr3t@localhost:9/v10", "test-key", "test-model")))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("***@localhost:9")
                .hasMessageNotContaining("s3cr3t");
    }

    @Test
    void missingNamesAreListedTogether() {
        assertThatThrownBy(() -> config.openAiClient(properties("", "", "")))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("CHAT_BASE_URL")
                .hasMessageContaining("CHAT_API_KEY")
                .hasMessageContaining("CHAT_MODEL");
    }

    @Test
    void completeConfigBuildsChatModel() {
        // 假 base-url：只验证客户端与模型可构建，不发起任何网络调用
        RagProperties properties = properties("http://localhost:9/v1", "test-key", "test-model");
        OpenAIClient client = config.openAiClient(properties);
        try {
            ChatModel chatModel = config.chatModel(client, properties);

            assertThat(chatModel).isInstanceOf(OpenAiChatModel.class);
            ChatOptions options = ((OpenAiChatModel) chatModel).getDefaultOptions();
            assertThat(options.getModel()).isEqualTo("test-model");
            assertThat(options.getTemperature()).isEqualTo(0.3d);
        } finally {
            // 客户端持有 OkHttp 连接池与调度线程：测试不关闭会泄漏到整个测试进程
            client.close();
        }
    }

    @Test
    void chatBaseUrlTrailingSlashIsTrimmedBeforeClientOptions() {
        java.util.concurrent.atomic.AtomicReference<ClientOptions> captured =
                new java.util.concurrent.atomic.AtomicReference<>();
        try (MockedConstruction<OpenAIClientImpl> construction = mockConstruction(OpenAIClientImpl.class,
                (mock, context) -> {
                    when(mock.async()).thenReturn(mock(OpenAIClientAsync.class));
                    captured.set((ClientOptions) context.arguments().getFirst());
                })) {
            config.openAiClient(properties("http://localhost:9/v1/", "test-key", "test-model"));

            // SDK 以 baseUrl + "/" + path 拼装：保留尾斜杠会请求 //chat/completions
            assertThat(captured.get().baseUrl()).isEqualTo("http://localhost:9/v1");
        }
    }

    @Test
    void chatTimeoutUsesChatConfig() {
        RagProperties.Chat chat = new RagProperties.Chat();
        chat.setConnectTimeoutMs(2_000);
        chat.setReadTimeoutMs(3_000);

        Timeout timeout = ChatConfig.chatTimeout(chat);

        // 只断言输入到输出的映射；write/request 的形状与下限由 OpenAiHttpTimeoutsTest 权威覆盖
        assertThat(timeout.connect()).isEqualTo(Duration.ofSeconds(2));
        assertThat(timeout.read()).isEqualTo(Duration.ofSeconds(3));
    }

    @Test
    void chatTimeoutsAreClampedToAtLeastOneSecond() {
        RagProperties.Chat chat = new RagProperties.Chat();
        chat.setConnectTimeoutMs(500);
        chat.setReadTimeoutMs(500);

        Timeout timeout = ChatConfig.chatTimeout(chat);

        assertThat(timeout.connect()).isEqualTo(Duration.ofSeconds(1));
        assertThat(timeout.read()).isEqualTo(Duration.ofSeconds(1));
        assertThat(timeout.request()).isEqualTo(Duration.ofSeconds(2));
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
                        "rag.chat.model=test-model",
                        // 会话持久化会写归档目录：指向临时目录，避免污染工作区
                        "rag.archive-dir=" + tempDir.resolve("archive"))
                .run(context -> assertThat(context)
                        .hasSingleBean(ChatModel.class)
                        .hasSingleBean(ChatService.class));
    }

    @Test
    void openAiClientBeanClosesOnContextShutdown() {
        // 拦截真实客户端的构造：销毁钩子必须真的调用 close()，而不只是 Bean 定义里写了方法名
        try (MockedConstruction<OpenAIClientImpl> construction = mockConstruction(OpenAIClientImpl.class,
                (mock, context) -> when(mock.async()).thenReturn(mock(OpenAIClientAsync.class)))) {
            runner.withPropertyValues(
                            "rag.chat.enabled=true",
                            "rag.chat.base-url=http://localhost:9/v1",
                            "rag.chat.api-key=test-key",
                            "rag.chat.model=test-model",
                            "rag.archive-dir=" + tempDir.resolve("archive"))
                    .run(context -> assertThat(context).hasSingleBean(OpenAIClient.class));

            assertThat(construction.constructed()).hasSize(1);
            // ChatModel 不实现 Closeable：上下文关闭后客户端的 close() 必须被实际调用
            verify(construction.constructed().getFirst()).close();
        }
    }

    @Test
    void enabledContextWithoutRequiredConfigFailsFast() {
        runner.withPropertyValues("rag.chat.enabled=true")
                .run(context -> {
                    assertThat(context).hasFailed();
                    assertThat(context.getStartupFailure())
                            .hasRootCauseInstanceOf(IllegalStateException.class)
                            .hasStackTraceContaining("CHAT_BASE_URL");
                });
    }

    @Test
    void ragChatToolIsRegisteredOnlyWhenChatEnabled() {
        mcpRunner.run(context -> assertThat(context).doesNotHaveBean(RagChatMcpTools.class));

        mcpRunner.withPropertyValues("rag.chat.enabled=true")
                .withBean(ChatService.class, () -> mock(ChatService.class))
                .run(context -> assertThat(context).hasSingleBean(RagChatMcpTools.class));
    }
}
