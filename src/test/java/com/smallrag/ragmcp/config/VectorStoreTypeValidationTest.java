package com.smallrag.ragmcp.config;

import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.assertj.AssertableApplicationContext;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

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
