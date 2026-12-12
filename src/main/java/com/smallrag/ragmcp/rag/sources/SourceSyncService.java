package com.smallrag.ragmcp.rag.sources;

import com.smallrag.ragmcp.config.RagProperties;
import com.smallrag.ragmcp.rag.IndexActivityGuard;
import com.smallrag.ragmcp.rag.RagService;
import com.smallrag.ragmcp.rag.archive.ArchivedDocumentSummary;
import com.smallrag.ragmcp.rag.archive.DocumentArchive;
import jakarta.annotation.PreDestroy;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Service;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.ClosedWatchServiceException;
import java.nio.file.FileSystems;
import java.nio.file.FileVisitOption;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.PathMatcher;
import java.nio.file.Paths;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.StandardWatchEventKinds;
import java.nio.file.WatchEvent;
import java.nio.file.WatchKey;
import java.nio.file.WatchService;
import java.nio.file.attribute.BasicFileAttributes;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.EnumSet;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

/**
 * 多目录 Markdown 源文件的自动导入。
 *
 * <p>扫描 {@code rag.sources.directories} 下的 Markdown 文件，按“根目录标签 + 相对路径”
 * 生成确定性文档 id，调用 {@link RagService#upsert} 完成解析、切分、Embedding 与归档。
 * 同一文件重复扫描不会产生重复文档；内容未变化时直接跳过。
 *
 * <p>目录条目支持 {@code label=/absolute/path} 形式；label 是稳定的文档 id 命名空间，
 * 目录移动时只要 label 不变，文档 id 就不变。不写 label 时默认取目录名。
 *
 * <p>触发方式：
 * <ul>
 *   <li>启动后扫描（{@code scan-on-startup}）；</li>
 *   <li>定时扫描（{@code scan-interval-seconds}，{@code <= 0} 关闭）；</li>
 *   <li>文件系统 watcher（{@code watch-enabled}，带防抖）；</li>
 *   <li>MCP {@code rag_sync_sources} 异步触发，{@code rag_sync_status} 轮询；</li>
 *   <li>{@code max-files-per-scan} / {@code max-file-bytes} 限制单轮工作量。</li>
 * </ul>
 *
 * <p>增量判断：先比 mtime + size，再比 SHA-256；只有内容变化才重新切分。
 * 状态文件丢失时从归档元数据重建；最坏情况是多一次幂等重建。手动删除的文档会留下
 * 墓碑，源文件内容不变时不会被自动重新导入。
 *
 * <p>与重建任务通过 {@link IndexActivityGuard} 互斥：重建运行中不做目录导入，
 * 目录导入运行中也不接受新的重建任务。
 *
 * @author zjk
 */
@Service
@Slf4j
public class SourceSyncService {

    static final String ACTIVITY_LABEL = IndexActivityGuard.SOURCES;
    static final String META_SOURCE_KEY = "source_key";
    static final String META_SOURCE_ROOT = "source_root";
    static final String META_SOURCE_ROOT_PATH = "source_root_path";
    static final String META_SOURCE_FILE = "source_file";
    static final String META_SOURCE_PATH = "source_path";
    static final String META_SOURCE_SIZE = "source_size";
    static final String META_SOURCE_MTIME = "source_mtime";
    static final String META_SOURCE_SHA256 = "source_sha256";

    private final RagService ragService;
    private final DocumentArchive documentArchive;
    private final RagProperties properties;
    private final SourceStateStore stateStore;
    private final IndexActivityGuard activity;
    private final ScheduledExecutorService scheduler;
    private final Object runLock = new Object();

    private volatile boolean running;
    private volatile boolean queued;
    private volatile boolean pendingScan;
    private volatile boolean pendingForce;
    private volatile Summary lastRun;
    private volatile String lastError;
    private volatile String lastTrigger;
    private volatile WatchService watchService;
    private volatile Thread watchThread;

    public SourceSyncService(RagService ragService, DocumentArchive documentArchive,
            RagProperties properties, SourceStateStore stateStore, IndexActivityGuard activity) {
        this.ragService = ragService;
        this.documentArchive = documentArchive;
        this.properties = properties;
        this.stateStore = stateStore;
        this.activity = activity;
        this.scheduler = Executors.newSingleThreadScheduledExecutor(runnable -> {
            Thread thread = new Thread(runnable, "rag-source-sync");
            thread.setDaemon(true);
            return thread;
        });
    }

    /**
     * @return 是否启用目录导入
     */
    public boolean isEnabled() {
        RagProperties.Sources sources = properties.getSources();
        return sources.isEnabled() && !sources.directoryList().isEmpty();
    }

    /**
     * @return 当前状态与最近一次扫描统计
     */
    public Status status() {
        RagProperties.Sources sources = properties.getSources();
        return new Status(isEnabled(), running, queued, sources.directoryList(),
                sources.getScanIntervalSeconds(), lastTrigger, lastError, lastRun);
    }

