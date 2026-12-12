package com.smallrag.ragmcp.config;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * @author zjk
 */
class RagPropertiesTest {

    @Test
    void apiKeysAreExcludedFromToString() {
        QdrantProperties qdrant = new QdrantProperties();
        qdrant.setApiKey("super-secret");
        assertThat(qdrant.toString()).doesNotContain("super-secret").contains("host=");

        RagProperties properties = new RagProperties();
        properties.getChat().setApiKey("chat-secret");
        assertThat(properties.getChat().toString()).doesNotContain("chat-secret").contains("enabled=");
    }

    @Test
    void recoveryGraceRoundsUpAndSaturatesOnOverflow() {
        RagProperties.Reindex reindex = new RagProperties.Reindex();
        reindex.setRecoveryGraceSeconds(0);

        // 1499ms 的 2 倍是 2.998s：向上取整到 3s，而不是整除的 2s
        assertThat(reindex.effectiveRecoveryGraceSeconds(1_499)).isEqualTo(3);
        // 极大 deadline 不得溢出成负数后退化为 1s
        assertThat(reindex.effectiveRecoveryGraceSeconds(Long.MAX_VALUE))
                .isGreaterThanOrEqualTo(Long.MAX_VALUE / 1000);
    }

    @Test
    void recoveryGraceKeepsConfiguredValueWhenLarger() {
        RagProperties.Reindex reindex = new RagProperties.Reindex();
        reindex.setRecoveryGraceSeconds(120);
        assertThat(reindex.effectiveRecoveryGraceSeconds(1_000)).isEqualTo(120);
    }
}
