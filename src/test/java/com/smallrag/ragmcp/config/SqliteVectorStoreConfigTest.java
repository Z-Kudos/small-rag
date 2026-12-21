package com.smallrag.ragmcp.config;

import com.smallrag.ragmcp.rag.KnowledgeBaseProbe;
import com.smallrag.ragmcp.rag.vectorstore.SqliteVectorStore;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.ai.embedding.EmbeddingModel;
import org.springframework.beans.factory.SmartInitializingSingleton;

import java.nio.file.Path;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;

/**
 * @author zjk
 */
class SqliteVectorStoreConfigTest {

    @TempDir
    Path tempDir;

    @Test
    void interruptedProbeIsNotSwallowedAsUnavailable() {
        SqliteVectorStore store = store(() -> {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("连接被关闭");
        });
        KnowledgeBaseProbe probe = new SqliteVectorStoreConfig().knowledgeBaseProbe(store);

        try {
            assertThatThrownBy(probe::isEmpty)
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining("中断");
            // 中断标志必须保留给上层，不能被降级为“继续检索”
            assertThat(Thread.currentThread().isInterrupted()).isTrue();
        } finally {
            Thread.interrupted();
        }
    }

    @Test
    void emptyKnowledgeBaseShortCircuits() {
        KnowledgeBaseProbe probe = new SqliteVectorStoreConfig().knowledgeBaseProbe(store(() -> 0L));

        assertThat(probe.isEmpty()).isTrue();
    }

    @Test
    void nonEmptyKnowledgeBaseDoesNotShortCircuit() {
        KnowledgeBaseProbe probe = new SqliteVectorStoreConfig().knowledgeBaseProbe(store(() -> 5L));

        assertThat(probe.isEmpty()).isFalse();
    }

    @Test
    void probeFailureFallsThroughToRealSearch() {
        KnowledgeBaseProbe probe = new SqliteVectorStoreConfig().knowledgeBaseProbe(store(() -> {
            throw new IllegalStateException("database is locked");
        }));

        // 非中断异常不得当成“库为空”短路，也不能向上抛出：交给真实检索暴露错误
        assertThat(probe.isEmpty()).isFalse();
        assertThat(Thread.currentThread().isInterrupted()).isFalse();
    }

    @Test
    void initializerPropagatesSchemaFailure() {
        SqliteVectorStore store = new SqliteVectorStore(properties(), mock(EmbeddingModel.class)) {
            @Override
            public void ensureReady() {
                throw new IllegalStateException("维度不一致");
            }
        };

        SmartInitializingSingleton initializer = new SqliteVectorStoreConfig().sqliteInitializer(store);

        // 初始化失败必须阻断启动，而不是被吞掉后以空结果运行
        assertThatThrownBy(initializer::afterSingletonsInstantiated)
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("维度不一致");
    }

    private SqliteVectorStore store(Count count) {
        return new SqliteVectorStore(properties(), mock(EmbeddingModel.class)) {
            @Override
            public long countChunks() {
                return count.value();
            }
        };
    }

    private RagProperties properties() {
        RagProperties properties = new RagProperties();
        properties.getVectorStore().getSqlite().setPath(tempDir.resolve("probe.sqlite").toString());
        return properties;
    }

    @FunctionalInterface
    private interface Count {
        long value();
    }
}
