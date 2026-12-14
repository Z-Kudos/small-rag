package com.smallrag.ragmcp;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import java.nio.file.Path;

/**
 * 应用上下文冒烟测试：不依赖 Qdrant / Embedding 服务，
 * 验证单机装配（向量后端、归档、重建任务与熔断）可以完成。
 *
 * @author zjk
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
// 本类结束后关闭上下文：停止 Qdrant 集合管理器的后台重试线程
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
class SmallRagApplicationTest {

    @TempDir
    static Path tempDir;

    @DynamicPropertySource
    static void properties(DynamicPropertyRegistry registry) {
        registry.add("rag.archive-dir", () -> tempDir.resolve("archive").toString());
        // 没有真实 Qdrant：把初始化超时压到最小，避免冒烟测试每次空等 5 秒
        registry.add("rag.qdrant.init-timeout-ms", () -> "1");
    }

    @Test
    void contextLoads() {
    }
}
