package com.smallrag.ragmcp.config;

import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * @author zjk
 */
class VectorStoreTypeValidationTest {

    private final ApplicationContextRunner runner = new ApplicationContextRunner()
            .withUserConfiguration(CommonRagConfig.class);

    @Test
    void acceptsQdrantAndSqliteCaseInsensitively() {
        assertThatCode(() -> check("qdrant")).doesNotThrowAnyException();
        assertThatCode(() -> check("sqlite")).doesNotThrowAnyException();
        assertThatCode(() -> check("QDRANT")).doesNotThrowAnyException();
        assertThatCode(() -> check("SQLITE")).doesNotThrowAnyException();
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

    private static void check(String type) {
        RagProperties properties = new RagProperties();
        properties.getVectorStore().setType(type);
        properties.validateVectorStoreType();
    }
}
