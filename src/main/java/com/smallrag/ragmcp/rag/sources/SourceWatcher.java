package com.smallrag.ragmcp.rag.sources;

import com.smallrag.ragmcp.config.RagProperties;
import lombok.extern.slf4j.Slf4j;

import java.io.IOException;
import java.nio.file.ClosedWatchServiceException;
import java.nio.file.FileSystems;
import java.nio.file.FileVisitOption;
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
import java.util.ArrayList;
import java.util.EnumSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.TimeUnit;

/**
 * 源目录文件系统 watcher：注册 watch key、监听事件并在防抖后触发扫描。
 *
 * <p>从 {@link SourceSyncService} 抽出，行为不变。生命周期由服务的 {@code @PreDestroy}
 * 调用 {@link #close()} 关闭；排除规则始终相对源根目录判定。
 *
 * <p><b>已知限制</b>：被监控目录（含源根）删除后其 watch key 失效；根目录之后重建时
 * 父目录未被监控，收不到 {@code ENTRY_CREATE}，watcher 不会自动恢复，依赖定时 / 手动扫描兜底。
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
            List<SourceScanner.Root> watchRoots = new ArrayList<>();
            for (SourceScanner.Root root : roots) {
                Path realRoot = SourceScanner.resolveRealRoot(root);
                if (realRoot == null) {
                    continue;
                }
                // 与扫描同源：链接根按真实目录注册，排除规则相对真实根判定
                watchRoots.add(new SourceScanner.Root(realRoot, root.key()));
                registerRecursively(realRoot, service, sources, realRoot);
            }
            Thread thread = new Thread(() -> watchLoop(service, sources, watchRoots),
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
            log.info("目录导入文件 watcher 已启动: {} 个目录", watchRoots.size());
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
        Set<FileVisitOption> options = sources.isFollowSymlinks()
                ? EnumSet.of(FileVisitOption.FOLLOW_LINKS)
                : EnumSet.noneOf(FileVisitOption.class);
        try {
            Files.walkFileTree(dir, options, Integer.MAX_VALUE, new SimpleFileVisitor<>() {
                @Override
                public FileVisitResult visitFileFailed(Path file, IOException exc) {
                    // 跟随链接时的环或不可访问项：跳过该子树，继续注册其余目录
                    log.debug("遍历文件 watcher 目录失败: {} ({})", file, exc.toString());
                    return FileVisitResult.CONTINUE;
                }

                @Override
                public FileVisitResult preVisitDirectory(Path visited, BasicFileAttributes attributes) {
                    // 源根自身总是注册；其余目录（含运行时新建目录作为 dir 传入）都要过
                    // 隐藏 / 排除检查，否则 node_modules/ 等被排除目录自身也会被注册
                    if (!visited.equals(sourceRoot)) {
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
        try {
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
            if (!key.reset()) {
                // 目录已删除/不可访问：该 key 永久失效，watcher 对根目录重建不再敏感（见类注释）
                log.debug("watch key 已失效，停止监听该目录: {}", key.watchable());
            }
        } catch (ClosedWatchServiceException e) {
            // close() 与事件处理竞态（register / pollEvents / reset）：与 take()/poll() 一样安静退出
            return false;
        }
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