    /**
     * 立即执行一次增量扫描（同步）。供定时任务与测试使用；MCP 手动触发使用
     * {@link #syncAsync(boolean)} 避免客户端超时。
     *
     * @param force true 时忽略文件指纹，重新切分并建立索引
     * @return 本次扫描统计
     * @throws IllegalStateException 目录导入未启用、归档不可用或有其他索引任务在运行
     */
    public Summary sync(boolean force) {
        if (!isEnabled()) {
            throw new IllegalStateException(
                    "目录导入未启用（rag.sources.enabled=false 或未配置 rag.sources.directories）");
        }
        if (!documentArchive.isEnabled()) {
            throw new IllegalStateException("原始文档归档不可用，无法执行目录导入");
        }
        Optional<IndexActivityGuard.Lease> lease = activity.tryAcquire(ACTIVITY_LABEL);
        if (lease.isEmpty()) {
            throw new IllegalStateException("其他索引任务正在执行，请稍后重试: "
                    + activity.owner().orElse("unknown"));
        }

        running = true;
        lastError = null;
        String startedAt = Instant.now().toString();
        long startedNanos = System.nanoTime();
        try {
            Summary summary = doSync(force, startedAt, startedNanos);
            lastRun = summary;
            return summary;
        } catch (RuntimeException e) {
            lastError = rootMessage(e);
            throw e;
        } finally {
            running = false;
            activity.release(lease.get());
            // 保存并恢复调用线程的中断状态：本轮循环里的中断检查不应吞掉调用方（如关停）的中断
            boolean interrupted = Thread.interrupted();
            if (pendingScan) {
                pendingScan = false;
                scheduleScan("补扫");
            }
            if (interrupted) {
                Thread.currentThread().interrupt();
            }
        }
    }

    /**
     * 异步触发一次增量扫描，立即返回；用 {@link #status()} 查询进度与结果。
     *
     * @param force true 时忽略文件指纹
     * @return 受理结果；已有扫描运行/排队时 {@code accepted=false}
     */
    public Accepted syncAsync(boolean force) {
        if (!isEnabled()) {
            throw new IllegalStateException(
                    "目录导入未启用（rag.sources.enabled=false 或未配置 rag.sources.directories）");
        }
        if (!documentArchive.isEnabled()) {
            throw new IllegalStateException("原始文档归档不可用，无法执行目录导入");
        }
        String runId = UUID.randomUUID().toString();
        if (!scheduleScan("手动", force)) {
            return new Accepted(false, runId, "目录导入已在运行或排队，请稍后用 rag_sync_status 查询");
        }
        return new Accepted(true, runId, "已提交，请用 rag_sync_status 查询进度");
    }

    /**
     * 从增量状态中移除指定文档并留下墓碑：源文件内容不变时不再自动重新导入。
     *
     * <p>MCP 手动删除导入文档后调用；文件内容变化后墓碑失效，会重新导入。
     *
     * @param documentId 文档 id
     */
    public void removeFromState(String documentId) {
        if (documentId == null || documentId.isBlank()) {
            return;
        }
        try {
            SourceStateStore.Snapshot snapshot = stateStore.load();
            if (!snapshot.present()) {
                // 状态文件丢失时从归档重建会丢掉墓碑：直接扫描源目录反查文件指纹
                removeFromStateWithoutState(documentId);
                return;
            }
            Map<String, SourceStateStore.FileState> files =
                    new LinkedHashMap<>(snapshot.state().files());
            Map<String, SourceStateStore.IgnoredFile> ignored =
                    new LinkedHashMap<>(snapshot.state().ignored());
            String matchedKey = null;
            SourceStateStore.FileState matched = null;
            for (Map.Entry<String, SourceStateStore.FileState> entry : files.entrySet()) {
                if (documentId.equals(entry.getValue().documentId())) {
                    matchedKey = entry.getKey();
                    matched = entry.getValue();
                    break;
                }
            }
            if (matched == null) {
                return;
            }
            files.remove(matchedKey);
            ignored.put(matchedKey, new SourceStateStore.IgnoredFile(
                    matched.documentId(), matched.root(), matched.rootPath(), matched.file(),
                    matched.size(), matched.modifiedMillis(), matched.sha256()));
            stateStore.save(new SourceStateStore.State(files, ignored));
            log.info("已为手动删除的导入文档留下墓碑: docId={}, file={}", documentId, matched.file());
        } catch (Exception e) {
            log.warn("从目录导入状态移除文档失败: docId={}, 原因={}", documentId, e.toString());
        }
    }

