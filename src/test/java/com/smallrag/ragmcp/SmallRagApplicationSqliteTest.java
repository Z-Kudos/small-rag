package com.smallrag.ragmcp;

import com.smallrag.ragmcp.rag.vectorstore.SqliteVectorStore;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.ai.vectorstore.VectorStore;

import java.nio.file.Path;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * SQLite 后端的应用上下文冒烟测试：rag.vector-store.type=sqlite 时
 * 装配、schema 创建与启动校验成立，且不依赖任何外部服务。
 *
 * <p>只验证上下文装配，不做写入；两处维度显式设为 8 只保证两个后端配置来源一致
 * （覆盖 EMBEDDING_DIMENSION 回退 QDRANT_DIMENSION 的路径），并不代表 Embedding
 * 模型输出维度与 SQLite schema 一致。
 *
 * @author zjk
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "rag.vector-store.type=sqlite",
        // 与生产同一来源：VECTOR_STORE_TYPE 同时绑定这两个键，必须同步
        "spring.ai.vectorstore.type=sqlite",
        "rag.vector-store.sqlite.dimension=8",
        // EMBEDDING_DIMENSION 回退 QDRANT_DIMENSION：两处必须一致
        "rag.qdrant.dimension=8"
})
class SmallRagApplicationSqliteTest {

    @TempDir
    static Path tempDir;

    @Autowired
    private VectorStore vectorStore;

    @DynamicPropertySource
    static void properties(DynamicPropertyRegistry registry) {
        registry.add("rag.vector-store.sqlite.path",
                () -> tempDir.resolve("smallrag.sqlite").toString());
        registry.add("rag.archive-dir", () -> tempDir.resolve("archive").toString());
    }

    @Test
    void contextLoads() {
        // Qdrant 自动装配若仍在上下文中生效，这里会拿到 QdrantVectorStore（或注入歧义）
        assertThat(vectorStore).isInstanceOf(SqliteVectorStore.class);
    }
}
