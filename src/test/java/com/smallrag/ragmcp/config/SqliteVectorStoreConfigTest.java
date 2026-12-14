package com.smallrag.ragmcp.config;

import com.smallrag.ragmcp.rag.KnowledgeBaseProbe;
import com.smallrag.ragmcp.rag.vectorstore.SqliteVectorStore;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.ai.embedding.EmbeddingModel;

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
        RagProperties properties = new RagProperties();
        properties.getVectorStore().getSqlite().setPath(tempDir.resolve("probe.sqlite").toString());
        SqliteVectorStore store = new SqliteVectorStore(properties, mock(EmbeddingModel.class)) {
            @Override
            public long countChunks() {
                Thread.currentThread().interrupt();
                throw new IllegalStateException("连接被关闭");
            }
        };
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
}
