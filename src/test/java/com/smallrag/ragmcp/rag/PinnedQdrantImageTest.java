package com.smallrag.ragmcp.rag;

import org.junit.jupiter.api.Test;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Qdrant 基底镜像钉版的防漂移守卫：唯一来源是 {@code docker/qdrant-image.txt}，
 * Dockerfile / compose / CI 工作流里的副本必须与它逐字一致。
 *
 * @author zjk
 */
class PinnedQdrantImageTest {

    private static final Path PINNED = Path.of("docker", "qdrant-image.txt");

    /** 无法直接读取钉版文件的消费方（构建 / 部署 / CI 配置）。 */
    private static final List<Path> COPIES = List.of(
            Path.of("Dockerfile"),
            Path.of("compose.yaml"),
            Path.of(".github", "workflows", "publish-image.yml"),
            Path.of(".workflow", "CIPipeline.yml"));

    @Test
    void everyConsumerUsesTheSamePinnedImage() throws Exception {
        String pinned = Files.readString(PINNED).strip();
        assertThat(pinned).as("钉版文件必须只有一行镜像引用")
                .startsWith("docker.io/qdrant/qdrant@sha256:")
                .doesNotContain("\n");

        for (Path copy : COPIES) {
            assertThat(Files.readString(copy))
                    .as("%s 必须与 %s 一致（升级 Qdrant 时同步更新）", copy, PINNED)
                    .contains(pinned);
        }
    }
}
