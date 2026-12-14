package com.smallrag.ragmcp.rag;

import org.junit.jupiter.api.Test;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Qdrant 基底镜像钉版的防漂移守卫：唯一来源是 {@code docker/qdrant-image.txt}，
 * Dockerfile / compose / CI 工作流里的镜像引用必须与它逐字一致。
 *
 * @author zjk
 */
class PinnedQdrantImageTest {

    private static final Path PINNED = Path.of("docker", "qdrant-image.txt");

    /** 消费方各自的赋值语法：钉版字符串必须出现在真正的镜像引用位置，注释里残留不算。 */
    private static final List<ImageReference> CONSUMERS = List.of(
            new ImageReference(Path.of("Dockerfile"), "ARG QDRANT_IMAGE=", ""),
            new ImageReference(Path.of("compose.yaml"), "${QDRANT_IMAGE:-", "}"),
            new ImageReference(Path.of(".github", "workflows", "publish-image.yml"),
                    "QDRANT_IMAGE=${{ vars.QDRANT_IMAGE || '", "'"),
            new ImageReference(Path.of(".workflow", "CIPipeline.yml"), "QDRANT_IMAGE: ", ""));

    @Test
    void everyConsumerUsesTheSamePinnedImage() throws Exception {
        String pinned = Files.readString(PINNED).strip();
        assertThat(pinned).as("钉版文件必须只有一行镜像引用")
                .startsWith("docker.io/qdrant/qdrant@sha256:")
                .doesNotContain("\n");

        for (ImageReference consumer : CONSUMERS) {
            String content = Files.readString(consumer.path());
            assertThat(content)
                    .as("%s 的镜像引用必须与 %s 一致（升级 Qdrant 时同步更新）",
                            consumer.path(), PINNED)
                    .contains(consumer.prefix() + pinned + consumer.suffix());
        }
    }

    private record ImageReference(Path path, String prefix, String suffix) {
    }
}
