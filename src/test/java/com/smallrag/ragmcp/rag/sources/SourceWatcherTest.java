package com.smallrag.ragmcp.rag.sources;

import com.smallrag.ragmcp.config.RagProperties;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.FileSystems;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.WatchService;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * @author zjk
 */
class SourceWatcherTest {

    @TempDir
    Path tempDir;

    @Test
    void registersNewDirectoryRelativeToSourceRoot() throws Exception {
        Path root = Files.createDirectories(tempDir.resolve("notes"));
        Path a = Files.createDirectories(root.resolve("a"));
        Path drafts = Files.createDirectories(a.resolve("drafts"));
        RagProperties.Sources sources = new RagProperties.Sources();
        sources.setExclude("a/drafts/**");
        SourceWatcher watcher = new SourceWatcher(() -> {
        });

        try (WatchService watchService = FileSystems.getDefault().newWatchService()) {
            // 新建目录事件以源根为相对基准：a/drafts 命中排除规则，不得注册 watch key
            watcher.registerRecursively(a, watchService, sources, root);

            Files.writeString(drafts.resolve("x.md"), "X", StandardCharsets.UTF_8);
            assertThat(watchService.poll(1, TimeUnit.SECONDS))
                    .as("a/drafts 命中排除规则，不应注册 watch key").isNull();

            // 正向对照：a 本身已注册，直接写入 a 必须产生事件
            Files.writeString(a.resolve("y.md"), "Y", StandardCharsets.UTF_8);
            assertThat(watchService.poll(5, TimeUnit.SECONDS)).isNotNull();
        }
    }
}
