package com.smallrag.ragmcp.rag.sources;

import com.smallrag.ragmcp.config.RagProperties;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.FileSystems;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.WatchService;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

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

    @Test
    void watcherCloseDuringDebounceDoesNotThrow() throws Exception {
        Path root = Files.createDirectories(tempDir.resolve("notes"));
        RagProperties.Sources sources = new RagProperties.Sources();
        sources.setDirectories(root.toString());
        // 足够长的防抖窗口，保证 close() 落在内层 poll() 期间
        sources.setWatchDebounceSeconds(5);
        CountDownLatch triggered = new CountDownLatch(1);
        SourceWatcher watcher = new SourceWatcher(triggered::countDown);
        AtomicReference<Throwable> uncaught = new AtomicReference<>();
        Thread.UncaughtExceptionHandler original = Thread.getDefaultUncaughtExceptionHandler();
        Thread.setDefaultUncaughtExceptionHandler((thread, error) -> uncaught.set(error));
        try {
            watcher.start(sources);
            Thread watchThread = watcherThread();
            assertThat(watchThread).as("watcher 线程已启动").isNotNull();

            Files.writeString(root.resolve("a.md"), "A", StandardCharsets.UTF_8);
            // 事件已被 take() 取走并进入防抖 poll()；此时关闭 service 模拟关停
            Thread.sleep(500);
            watcher.close();
            watchThread.join(TimeUnit.SECONDS.toMillis(5));

            assertThat(watchThread.isAlive()).as("关闭后 watcher 线程应退出").isFalse();
            assertThat(uncaught.get()).as("防抖窗口内关闭不得抛出未捕获异常").isNull();
            assertThat(triggered.getCount()).as("防抖未结束就关闭，不应触发扫描").isEqualTo(1);
        } finally {
            watcher.close();
            Thread.setDefaultUncaughtExceptionHandler(original);
        }
    }

    private static Thread watcherThread() {
        return Thread.getAllStackTraces().keySet().stream()
                .filter(thread -> "rag-source-watch".equals(thread.getName()))
                .findFirst()
                .orElse(null);
    }
}
