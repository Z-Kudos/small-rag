package com.smallrag.ragmcp.rag.sources;

import com.smallrag.ragmcp.config.RagProperties;
import lombok.extern.slf4j.Slf4j;

import java.io.IOException;
import java.nio.file.ClosedWatchServiceException;
import java.nio.file.FileSystems;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.PathMatcher;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.StandardWatchEventKinds;
import java.nio.file.WatchEvent;
import java.nio.file.WatchKey;
import java.nio.file.WatchService;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.List;
import java.util.Set;
import java.util.concurrent.TimeUnit;

/**
 * 源目录文件系统 watcher：注册 watch key、监听事件并在防抖后触发扫描。
 *
 * <p>从 {@link SourceSyncService} 抽出，行为不变。生命周期由服务的 {@code @PreDestroy}
 * 调用 {@link #close()} 关闭；排除规则始终相对源根目录判定。
 *
 * @author zjk
 */
@Slf4j
final class SourceWatcher {

    private final Runnable onFileChange;
    /** start/close 共用：字段发布与关闭必须原子，避免关闭后 watcher 继续存活。 */
    private final Object lifecycleLock = new Object();

    private volatile WatchService watchService;
    private volatile Thread watchThread;
    private boolean closed;

    /**
     * @param onFileChange 防抖后的扫描触发回调
     */
    SourceWatcher(Runnable onFileChange) {
        this.onFileChange = onFileChange;
    }

    /**
     * 创建 {@link WatchService} 并启动监听；创建失败时只告警。
     *
     * @param sources 源目录配置
     */
    void start(RagProperties.Sources sources) {
        WatchService service;
        try {
            service = FileSystems.getDefault().newWatchService();
        } catch (IOException e) {
            log.warn("文件 watcher 启动失败，将依赖定时/手动扫描: {}", e.toString());
            return;
        }
        start(sources, service);
    }

    /**
     * 注册 watcher 并启动监听线程；失败时关闭传入的 {@link WatchService}，避免 fd 泄漏。
     *
     * @param sources 源目录配置
     * @param service 已创建的 WatchService（失败时由本方法关闭）
     */
    void start(RagProperties.Sources sources, WatchService service) {
        try {
            List<SourceScanner.Root> roots = SourceScanner.resolveRoots(sources);
            for (SourceScanner.Root root : roots) {
                if (Files.isDirectory(root.path())) {
                    registerRecursively(root.path(), service, sources, root.path());
                }
            }
            Thread thread = new Thread(() -> watchLoop(service, sources, roots),
                    "rag-source-watch");
            thread.setDaemon(true);
            // 先发布字段再启动线程：否则并发 close() 可能读到 null，
            // 既不关闭 service 也不中断线程，watcher 在关停后继续存活
            synchronized (lifecycleLock) {
                if (closed) {
                    // 已在关闭之后启动：不再发布线程，直接关闭 service 避免 fd 泄漏
                    closeWatcherService(service);
                    return;
                }
                this.watchService = service;
                this.watchThread = thread;
                thread.start();
            }
            log.info("目录导入文件 watcher 已启动: {} 个目录", roots.size());
        } catch (Exception e) {
            closeWatcherService(service);
            log.warn("文件 watcher 启动失败，将依赖定时/手动扫描: {}", e.toString());
        }
    }

    /**
     * 关闭 watch service 并中断监听线程。
     */
    void close() {
        WatchService service;
        Thread thread;
        synchronized (lifecycleLock) {
            closed = true;
            service = watchService;
            watchService = null;
            thread = watchThread;
            watchThread = null;
        }
        if (service != null) {
            closeWatcherService(service);
        }
        if (thread != null) {
            thread.interrupt();
        }
    }