    /**
     * 状态文件缺失时的墓碑：扫描已配置源根，按 {@link #documentIdFor} 反查文档对应的源文件，
     * 命中即以其当前指纹写入新状态；找不到只告警（不阻断手动删除）。
     */
    private void removeFromStateWithoutState(String documentId) {
        RagProperties.Sources sources = properties.getSources();
        List<Root> roots = resolveRoots(sources);
        List<Candidate> candidates = new ArrayList<>();
        Set<Path> seenPaths = new HashSet<>();
        Set<String> seenKeys = new HashSet<>();
        Set<String> partialRoots = new HashSet<>();
        for (Root root : roots) {
            if (!Files.isDirectory(root.path())) {
                continue;
            }
            walk(root, sources, candidates, seenPaths, seenKeys, partialRoots);
        }
        for (Candidate candidate : candidates) {
            if (!documentId.equals(documentIdFor(candidate.rootKey(), candidate.file()))) {
                continue;
            }
            try {
                BasicFileAttributes attributes = Files.readAttributes(
                        candidate.path(), BasicFileAttributes.class);
                long size = attributes.size();
                long modified = attributes.lastModifiedTime().toMillis();
                // 流式摘要：此路径不经过 max-file-bytes 限流，不能把整个文件读进内存
                String sha256 = sha256(candidate.path());
                SourceStateStore.IgnoredFile tombstone = new SourceStateStore.IgnoredFile(
                        documentId, candidate.rootKey(), candidate.rootPath(), candidate.file(),
                        size, modified, sha256);
                // 复查、合并与保存必须在 stateStore 监视器内完成（其方法均以实例为监视器）：
                // 否则并发同步可能恰好落在复查 load 与 save 之间，用更早快照覆盖墓碑。
                // 残余：并发的 doSync 若已基于更早快照、在我们的 save 之后才落盘，仍可能覆盖墓碑；
                // 后果是下一轮重新导入该文件，不是数据丢失。
                synchronized (stateStore) {
                    SourceStateStore.Snapshot latest = stateStore.load();
                    SourceStateStore.State state;
                    if (latest.present()) {
                        Map<String, SourceStateStore.FileState> files =
                                new LinkedHashMap<>(latest.state().files());
                        Map<String, SourceStateStore.IgnoredFile> ignored =
                                new LinkedHashMap<>(latest.state().ignored());
                        files.remove(candidate.key());
                        ignored.put(candidate.key(), tombstone);
                        state = new SourceStateStore.State(files, ignored);
                    } else {
                        state = new SourceStateStore.State(Map.of(),
                                Map.of(candidate.key(), tombstone));
                    }
                    stateStore.save(state);
                }
                log.info("目录导入状态缺失，已按源文件指纹留下墓碑: docId={}, file={}",
                        documentId, candidate.file());
            } catch (Exception e) {
                log.warn("目录导入状态缺失且读取源文件失败，无法留下墓碑: docId={}, file={}, 原因={}",
                        documentId, candidate.file(), e.toString());
            }
            return;
        }
        log.warn("目录导入状态缺失，未在已配置源目录中找到文档对应的源文件，无法留下墓碑: docId={}",
                documentId);
    }

    /**
     * 应用就绪后启动首次扫描、定时扫描与文件 watcher；排在重建任务自动续接之后。
     */
    @EventListener(ApplicationReadyEvent.class)
    @Order(100)
    public void onApplicationReady() {
        if (!isEnabled()) {
            log.info("目录导入未启用");
            return;
        }
        if (!documentArchive.isEnabled()) {
            log.warn("原始文档归档不可用，目录导入不会自动启动");
            return;
        }
        RagProperties.Sources sources = properties.getSources();
        if (sources.isScanOnStartup()) {
            scheduleScan("启动");
        }
        if (sources.getScanIntervalSeconds() > 0) {
            long interval = sources.getScanIntervalSeconds();
            scheduler.scheduleWithFixedDelay(() -> scheduleScan("定时"),
                    interval, interval, TimeUnit.SECONDS);
            log.info("目录导入已启用: {} 个目录, 每 {} 秒扫描一次",
                    sources.directoryList().size(), interval);
        }
        if (sources.isWatchEnabled()) {
            startWatcher(sources);
        }
    }

    @PreDestroy
    void shutdown() {
        scheduler.shutdownNow();
        closeWatcher();
    }

    private boolean scheduleScan(String trigger) {
        return scheduleScan(trigger, false);
    }

    private boolean scheduleScan(String trigger, boolean force) {
        synchronized (runLock) {
            if (running || queued) {
                pendingScan = true;
                if (force) {
                    pendingForce = true;
                }
                log.debug("目录导入已在运行/排队，{} 触发将在本轮后补扫", trigger);
                return false;
            }
            queued = true;
            // 或运算保留：运行中 syncAsync(true) 已登记的 force 升级不得被补扫的 false 冲掉
            pendingForce = pendingForce || force;
        }
        lastTrigger = trigger;
        try {
            scheduler.execute(() -> {
                boolean scanForce;
                synchronized (runLock) {
                    queued = false;
                    scanForce = pendingForce;
                    pendingForce = false;
                }
                runScheduled(trigger, scanForce);
            });
        } catch (RejectedExecutionException e) {
            synchronized (runLock) {
                queued = false;
            }
            log.debug("目录导入调度器已关闭，忽略 {} 触发", trigger);
            return false;
        }
        return true;
    }

    private void runScheduled(String trigger, boolean force) {
        try {
            Summary summary = sync(force);
            log.info("{}目录导入完成: {}", trigger, summary);
        } catch (Exception e) {
            log.warn("{}目录导入失败: {}", trigger, e.toString());
        }
    }

