package com.smallrag.ragmcp;

import com.smallrag.ragmcp.rag.vectorstore.SqliteVectorStore;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.ai.vectorstore.VectorStore;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import java.nio.file.Path;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 应用上下文冒烟测试：显式选择 SQLite 后端，不依赖也不连接 Qdrant / Embedding 服务，
 * 验证单机装配（向量后端、归档、重建任务与熔断）可以完成。
 *
 * @author zjk
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        // 与生产同一来源：VECTOR_STORE_TYPE 同时绑定这两个键；显式给出避免默认 qdrant 触碰真实服务
        "spring.ai.vectorstore.type=sqlite",
        "rag.vector-store.type=sqlite",
        "rag.vector-store.sqlite.dimension=8",
        // 两个后端维度配置一致（同一 EMBEDDING_DIMENSION 来源），避免“假可用”配置
        "rag.qdrant.dimension=8"
})
class SmallRagApplicationTest {

    @TempDir
    static Path tempDir;

    @DynamicPropertySource
    static void properties(DynamicPropertyRegistry registry) {
        registry.add("rag.vector-store.sqlite.path",
                () -> tempDir.resolve("smallrag.sqlite").toString());
        registry.add("rag.archive-dir", () -> tempDir.resolve("archive").toString());
    }

    @Autowired
    private VectorStore vectorStore;

    @Test
    void contextLoads() {
        // 上下文必须落在 SQLite 后端，而不是默认（或自动装配）的 Qdrant
        assertThat(vectorStore).isInstanceOf(SqliteVectorStore.class);
    }
}
