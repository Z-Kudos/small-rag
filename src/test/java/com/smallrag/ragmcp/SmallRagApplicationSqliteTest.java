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
 * <p>只验证上下文装配，不做写入也不做检索：维度保持默认值，因此 SQLite schema
 * 与自动装配的 Embedding 模型默认维度来自同一占位符，不会出现“schema 8 维、
 * 模型 1536 维”的假一致。{@code EMBEDDING_DIMENSION → QDRANT_DIMENSION} 的占位符
 * 回退属于 application.yml 的解析行为，本上下文测试显式覆盖维度时反而会让回退
 * 不再求值，因此不在这里覆盖。
 *
 * @author zjk
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "rag.vector-store.type=sqlite",
        // 与生产同一来源：VECTOR_STORE_TYPE 同时绑定这两个键，必须同步
        "spring.ai.vectorstore.type=sqlite"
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