    private Summary doSync(boolean force, String startedAt, long startedNanos) {
        RagProperties.Sources sources = properties.getSources();
        List<Root> roots = resolveRoots(sources);
        List<Candidate> candidates = new ArrayList<>();
        Set<Path> seenPaths = new HashSet<>();
        Set<String> seenKeys = new HashSet<>();
        Set<String> scannedRoots = new HashSet<>();
        Set<String> partialRoots = new HashSet<>();
        Set<String> configuredLabels = new HashSet<>();
        for (Root root : roots) {
            configuredLabels.add(root.key());
        }

        for (Root root : roots) {
            if (!Files.isDirectory(root.path())) {
                log.warn("源目录不存在或不是目录，跳过: {} (label={})",
                        root.path(), root.key());
                continue;
            }
            String rootPath = root.path().toString();
            scannedRoots.add(rootPath);
            walk(root, sources, candidates, seenPaths, seenKeys, partialRoots);
        }
        candidates.sort(Comparator.comparing(Candidate::key));

        SourceStateStore.Snapshot snapshot = loadState();
        Map<String, SourceStateStore.FileState> files =
                new LinkedHashMap<>(snapshot.state().files());
        Map<String, SourceStateStore.IgnoredFile> ignored =
                new LinkedHashMap<>(snapshot.state().ignored());
        int indexed = 0;
        int updated = 0;
        int skipped = 0;
        int failed = 0;
        int deleted = 0;
        int processed = 0;
        boolean truncated = false;
        int limit = force ? 0 : Math.max(0, sources.getMaxFilesPerScan());

        for (Candidate candidate : candidates) {
            if (!activity.isHeldBy(ACTIVITY_LABEL)) {
                // 进程内活动锁已被释放/接管（看门狗撤销或关停）时立即停止，避免双写
                throw new IllegalStateException("索引活动锁已丢失，停止目录导入");
            }
            if (limit > 0 && processed >= limit) {
                truncated = true;
                break;
            }
            if (Thread.currentThread().isInterrupted()) {
                truncated = true;
                log.warn("目录导入被中断，剩余文件留到下一轮");
                break;
            }
            try {
                BasicFileAttributes attributes = Files.readAttributes(
                        candidate.path(), BasicFileAttributes.class);
                long size = attributes.size();
                long modified = attributes.lastModifiedTime().toMillis();
                SourceStateStore.FileState known = files.get(candidate.key());
                SourceStateStore.IgnoredFile tombstone = ignored.get(candidate.key());

                boolean sameStamp = (known != null
                        && known.size() == size && known.modifiedMillis() == modified)
                        || (tombstone != null
                        && tombstone.size() == size && tombstone.modifiedMillis() == modified);
                if (!force && sameStamp) {
                    skipped++;
                    continue;
                }
                if (sources.getMaxFileBytes() > 0 && size > sources.getMaxFileBytes()) {
                    skipped++;
                    log.warn("跳过超过大小上限的源文件: {} ({} > {} bytes)",
                            candidate.path(), size, sources.getMaxFileBytes());
                    continue;
                }

                byte[] bytes = Files.readAllBytes(candidate.path());
                String sha256 = sha256(bytes);
                if (!force && known != null && sha256.equals(known.sha256())) {
                    // 内容未变，只更新时间戳，避免下一轮反复读取
                    files.put(candidate.key(), new SourceStateStore.FileState(
                            known.documentId(), candidate.rootKey(), candidate.rootPath(),
                            candidate.file(), size, modified, sha256, Instant.now().toString()));
                    skipped++;
                    continue;
                }
                if (!force && tombstone != null && sha256.equals(tombstone.sha256())) {
                    // 手动删除后源文件未变：保持删除状态，只更新墓碑时间戳
                    ignored.put(candidate.key(), new SourceStateStore.IgnoredFile(
                            tombstone.documentId(), candidate.rootKey(), candidate.rootPath(),
                            candidate.file(), size, modified, sha256));
                    skipped++;
                    continue;
                }
                String text = new String(bytes, StandardCharsets.UTF_8);
                if (text.startsWith("\uFEFF")) {
                    text = text.substring(1);
                }
                if (text.isBlank()) {
                    if (known != null) {
                        // 已索引文件被清空：删除旧向量与归档并移除状态，避免旧内容继续可检索
                        ragService.delete(known.documentId());
                        files.remove(candidate.key());
                        deleted++;
                        log.info("源文件已清空，索引已清理: {}", candidate.file());
                    } else {
                        // 先判空白再摘墓碑：已墓碑文件变空时保留墓碑，避免空文件被当新文件反复尝试
                        skipped++;
                        log.debug("跳过空白源文件: {}", candidate.path());
                    }
                    continue;
                }
                if (tombstone != null) {
                    ignored.remove(candidate.key());
                }

                String documentId = known != null
                        ? known.documentId()
                        : (tombstone != null
                        ? tombstone.documentId()
                        : documentIdFor(candidate.rootKey(), candidate.file()));
                boolean existed = known != null || documentArchive.find(documentId).isPresent();
                Map<String, String> metadata = buildMetadata(sources, candidate, size, modified, sha256);
                ragService.upsert(documentId, text, metadata);
                files.put(candidate.key(), new SourceStateStore.FileState(
                        documentId, candidate.rootKey(), candidate.rootPath(),
                        candidate.file(), size, modified, sha256, Instant.now().toString()));
                if (existed) {
                    updated++;
                } else {
                    indexed++;
                }
                processed++;
            } catch (Exception e) {
                failed++;
                log.warn("导入源文件失败，将在下一轮重试: {} ({})", candidate.path(), e.toString());
            }
        }

        if (sources.isDeleteMissing()) {
            // 空根保护：某根本轮成功扫描但 0 个候选、而状态中仍有该根条目时，跳过该根删除。
            // 典型场景是 bind mount 失败（Docker 会创建空目录），整根删除不可恢复。
            Map<String, Integer> candidatesByRoot = new LinkedHashMap<>();
            for (Candidate candidate : candidates) {
                candidatesByRoot.merge(candidate.rootPath(), 1, Integer::sum);
            }
            Map<String, Integer> stateByRoot = new LinkedHashMap<>();
            for (SourceStateStore.FileState state : files.values()) {
                stateByRoot.merge(state.rootPath(), 1, Integer::sum);
            }
            Set<String> emptyRoots = new HashSet<>();
            for (String rootPath : stateByRoot.keySet()) {
                if (!scannedRoots.contains(rootPath) || partialRoots.contains(rootPath)) {
                    continue;
                }
                if (candidatesByRoot.getOrDefault(rootPath, 0) > 0) {
                    continue;
                }
                emptyRoots.add(rootPath);
                log.warn("源根目录为空，跳过 delete-missing（可能是挂载失败）: {}", rootPath);
            }
            Iterator<Map.Entry<String, SourceStateStore.FileState>> iterator =
                    files.entrySet().iterator();
            while (iterator.hasNext()) {
                Map.Entry<String, SourceStateStore.FileState> entry = iterator.next();
                SourceStateStore.FileState state = entry.getValue();
                if (!scannedRoots.contains(state.rootPath())
                        || partialRoots.contains(state.rootPath())
                        || emptyRoots.contains(state.rootPath())) {
                    continue;
                }
                if (seenKeys.contains(entry.getKey())) {
                    continue;
                }
                try {
                    ragService.delete(state.documentId());
                    iterator.remove();
                    deleted++;
                    log.info("源文件已删除，索引已清理: {}", state.file());
                } catch (Exception e) {
                    failed++;
                    log.warn("删除已消失源文件的索引失败: {} ({})", state.file(), e.toString());
                }
            }
        }

        if (sources.isDeleteOrphanRoots()) {
            Iterator<Map.Entry<String, SourceStateStore.FileState>> iterator =
                    files.entrySet().iterator();
            while (iterator.hasNext()) {
                Map.Entry<String, SourceStateStore.FileState> entry = iterator.next();
                SourceStateStore.FileState state = entry.getValue();
                if (configuredLabels.contains(state.root())) {
                    continue;
                }
                try {
                    ragService.delete(state.documentId());
                    iterator.remove();
                    deleted++;
                    log.info("根目录已从配置移除，索引已清理: label={}, file={}",
                            state.root(), state.file());
                } catch (Exception e) {
                    failed++;
                    log.warn("删除已移除根目录的索引失败: label={}, file={} ({})",
                            state.root(), state.file(), e.toString());
                }
            }
            ignored.entrySet().removeIf(entry ->
                    !configuredLabels.contains(entry.getValue().root()));
        }

        // 源文件已消失的墓碑可以丢弃；文件重新出现时按新文件导入
        ignored.entrySet().removeIf(entry -> {
            SourceStateStore.IgnoredFile tombstone = entry.getValue();
            return scannedRoots.contains(tombstone.rootPath())
                    && !partialRoots.contains(tombstone.rootPath())
                    && !seenKeys.contains(entry.getKey());
        });

        try {
            stateStore.save(new SourceStateStore.State(files, ignored));
        } catch (Exception e) {
            failed++;
            log.warn("保存目录导入状态失败: {}", e.toString());
        }

        long durationMs = Duration.ofNanos(System.nanoTime() - startedNanos).toMillis();
        String finishedAt = Instant.now().toString();
        Summary summary = new Summary(startedAt, finishedAt, durationMs, scannedRoots.size(),
                candidates.size(), indexed, updated, skipped, deleted, failed, truncated);
        log.info("目录导入完成: 发现={}, 新增={}, 更新={}, 跳过={}, 删除={}, 失败={}, 截断={}",
                candidates.size(), indexed, updated, skipped, deleted, failed, truncated);
        return summary;
    }

