package com.smallrag.ragmcp;

import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.SpringBootTest;

/**
 * 应用上下文冒烟测试：不依赖 Qdrant / Embedding 服务，
 * 验证单机装配（向量后端、归档、重建任务与熔断）可以完成。
 *
 * @author zjk
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "rag.archive-dir=${java.io.tmpdir}/small-rag-context-test"
})
class SmallRagApplicationTest {

    @Test
    void contextLoads() {
    }
}
