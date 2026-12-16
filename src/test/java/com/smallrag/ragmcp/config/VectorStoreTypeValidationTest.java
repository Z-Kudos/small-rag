package com.smallrag.ragmcp.config;

import com.smallrag.ragmcp.rag.vectorstore.SqliteVectorStore;
import io.qdrant.client.QdrantClient;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.ai.embedding.EmbeddingModel;
import org.springframework.ai.vectorstore.qdrant.QdrantVectorStore;
import org.springframework.boot.test.context.assertj.AssertableApplicationContext;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import tools.jackson.databind.ObjectMapper;

import java.nio.file.Files;
import java.nio.file.Path;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * @author zjk
 */
class VectorStoreTypeValidationTest {

    private final ApplicationContextRunner runner = new ApplicationContextRunner()
            .withUserConfiguration(CommonRagConfig.class);

    @Test
    void acceptsQdrantAndSqliteCaseInsensitively() {
        check("qdrant");
        check("sqlite");
        check("QDRANT");
        check("SQLITE");
    }

    @Test
    void rejectsUnknownTypeWithActionableMessage() {
        assertThatThrownBy(() -> check("qdrantt"))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("VECTOR_STORE_TYPE")
                .hasMessageContaining("qdrant");
        assertThatThrownBy(() -> check(null))
                .isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> check(" "))
                .isInstanceOf(IllegalStateException.class);
    }

    @Test
    void illegalTypeFailsContextAtBindingTime() {
        runner.withPropertyValues("rag.vector-store.type=bogus").run(context -> {
            assertThat(context).hasFailed();
            assertThat(context.getStartupFailure())
                    .hasRootCauseInstanceOf(IllegalStateException.class)
                    .hasStackTraceContaining("VECTOR_STORE_TYPE");
        });
    }

    /**
     * 两个开关一致时（无论哪个后端）上下文正常启动。
     */
    @Test
    void acceptsConsistentSwitches() {
        assertStarts("qdrant", "qdrant");
        assertStarts("sqlite", "sqlite");
    }

    /**
     * 开关值大小写不敏感：与 isKnownVectorStoreType / Spring Boot havingValue 的口径一致，
     * 语义等价的大小写写法不得被判为“不一致”。
     */
    @Test
    void acceptsConsistentSwitchesWithMixedCase() {
        assertStarts("QDRANT", "qdrant");
        assertStarts("qdrant", "Qdrant");
        assertStarts("SQLITE", "sqlite");
        assertStarts("Sqlite", "SQLITE");
    }

    /**
     * 两个开关分叉时启动失败：否则 SQLite 配置与 Spring AI Qdrant 自动装配会各建一个
     * VectorStore，最终以无关的注入歧义错误失败。
     */
    @Test
    void rejectsDivergentSwitches() {
        assertDivergenceFails("qdrant", "sqlite");
        assertDivergenceFails("sqlite", "qdrant");
    }

    /**
     * 空白/缺失一律视为默认 qdrant。
     */
    @Test
    void treatsMissingOrBlankSpringAiSwitchAsQdrant() {
        runner.withPropertyValues("rag.vector-store.type=qdrant")
                .run(context -> assertThat(context).hasNotFailed());
        runner.withPropertyValues("rag.vector-store.type=sqlite")
                .run(VectorStoreTypeValidationTest::assertDivergenceFailure);
        runner.withPropertyValues("spring.ai.vectorstore.type=", "rag.vector-store.type=qdrant")
                .run(context -> assertThat(context).hasNotFailed());
        runner.withPropertyValues("spring.ai.vectorstore.type= ", "rag.vector-store.type=qdrant")
                .run(context -> assertThat(context).hasNotFailed());
    }

    @TempDir
    Path tempDir;

    /**
     * 大写后端名必须真正选中 SQLite 后端：此前大小写用例只加载 CommonRagConfig，
     * 只证明了 BFPP 的 toLowerCase，从未执行两个后端配置的 @ConditionalOnProperty
     * havingValue 匹配（F-1-11）。本用例同时加载两份后端配置，断言 SQLITE 只装配
     * SqliteVectorStore、Qdrant 侧 Bean 全部缺席。
     */
    @Test
    void uppercaseSqliteTypeSelectsOnlySqliteBackend() throws Exception {
        // SqliteVectorStoreConfig 的 sqliteInitializer 会真实建库，落到临时路径
        Path sqlitePath = Files.createDirectories(tempDir.resolve("db")).resolve("smallrag.sqlite");
        EmbeddingModel embeddingModel = mock(EmbeddingModel.class);
        when(embeddingModel.dimensions()).thenReturn(1536);

        new ApplicationContextRunner()
                .withUserConfiguration(CommonRagConfig.class, SqliteVectorStoreConfig.class, QdrantConfig.class)
                .withBean(EmbeddingModel.class, () -> embeddingModel)
                .withBean(ObjectMapper.class, ObjectMapper::new)
                .withPropertyValues(
                        "spring.ai.vectorstore.type=sqlite",
                        "rag.vector-store.type=SQLITE",
                        "rag.vector-store.sqlite.path=" + sqlitePath)
                .run(context -> {
                    assertThat(context).hasNotFailed();
                    assertThat(context).hasSingleBean(SqliteVectorStore.class);
                    assertThat(context).doesNotHaveBean(QdrantClient.class);
                    assertThat(context).doesNotHaveBean(QdrantVectorStore.class);
                });
    }

    /**
     * 对称方向：大写 QDRANT 必须真正选中 Qdrant 后端。若 havingValue 匹配失效，
     * 后端一个都不会装配（或两个都装配），本断言随之变红。
     */
    @Test
    void uppercaseQdrantTypeSelectsOnlyQdrantBackend() {
        EmbeddingModel embeddingModel = mock(EmbeddingModel.class);
        when(embeddingModel.dimensions()).thenReturn(1536);

        new ApplicationContextRunner()
                .withUserConfiguration(CommonRagConfig.class, SqliteVectorStoreConfig.class, QdrantConfig.class)
                .withBean(EmbeddingModel.class, () -> embeddingModel)
                .withBean(ObjectMapper.class, ObjectMapper::new)
                .withPropertyValues(
                        "spring.ai.vectorstore.type=qdrant",
                        "rag.vector-store.type=QDRANT",
                        // ensureAtStartup 只允许连接类失败快速软化，不依赖本机真有 Qdrant 服务
                        "rag.qdrant.host=127.0.0.1",
                        "rag.qdrant.init-timeout-ms=200")
                .run(context -> {
                    assertThat(context).hasNotFailed();
                    assertThat(context).hasSingleBean(QdrantClient.class);
                    assertThat(context).doesNotHaveBean(SqliteVectorStore.class);
                });
    }

    /**
     * SQLite 模式下未使用的 Qdrant 配置不再阻断启动：QdrantProperties 仍注册（只关心
     * 命名空间的组件可注入），但严格校验只在 qdrant 模式运行。
     */
    @Test
    void sqliteModeSkipsQdrantValidation() {
        runner.withPropertyValues(
                        "spring.ai.vectorstore.type=sqlite",
                        "rag.vector-store.type=sqlite",
                        "rag.qdrant.dimension=0",
                        "rag.qdrant.port=0",
                        "rag.qdrant.host=")
                .run(context -> assertThat(context).hasNotFailed());
    }

    private void assertStarts(String springAiType, String ragType) {
        runner.withPropertyValues(
                        "spring.ai.vectorstore.type=" + springAiType,
                        "rag.vector-store.type=" + ragType)
                .run(context -> assertThat(context).hasNotFailed());
    }

    private void assertDivergenceFails(String springAiType, String ragType) {
        runner.withPropertyValues(
                        "spring.ai.vectorstore.type=" + springAiType,
                        "rag.vector-store.type=" + ragType)
                .run(VectorStoreTypeValidationTest::assertDivergenceFailure);
    }

    private static void assertDivergenceFailure(AssertableApplicationContext context) {
        assertThat(context).hasFailed();
        Throwable root = context.getStartupFailure();
        while (root.getCause() != null) {
            root = root.getCause();
        }
        assertThat(root)
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("spring.ai.vectorstore.type")
                .hasMessageContaining("SPRING_AI_VECTORSTORE_TYPE")
                .hasMessageContaining("rag.vector-store.type")
                .hasMessageContaining("VECTOR_STORE_TYPE");
    }

    private static void check(String type) {
        RagProperties properties = new RagProperties();
        properties.getVectorStore().setType(type);
        properties.validateVectorStoreType();
    }
}