    private SourceStateStore.Snapshot loadState() {
        SourceStateStore.Snapshot snapshot = stateStore.load();
        if (snapshot.present()) {
            return snapshot;
        }
        Map<String, SourceStateStore.FileState> files = new LinkedHashMap<>();
        for (ArchivedDocumentSummary document : documentArchive.listSummaries()) {
            Map<String, String> metadata = document.metadata();
            if (metadata == null) {
                continue;
            }
            String root = metadata.get(META_SOURCE_ROOT);
            String rootPath = metadata.get(META_SOURCE_ROOT_PATH);
            String file = metadata.get(META_SOURCE_FILE);
            String sha256 = metadata.get(META_SOURCE_SHA256);
            if (root == null || file == null || sha256 == null) {
                continue;
            }
            if (rootPath == null || rootPath.isBlank()) {
                // 旧版元数据：source_root 存的是绝对路径
                rootPath = root;
                root = defaultLabel(Path.of(root));
            }
            long size = parseLong(metadata.get(META_SOURCE_SIZE));
            long modified = parseLong(metadata.get(META_SOURCE_MTIME));
            if (size < 0 || modified < 0) {
                continue;
            }
            String key = key(root, file);
            files.put(key, new SourceStateStore.FileState(
                    document.documentId(), root, rootPath, file, size, modified, sha256,
                    document.updatedAt()));
        }
        if (!files.isEmpty()) {
            log.info("从归档重建目录导入状态: {} 篇", files.size());
        }
        return new SourceStateStore.Snapshot(new SourceStateStore.State(files, Map.of()), false);
    }

