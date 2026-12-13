package com.smallrag.ragmcp;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import java.nio.file.Path;

/**
 * SQLite 后端的应用上下文冒烟测试：rag.vector-store.type=sqlite 时
 * 装配、schema 创建与启动校验成立，且不依赖任何外部服务。
 *
 * <p>只验证上下文装配，不做写入；维度两处显式设为 8，避免 embedding 维度与
 * SQLite schema 维度不一致的“假可用”配置。
 *
 * @author zjk
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "rag.vector-store.type=sqlite",
        "rag.vector-store.sqlite.dimension=8",
        // EMBEDDING_DIMENSION 回退 QDRANT_DIMENSION：两处必须一致
        "rag.qdrant.dimension=8"
})
class SmallRagApplicationSqliteTest {

    @TempDir
    static Path tempDir;

    @DynamicPropertySource
    static void properties(DynamicPropertyRegistry registry) {
        registry.add("rag.vector-store.sqlite.path",
                () -> tempDir.resolve("smallrag.sqlite").toString());
        registry.add("rag.archive-dir", () -> tempDir.resolve("archive").toString());
    }

    @Test
    void contextLoads() {
    }
}
