package com.smallrag.ragmcp.rag.sources;

import com.smallrag.ragmcp.config.RagProperties;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileSystems;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardWatchEventKinds;
import java.nio.file.WatchEvent;
import java.nio.file.WatchKey;
import java.nio.file.WatchService;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * @author zjk
 */
class SourceWatcherTest {

    @TempDir
    Path tempDir;

    /**
     * 用例开始前的 watcher 线程快照：本类只认“本用例新建”的线程，不再按名字全局
     * findFirst——并行执行时别的用例的 watcher 同名存在会误判到旧线程（F-10-10）。
     */
    private final Set<Thread> watcherThreadsBefore = new HashSet<>();

    @BeforeEach
    void snapshotWatcherThreads() {
        watcherThreadsBefore.clear();
        watcherThreadsBefore.addAll(currentWatcherThreads());
    }

    /** 本用例新建的 watcher 线程（当前存活集合减去开始前快照）。 */
    private Set<Thread> newWatcherThreads() {
        Set<Thread> fresh = currentWatcherThreads();
        fresh.removeAll(watcherThreadsBefore);
        return fresh;
    }

    /** 等待并返回本用例新建的 watcher 线程；不是按名字全局取第一条。 */
    private Thread awaitNewWatcherThread() throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (System.nanoTime() < deadline) {
            Set<Thread> fresh = newWatcherThreads();
            if (!fresh.isEmpty()) {
                return fresh.iterator().next();
            }
            Thread.sleep(5);
        }
        throw new AssertionError("本用例未启动新的 watcher 线程");
    }

    @AfterEach
    void awaitWatcherThreadExit() throws InterruptedException {
        // 只 join 本用例新建的线程：已退出者 join 立即返回，存活者等到真正退出
        for (Thread thread : newWatcherThreads()) {
            thread.join(TimeUnit.SECONDS.toMillis(5));
            assertThat(thread.isAlive()).as("watcher 线程必须在用例结束后退出").isFalse();
        }
    }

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
        try {
            watcher.start(sources);
            Thread watchThread = awaitNewWatcherThread();
            // 只挂在该线程上：不修改全局默认处理器，避免并行测试互相干扰
            watchThread.setUncaughtExceptionHandler((thread, error) -> uncaught.set(error));

            Files.writeString(root.resolve("a.md"), "A", StandardCharsets.UTF_8);
            // 确定性等待线程进入防抖 poll() 的限时等待，而不是 sleep 猜时机
            awaitTimedWaiting(watchThread);
            watcher.close();
            watchThread.join(TimeUnit.SECONDS.toMillis(5));

            assertThat(watchThread.isAlive()).as("关闭后 watcher 线程应退出").isFalse();
            assertThat(uncaught.get()).as("防抖窗口内关闭不得抛出未捕获异常").isNull();
            assertThat(triggered.getCount()).as("防抖未结束就关闭，不应触发扫描").isEqualTo(1);
        } finally {
            watcher.close();
        }
    }

    /** 轮询等待线程进入 TIMED_WAITING：防抖 poll(timeout) 是该线程唯一的限时等待点。 */
    private static void awaitTimedWaiting(Thread thread) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (System.nanoTime() < deadline) {
            if (thread.getState() == Thread.State.TIMED_WAITING) {
                return;
            }
            Thread.sleep(5);
        }
        assertThat(thread.getState()).as("watcher 应进入防抖 poll 的限时等待").isEqualTo(Thread.State.TIMED_WAITING);
    }

    @Test
    void overflowReRegistersConfiguredRoots() throws Exception {
        Path root = Files.createDirectories(tempDir.resolve("notes"));
        RagProperties.Sources sources = new RagProperties.Sources();
        SourceWatcher watcher = new SourceWatcher(() -> {
        });
        WatchKey key = mock(WatchKey.class);
        WatchEvent<?> overflow = mock(WatchEvent.class);
        doReturn(StandardWatchEventKinds.OVERFLOW).when(overflow).kind();
        when(key.pollEvents()).thenReturn(List.of(overflow));
        when(key.reset()).thenReturn(true);
        try (WatchService service = FileSystems.getDefault().newWatchService()) {
            // 溢出“期间”新建的目录尚未注册 watch key
            Path newDir = Files.createDirectories(root.resolve("newdir"));

            boolean relevant = watcher.processWatchKey(key, service, sources,
                    List.of(new SourceScanner.Root(root, "notes")));

            assertThat(relevant).isTrue();
            // 重新递归注册后，新目录里的变化必须能被感知
            Files.writeString(newDir.resolve("x.md"), "X", StandardCharsets.UTF_8);
            assertThat(service.poll(5, TimeUnit.SECONDS))
                    .as("OVERFLOW 后应重新注册已配置根，补上新建目录").isNotNull();
        }
    }

    @Test
    void symlinkedRootWatchesTargetDirectory() throws Exception {
        Path real = Files.createDirectories(tempDir.resolve("real-notes"));
        Path link = tempDir.resolve("notes-link");
        try {
            Files.createSymbolicLink(link, real);
        } catch (UnsupportedOperationException | IOException e) {
            org.junit.jupiter.api.Assumptions.assumeTrue(false, "平台不支持符号链接: " + e);
        }
        RagProperties.Sources sources = new RagProperties.Sources();
        sources.setDirectories(link.toString());
        sources.setWatchDebounceSeconds(0);
        CountDownLatch triggered = new CountDownLatch(1);
        SourceWatcher watcher = new SourceWatcher(triggered::countDown);
        try {
            watcher.start(sources);

            Files.writeString(real.resolve("a.md"), "A", StandardCharsets.UTF_8);

            assertThat(triggered.await(5, TimeUnit.SECONDS))
                    .as("链接根必须按真实目录注册 watch key").isTrue();
        } finally {
            watcher.close();
        }
    }

    @Test
    void symlinkedDirectoryInsideRootIsWatchedWhenFollowingSymlinks() throws Exception {
        Path root = Files.createDirectories(tempDir.resolve("notes"));
        Path external = Files.createDirectories(tempDir.resolve("external-notes"));
        try {
            Files.createSymbolicLink(root.resolve("linked"), external);
        } catch (UnsupportedOperationException | IOException e) {
            org.junit.jupiter.api.Assumptions.assumeTrue(false, "平台不支持符号链接: " + e);
        }
        RagProperties.Sources sources = new RagProperties.Sources();
        sources.setDirectories(root.toString());
        sources.setFollowSymlinks(true);
        sources.setWatchDebounceSeconds(0);
        CountDownLatch triggered = new CountDownLatch(1);
        SourceWatcher watcher = new SourceWatcher(triggered::countDown);
        try {
            watcher.start(sources);

            // 扫描会跟随根内链接目录导入文件，watcher 也必须注册该真实目录
            Files.writeString(external.resolve("a.md"), "A", StandardCharsets.UTF_8);

            assertThat(triggered.await(5, TimeUnit.SECONDS))
                    .as("follow-symlinks=true 时根内链接目录必须被监听").isTrue();
        } finally {
            watcher.close();
        }
    }

    @Test
    void startAfterCloseDoesNotLeakWatchService() throws Exception {
        Path root = Files.createDirectories(tempDir.resolve("notes"));
        RagProperties.Sources sources = new RagProperties.Sources();
        sources.setDirectories(root.toString());
        SourceWatcher watcher = new SourceWatcher(() -> {
        });
        WatchService service = mock(WatchService.class);
        watcher.close();

        watcher.start(sources, service);

        // 关闭是终态：之后的 start 不得留下线程，并应关闭传入的 service
        // （只断言本用例没有新建线程，不受其他同名线程存活影响，F-10-10）
        verify(service).close();
        assertThat(newWatcherThreads()).isEmpty();
    }

    @Test
    void excludedDirectoryIsNotRegisteredWhenCreatedAtRuntime() throws Exception {
        Path root = Files.createDirectories(tempDir.resolve("notes"));
        Path excluded = Files.createDirectories(root.resolve("node_modules"));
        RagProperties.Sources sources = new RagProperties.Sources();
        sources.setExclude("node_modules/**");
        SourceWatcher watcher = new SourceWatcher(() -> {
        });

        try (WatchService watchService = FileSystems.getDefault().newWatchService()) {
            // 运行时新建目录以 child 自身作为 dir 传入：被排除目录不得注册 watch key
            watcher.registerRecursively(excluded, watchService, sources, root);

            Files.writeString(excluded.resolve("x.md"), "X", StandardCharsets.UTF_8);
            assertThat(watchService.poll(1, TimeUnit.SECONDS))
                    .as("node_modules 命中排除规则，不应注册 watch key").isNull();
        }
    }

    @Test
    void processWatchKeySwallowsClosedServiceDuringDirectoryRegister() throws Exception {
        Path root = Files.createDirectories(tempDir.resolve("notes"));
        Path newDir = Files.createDirectories(root.resolve("newdir"));
        RagProperties.Sources sources = new RagProperties.Sources();
        SourceWatcher watcher = new SourceWatcher(() -> {
        });
        WatchKey key = mock(WatchKey.class);
        WatchEvent<?> create = mock(WatchEvent.class);
        doReturn(StandardWatchEventKinds.ENTRY_CREATE).when(create).kind();
        doReturn(newDir.getFileName()).when(create).context();
        when(key.pollEvents()).thenReturn(List.of(create));
        when(key.watchable()).thenReturn(root);
        WatchService service = FileSystems.getDefault().newWatchService();
        service.close();

        // 关停竞态：close() 之后处理“新建目录”事件，register 抛 ClosedWatchServiceException，
        // 处理路径必须像 take()/poll() 一样安静退出，而不是让 watcher 线程死于未捕获异常
        assertThatCode(() -> watcher.processWatchKey(key, service, sources,
                List.of(new SourceScanner.Root(root, "notes")))).doesNotThrowAnyException();
    }

    private static Set<Thread> currentWatcherThreads() {
        Set<Thread> threads = new HashSet<>();
        for (Thread thread : Thread.getAllStackTraces().keySet()) {
            if ("rag-source-watch".equals(thread.getName()) && thread.isAlive()) {
                threads.add(thread);
            }
        }
        return threads;
    }
}