    private void walk(Root root, RagProperties.Sources sources, List<Candidate> candidates,
            Set<Path> seenPaths, Set<String> seenKeys, Set<String> partialRoots) {
        Set<FileVisitOption> options = sources.isFollowSymlinks()
                ? EnumSet.of(FileVisitOption.FOLLOW_LINKS)
                : EnumSet.noneOf(FileVisitOption.class);
        Set<PathMatcher> excludes = compileExcludes(sources.excludeList());
        Set<String> extensions = new HashSet<>(sources.extensionList());
        String rootPath = root.path().toString();

        try {
            Files.walkFileTree(root.path(), options, Integer.MAX_VALUE, new SimpleFileVisitor<>() {
                @Override
                public FileVisitResult preVisitDirectory(Path dir, BasicFileAttributes attributes) {
                    if (!dir.equals(root.path())) {
                        if (sources.isSkipHidden() && isHidden(dir)) {
                            return FileVisitResult.SKIP_SUBTREE;
                        }
                        if (isExcluded(root.path().relativize(dir), true, excludes)) {
                            return FileVisitResult.SKIP_SUBTREE;
                        }
                    }
                    return FileVisitResult.CONTINUE;
                }

                @Override
                public FileVisitResult visitFile(Path path, BasicFileAttributes attributes) {
                    if (!attributes.isRegularFile()) {
                        return FileVisitResult.CONTINUE;
                    }
                    if (sources.isSkipHidden() && isHidden(path)) {
                        return FileVisitResult.CONTINUE;
                    }
                    Path relative = root.path().relativize(path);
                    if (!matchesExtension(relative, extensions)
                            || isExcluded(relative, false, excludes)) {
                        return FileVisitResult.CONTINUE;
                    }
                    String file = toPosix(relative);
                    String key = key(root.key(), file);
                    seenKeys.add(key);
                    Path absolute = path.toAbsolutePath().normalize();
                    if (seenPaths.add(absolute)) {
                        candidates.add(new Candidate(
                                root.key(), rootPath, absolute, file, key));
                    }
                    return FileVisitResult.CONTINUE;
                }

                @Override
                public FileVisitResult visitFileFailed(Path path, IOException e) {
                    log.warn("访问源路径失败，本轮禁用该根目录的删除检测: {} ({})",
                            path, e.toString());
                    partialRoots.add(rootPath);
                    return FileVisitResult.CONTINUE;
                }
            });
        } catch (IOException e) {
            partialRoots.add(rootPath);
            log.warn("扫描源目录失败，本轮禁用该根目录的删除检测: {} ({})",
                    root.path(), e.toString());
        }
    }

    private static List<Root> resolveRoots(RagProperties.Sources sources) {
        Map<String, Root> roots = new LinkedHashMap<>();
        for (String entry : sources.directoryList()) {
            String label = null;
            String raw = entry;
            int equals = entry.indexOf('=');
            if (equals > 0
                    && !entry.substring(0, equals).contains("/")
                    && !entry.substring(0, equals).contains("\\")) {
                label = entry.substring(0, equals).trim();
                raw = entry.substring(equals + 1).trim();
            }
            if (raw.isBlank()) {
                continue;
            }
            Path path = Paths.get(raw).toAbsolutePath().normalize();
            String key = label != null && !label.isBlank() ? label : defaultLabel(path);
            if (roots.containsKey(key)) {
                throw new IllegalStateException("源目录 label 重复: " + key
                        + "，请用 label=/absolute/path 显式命名");
            }
            roots.put(key, new Root(path, key));
        }
        return List.copyOf(roots.values());
    }