    /**
     * 递归注册目录及其子目录的 watch key；排除规则始终相对源根目录判定。
     *
     * @param dir        要注册的目录（可以是源根下的新目录）
     * @param service    WatchService
     * @param sources    源目录配置
     * @param sourceRoot 该目录所属的源根目录（用于 relativize）
     */
    void registerRecursively(Path dir, WatchService service,
            RagProperties.Sources sources, Path sourceRoot) {
        Set<PathMatcher> excludes = SourceScanner.compileExcludes(sources.excludeList());
        try {
            Files.walkFileTree(dir, new SimpleFileVisitor<>() {
                @Override
                public FileVisitResult preVisitDirectory(Path visited, BasicFileAttributes attributes) {
                    if (!visited.equals(dir)) {
                        if (sources.isSkipHidden() && SourceScanner.isHidden(visited)) {
                            return FileVisitResult.SKIP_SUBTREE;
                        }
                        if (SourceScanner.isExcluded(sourceRoot.relativize(visited), true, excludes)) {
                            return FileVisitResult.SKIP_SUBTREE;
                        }
                    }
                    try {
                        visited.register(service,
                                StandardWatchEventKinds.ENTRY_CREATE,
                                StandardWatchEventKinds.ENTRY_MODIFY,
                                StandardWatchEventKinds.ENTRY_DELETE);
                    } catch (IOException e) {
                        log.debug("注册文件 watcher 失败: {} ({})", visited, e.toString());
                    }
                    return FileVisitResult.CONTINUE;
                }
            });
        } catch (IOException e) {
            log.warn("注册文件 watcher 目录失败: {} ({})", dir, e.toString());
        }
    }

    private void watchLoop(WatchService service, RagProperties.Sources sources,
            List<SourceScanner.Root> roots) {
        long debounceMillis = Math.max(200L, sources.getWatchDebounceSeconds() * 1000L);
        while (!Thread.currentThread().isInterrupted()) {
            WatchKey key;
            try {
                key = service.take();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return;
            } catch (ClosedWatchServiceException e) {
                return;
            }
            boolean relevant = processWatchKey(key, service, sources, roots);
            if (!relevant) {
                continue;
            }
            // 防抖：把同一批写入/重命名事件合并成一次扫描
            long deadline = System.currentTimeMillis() + debounceMillis;
            while (System.currentTimeMillis() < deadline) {
                try {
                    WatchKey next = service.poll(deadline - System.currentTimeMillis(),
                            TimeUnit.MILLISECONDS);
                    if (next == null) {
                        break;
                    }
                    processWatchKey(next, service, sources, roots);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    return;
                } catch (ClosedWatchServiceException e) {
                    // 防抖窗口内 close()：与 take() 一样安静退出，不打印未捕获异常
                    return;
                }
            }
            onFileChange.run();
        }
    }

    boolean processWatchKey(WatchKey key, WatchService service,
            RagProperties.Sources sources, List<SourceScanner.Root> roots) {
        boolean relevant = false;
        for (WatchEvent<?> event : key.pollEvents()) {
            if (event.kind() == StandardWatchEventKinds.OVERFLOW) {
                // 溢出期间的事件已丢失：重新递归注册，补上溢出期间新建、尚未有 watch key 的目录
                relevant = true;
                for (SourceScanner.Root root : roots) {
                    if (Files.isDirectory(root.path())) {
                        registerRecursively(root.path(), service, sources, root.path());
                    }
                }
                continue;
            }
            Path directory = (Path) key.watchable();
            Path child = directory.resolve((Path) event.context());
            if (sources.isSkipHidden() && SourceScanner.isHidden(child)) {
                continue;
            }
            if (event.kind() == StandardWatchEventKinds.ENTRY_CREATE
                    && Files.isDirectory(child)) {
                // 排除规则相对源根目录：新建目录也必须以所属源根为基准 relativize
                registerRecursively(child, service, sources, sourceRootFor(child, roots));
            }
            // 任何非隐藏文件/目录事件都可能影响索引（含目录整体移入/移出）
            relevant = true;
        }
        key.reset();
        return relevant;
    }

    /**
     * 找到包含指定路径的已配置源根；找不到时退回路径本身（防御性）。
     */
    private static Path sourceRootFor(Path path, List<SourceScanner.Root> roots) {
        for (SourceScanner.Root root : roots) {
            if (path.startsWith(root.path())) {
                return root.path();
            }
        }
        return path;
    }

    private static void closeWatcherService(WatchService service) {
        try {
            service.close();
        } catch (IOException e) {
            log.debug("关闭文件 watcher 失败: {}", e.toString());
        }
    }
}
