package com.smallrag.ragmcp.rag;

import org.junit.jupiter.api.Test;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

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

    /**
     * 任一 {@code qdrant/qdrant} 引用形态（钉版 digest、标签或畸形 digest）：
     * 漂移守卫须能看见并拒绝被提取到的每一个，而不是只确认“存在一份正确引用”。
     */
    private static final Pattern IMAGE_REFERENCE = Pattern.compile(
            "qdrant/qdrant(?:@sha256:[0-9a-f]{64}|@[A-Za-z0-9._-]+|:[A-Za-z0-9._-]+)");

    @Test
    void everyConsumerUsesTheSamePinnedImage() throws Exception {
        String pinned = Files.readString(PINNED).strip();
        // matches() 锚定整串：换行必然失败，不再叠加冗余的 doesNotContain("\n")（F-4-5）
        assertThat(pinned).as("钉版文件必须只有一行完整的镜像引用")
                // 只校验前缀时，拼错的 63 位十六进制 digest 也会被复制到所有消费方
                .matches("docker\\.io/qdrant/qdrant@sha256:[0-9a-f]{64}");
        String pinnedSuffix = pinned.substring(pinned.indexOf("qdrant/qdrant"));

        for (ImageReference consumer : CONSUMERS) {
            String content = Files.readString(consumer.path());
            assertThat(content)
                    .as("%s 的镜像引用必须与 %s 一致（升级 Qdrant 时同步更新）",
                            consumer.path(), PINNED)
                    .contains(consumer.prefix() + pinned + consumer.suffix());
            // 防漂移须覆盖“多来源”：文件内每个 qdrant/qdrant 引用都必须等于钉版
            // （.env 的镜像站覆盖不在消费方之列，不做此断言）
            List<String> references = new ArrayList<>();
            Matcher matcher = IMAGE_REFERENCE.matcher(content);
            while (matcher.find()) {
                references.add(matcher.group());
            }
            assertThat(references)
                    .as("%s 内全部 Qdrant 镜像引用必须与钉版一致", consumer.path())
                    .isNotEmpty()
                    .allSatisfy(reference -> assertThat(reference).isEqualTo(pinnedSuffix));
        }
    }

    private record ImageReference(Path path, String prefix, String suffix) {
    }
}