    private static String defaultLabel(Path path) {
        Path name = path.getFileName();
        return name == null ? path.toString() : name.toString();
    }

    private static Map<String, String> buildMetadata(RagProperties.Sources sources,
            Candidate candidate, long size, long modified, String sha256) {
        Map<String, String> metadata = new LinkedHashMap<>();
        if (sources.getMetadata() != null) {
            metadata.putAll(sources.getMetadata());
        }
        metadata.put(META_SOURCE_KEY, candidate.key());
        metadata.put(META_SOURCE_ROOT, candidate.rootKey());
        metadata.put(META_SOURCE_ROOT_PATH, candidate.rootPath());
        metadata.put(META_SOURCE_FILE, candidate.file());
        metadata.put(META_SOURCE_PATH, candidate.path().toString());
        metadata.put(META_SOURCE_SIZE, Long.toString(size));
        metadata.put(META_SOURCE_MTIME, Long.toString(modified));
        metadata.put(META_SOURCE_SHA256, sha256);
        metadata.put("source", candidate.rootKey() + "/" + candidate.file());
        return metadata;
    }

    /**
     * 源文件 → 文档 id 的确定性映射；label 或相对路径变化会生成新 id。
     */
    static String documentIdFor(String rootKey, String file) {
        return UUID.nameUUIDFromBytes(
                ("small-rag-source:" + rootKey + "::" + file).getBytes(StandardCharsets.UTF_8))
                .toString();
    }

    private static String key(String rootKey, String file) {
        return rootKey + "::" + file;
    }

    private static Set<PathMatcher> compileExcludes(List<String> patterns) {
        Set<PathMatcher> matchers = new HashSet<>();
        for (String pattern : patterns) {
            try {
                matchers.add(FileSystems.getDefault().getPathMatcher("glob:" + pattern));
            } catch (RuntimeException e) {
                log.warn("忽略非法的目录导入排除规则: {} ({})", pattern, e.toString());
            }
        }
        return matchers;
    }

    private static boolean isExcluded(Path relative, boolean directory, Set<PathMatcher> matchers) {
        String file = toPosix(relative);
        Path path = Path.of(file);
        // 以 / 开头的形式让 "**/name/**" 也能匹配顶层 name/
        Path rooted = Path.of("/" + file);
        for (PathMatcher matcher : matchers) {
            if (matcher.matches(path) || matcher.matches(rooted)) {
                return true;
            }
            if (directory && (matcher.matches(path.resolve("__dir__"))
                    || matcher.matches(rooted.resolve("__dir__")))) {
                return true;
            }
        }
        return false;
    }

    private static boolean matchesExtension(Path relative, Set<String> extensions) {
        String name = relative.getFileName().toString().toLowerCase(Locale.ROOT);
        return extensions.stream().anyMatch(name::endsWith);
    }

    private static boolean isHidden(Path path) {
        Path name = path.getFileName();
        return name != null && name.toString().startsWith(".");
    }

    private static String toPosix(Path path) {
        return path.toString().replace('\\', '/');
    }

    private static long parseLong(String value) {
        try {
            return value == null ? -1L : Long.parseLong(value);
        } catch (NumberFormatException e) {
            return -1L;
        }
    }

    private static String sha256(byte[] bytes) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
        } catch (Exception e) {
            throw new IllegalStateException("计算源文件 SHA-256 失败", e);
        }
    }

    /**
     * 流式计算文件 SHA-256：固定缓冲区，不随文件大小增长内存占用。
     */
    private static String sha256(Path path) throws IOException {
        MessageDigest digest;
        try {
            digest = MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("计算源文件 SHA-256 失败", e);
        }
        try (InputStream in = Files.newInputStream(path)) {
            byte[] buffer = new byte[8192];
            int read;
            while ((read = in.read(buffer)) != -1) {
                digest.update(buffer, 0, read);
            }
        }
        return HexFormat.of().formatHex(digest.digest());
    }

    private static String rootMessage(Throwable throwable) {
        Throwable cause = throwable;
        while (cause.getCause() != null && cause.getCause() != cause) {
            cause = cause.getCause();
        }
        String message = cause.getMessage();
        return (message == null || message.isBlank()) ? cause.getClass().getSimpleName() : message;
    }

    private void startWatcher(RagProperties.Sources sources) {
        WatchService service;
        try {
            service = FileSystems.getDefault().newWatchService();
        } catch (IOException e) {
            log.warn("文件 watcher 启动失败，将依赖定时/手动扫描: {}", e.toString());
            return;
        }
        startWatcher(sources, service);
    }

    /**
     * 注册 watcher 并启动监听线程；失败时关闭传入的 {@link WatchService}，避免 fd 泄漏。
     *
     * @param sources 源目录配置
     * @param service 已创建的 WatchService（失败时由本方法关闭）
     */
    void startWatcher(RagProperties.Sources sources, WatchService service) {
        try {
            List<Root> roots = resolveRoots(sources);
            for (Root root : roots) {
                if (Files.isDirectory(root.path())) {
                    registerRecursively(root.path(), service, sources, root.path());
                }
            }
            Thread thread = new Thread(() -> watchLoop(service, sources, roots),
                    "rag-source-watch");
            thread.setDaemon(true);
            thread.start();
            this.watchService = service;
            this.watchThread = thread;
            log.info("目录导入文件 watcher 已启动: {} 个目录", roots.size());
        } catch (Exception e) {
            closeWatcherService(service);
            log.warn("文件 watcher 启动失败，将依赖定时/手动扫描: {}", e.toString());
        }
    }

    private static void closeWatcherService(WatchService service) {
        try {
            service.close();
        } catch (IOException e) {
            log.debug("关闭文件 watcher 失败: {}", e.toString());
        }
    }

    private void watchLoop(WatchService service, RagProperties.Sources sources,
            List<Root> roots) {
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
                }
            }
            scheduleScan("文件变化");
        }
    }

    private boolean processWatchKey(WatchKey key, WatchService service,
            RagProperties.Sources sources, List<Root> roots) {
        boolean relevant = false;
        for (WatchEvent<?> event : key.pollEvents()) {
            if (event.kind() == StandardWatchEventKinds.OVERFLOW) {
                relevant = true;
                continue;
            }
            Path directory = (Path) key.watchable();
            Path child = directory.resolve((Path) event.context());
            if (sources.isSkipHidden() && isHidden(child)) {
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
     * 递归注册目录及其子目录的 watch key；排除规则始终相对源根目录判定。
     *
     * @param dir        要注册的目录（可以是源根下的新目录）
     * @param service    WatchService
     * @param sources    源目录配置
     * @param sourceRoot 该目录所属的源根目录（用于 relativize）
     */
    void registerRecursively(Path dir, WatchService service,
            RagProperties.Sources sources, Path sourceRoot) {
        Set<PathMatcher> excludes = compileExcludes(sources.excludeList());
        try {
            Files.walkFileTree(dir, new SimpleFileVisitor<>() {
                @Override
                public FileVisitResult preVisitDirectory(Path visited, BasicFileAttributes attributes) {
                    if (!visited.equals(dir)) {
                        if (sources.isSkipHidden() && isHidden(visited)) {
                            return FileVisitResult.SKIP_SUBTREE;
                        }
                        if (isExcluded(sourceRoot.relativize(visited), true, excludes)) {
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

    /**
     * 找到包含指定路径的已配置源根；找不到时退回路径本身（防御性）。
     */
    private static Path sourceRootFor(Path path, List<Root> roots) {
        for (Root root : roots) {
            if (path.startsWith(root.path())) {
                return root.path();
            }
        }
        return path;
    }

    private void closeWatcher() {
        WatchService service = watchService;
        watchService = null;
        if (service != null) {
            try {
                service.close();
            } catch (IOException e) {
                log.debug("关闭文件 watcher 失败: {}", e.toString());
            }
        }
        Thread thread = watchThread;
        watchThread = null;
        if (thread != null) {
            thread.interrupt();
        }
    }

    private record Root(Path path, String key) {
    }

    private record Candidate(String rootKey, String rootPath, Path path, String file, String key) {
    }

    /**
     * 一次扫描的统计。
     *
     * @param startedAt  开始时间（ISO-8601）
     * @param finishedAt 结束时间（ISO-8601）
     * @param durationMs 耗时（毫秒）
     * @param roots      成功扫描的根目录数
     * @param discovered 发现的候选文件数
     * @param indexed    新增文档数
     * @param updated    更新文档数
     * @param skipped    跳过数（未变化/空白/超限/墓碑）
     * @param deleted    删除文档数（delete-missing=true）
     * @param failed     失败数
     * @param truncated  是否因 max-files-per-scan 提前结束
     */
    public record Summary(
            String startedAt,
            String finishedAt,
            long durationMs,
            int roots,
            int discovered,
            int indexed,
            int updated,
            int skipped,
            int deleted,
            int failed,
            boolean truncated) {
    }

    /**
     * 异步触发结果。
     *
     * @param accepted 是否受理
     * @param runId    运行 id（用于日志关联）
     * @param message  说明
     */
    public record Accepted(boolean accepted, String runId, String message) {
    }

    /**
     * 目录导入状态。
     *
     * @param enabled             是否启用
     * @param running             是否正在运行
     * @param queued              是否有触发已排队
     * @param directories         配置的源目录（原始条目）
     * @param scanIntervalSeconds 定时扫描间隔（秒），{@code <= 0} 表示关闭
     * @param lastTrigger         最近一次触发来源（启动/定时/手动/文件变化）
     * @param lastError           最近一次失败原因
     * @param lastRun             最近一次成功扫描统计
     */
    public record Status(
            boolean enabled,
            boolean running,
            boolean queued,
            List<String> directories,
            long scanIntervalSeconds,
            String lastTrigger,
            String lastError,
            Summary lastRun) {
    }
}
