package com.smallrag.ragmcp.rag.sources;

import com.smallrag.ragmcp.config.RagProperties;
import com.smallrag.ragmcp.rag.Exceptions;
import com.smallrag.ragmcp.rag.IndexActivityGuard;
import com.smallrag.ragmcp.rag.RagService;
import com.smallrag.ragmcp.rag.archive.ArchivedDocumentSummary;
import com.smallrag.ragmcp.rag.archive.DocumentArchive;
import jakarta.annotation.PreDestroy;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Service;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.WatchService;
import java.nio.file.attribute.BasicFileAttributes;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.time.Instant;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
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
 *   <li>{@code max-files-per-scan} 限制单轮工作量（只计成功导入的篇数，跳过与失败不占额度；
 *       {@code force=true} 的手动全量同步同时忽略指纹与单轮上限）；{@code max-file-bytes} 始终生效。</li>
 * </ul>
 *
 * <p>增量判断：先比 mtime + size，再比 SHA-256；只有内容变化才重新切分。
 * 状态文件丢失时只从归档元数据重建文件表：墓碑（手动删除的文档）无法恢复，
 * 同内容的源文件会因此被重新导入；状态文件完好时墓碑保证不会复活。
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
    static final long RETRY_DELAY_SECONDS = 30;
    /** 取锁失败后的延迟补扫最多排一次：长期持锁时不得每 30 秒无限重排。 */
    private static final int MAX_RETRIES = 1;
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
    private final SourceWatcher watcher;
    private final Object runLock = new Object();

    private volatile boolean running;
    private volatile boolean queued;
    private volatile boolean retryScheduled;
    private volatile boolean pendingScan;
    private volatile boolean pendingForce;
    /** 已排队的延迟补扫；扫描成功取锁后取消，避免多跑一轮。runLock 保护。 */
    private ScheduledFuture<?> retryFuture;
    /** 已排队的延迟补扫次数；runLock 保护，扫描成功取锁后清零。 */
    private int retryAttempts;
    private volatile Summary lastRun;
    private volatile String lastError;
    private volatile String lastTrigger;

    /**
     * 生产构造器：使用单线程守护调度器。类中还有一个包内可见的调度器注入构造器供测试使用，
     * 因此显式标注 {@code @Autowired} 让 Spring 选定本构造器。
     */
    @Autowired
    public SourceSyncService(RagService ragService, DocumentArchive documentArchive,
            RagProperties properties, SourceStateStore stateStore, IndexActivityGuard activity) {
        this(ragService, documentArchive, properties, stateStore, activity, defaultScheduler());
    }

    SourceSyncService(RagService ragService, DocumentArchive documentArchive,
            RagProperties properties, SourceStateStore stateStore, IndexActivityGuard activity,
            ScheduledExecutorService scheduler) {
        this.ragService = ragService;
        this.documentArchive = documentArchive;
        this.properties = properties;
        this.stateStore = stateStore;
        this.activity = activity;
        this.watcher = new SourceWatcher(() -> scheduleScan("文件变化"));
        this.scheduler = scheduler;
    }

    private static ScheduledExecutorService defaultScheduler() {
        return Executors.newSingleThreadScheduledExecutor(runnable -> {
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
            String message = "其他索引任务正在执行，请稍后重试: "
                    + activity.owner().orElse("unknown");
            lastError = message;
            // 已受理的异步触发不能静默失败：无扫描运行/排队时 30 秒后重排一次
            scheduleRetry(force);
            throw new IllegalStateException(message);
        }

        synchronized (runLock) {
            // 与 scheduleScan 的判定同锁：否则“读到 running=true → 本轮结束 → 才写 pendingScan”
            // 的触发会永远丢失
            running = true;
            // 真正拿到锁后重新允许下一次“延迟补扫”，并取消已排队的重试（避免 30s 后多跑一轮）
            retryAttempts = 0;
            if (retryFuture != null) {
                retryFuture.cancel(false);
                retryFuture = null;
                retryScheduled = false;
            }
        }
        lastError = null;
        String startedAt = Instant.now().toString();
        long startedNanos = System.nanoTime();
        try {
            Summary summary = doSync(force, startedAt, startedNanos);
            lastRun = summary;
            return summary;
        } catch (RuntimeException e) {
            // lastError 经 rag_sync_status 回执出界，写入点即脱敏（I-1；日志仍记原始异常）
            lastError = Exceptions.redactSecrets(Exceptions.rootMessage(e));
            throw e;
        } finally {
            boolean rescan;
            synchronized (runLock) {
                running = false;
                // 与 scheduleScan 的写入同锁：读后清之间不能再插入新的 pendingScan
                rescan = pendingScan;
                pendingScan = false;
            }
            activity.release(lease.get());
            // 保存并恢复调用线程的中断状态：本轮循环里的中断检查不应吞掉调用方（如关停）的中断
            boolean interrupted = Thread.interrupted();
            if (rescan) {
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
     * <p>{@code force=true} 时忽略文件指纹，且<b>绕过 {@code max-files-per-scan}</b>
     * （该上限只约束自动/增量扫描），全量重切时长不可控，期间持有索引活动锁。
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
        ScheduleResult scheduled = scheduleScan("手动", force);
        if (scheduled != ScheduleResult.QUEUED) {
            log.info("目录导入未受理: runId={}, force={}, result={}", runId, force, scheduled);
            String message = scheduled == ScheduleResult.BUSY
                    ? "目录导入已在运行或排队，本次触发已登记为补扫，请稍后用 rag_sync_status 查询"
                    : "目录导入调度器已关闭（服务正在关停），本次触发未受理";
            return new Accepted(false, runId, message);
        }
        // 新受理的手动触发拥有自己的重试预算：否则长期持锁后的第二次手动触发
        // 虽回 accepted=true，却会因上一次的 retryAttempts 用尽而不再重排（F-10-6）
        synchronized (runLock) {
            retryAttempts = 0;
        }
        log.info("目录导入已受理: runId={}, force={}", runId, force);
        return new Accepted(true, runId, "已提交，请用 rag_sync_status 查询进度");
    }

    /**
     * 从增量状态中移除指定文档并留下墓碑：源文件内容不变时不再自动重新导入。
     *
     * <p>MCP 手动删除导入文档后调用；文件内容变化后墓碑失效，会重新导入。
     * 目录导入未启用（无源目录）时直接返回：普通删除的文档没有源状态，也不需要墓碑。
     *
     * @param documentId 文档 id
     * @return 墓碑已写入（或无需墓碑、含此前已写入墓碑的重复删除）时为 true；
     *         状态不可写等真实失败为 false，调用方据此如实填写回执而不是假定成功
     */
    public boolean removeFromState(String documentId) {
        if (documentId == null || documentId.isBlank()) {
            return false;
        }
        if (!isEnabled()) {
            // 未配置目录导入时不存在源状态/源文件，普通删除无需墓碑
            log.debug("目录导入未启用，跳过墓碑记录: docId={}", documentId);
            return true;
        }
        try {
            // 先判断状态是否存在：缺失分支要扫描目录并计算哈希，必须在锁外执行，
            // 否则大目录/大文件会冻结同步的状态读写
            if (!stateStore.load().present()) {
                return removeFromStateWithoutState(documentId);
            }
            boolean stateVanished = false;
            synchronized (stateStore) {
                // 复查、合并与保存在 stateStore 监视器内完成，
                // 避免并发同步用更早快照覆盖墓碑（其方法均以实例为监视器）
                SourceStateStore.Snapshot snapshot = stateStore.load();
                if (!snapshot.present()) {
                    stateVanished = true;
                } else {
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
                        // 重复删除：条目已在先前调用中移入 ignored（墓碑已存在），
                        // 回 true 表示“墓碑已记录”，与回执契约一致，不再误报失败（T4 附带项）
                        boolean tombstoneExists = ignored.values().stream()
                                .anyMatch(file -> documentId.equals(file.documentId()));
                        if (tombstoneExists) {
                            log.debug("文档墓碑已存在（重复删除），保持不变: docId={}", documentId);
                            return true;
                        }
                        // F-10-8：状态中没有该文档（常见于 rag_ingest 等非目录导入文档）：
                        // 没有源文件条目就无需墓碑。此前每篇都打 WARN，掩盖真实失败。
                        // 残余：条目意外丢失与“从未纳入目录导入”在状态里不可区分（反查需全量扫描），
                        // 此路径回 true；下一轮若源文件仍在会重新导入，属于可接受的幂等恢复。
                        log.debug("文档不在目录导入状态中，无需墓碑: docId={}", documentId);
                        return true;
                    }
                    files.remove(matchedKey);
                    ignored.put(matchedKey, new SourceStateStore.IgnoredFile(
                            matched.documentId(), matched.root(), matched.rootPath(), matched.file(),
                            matched.size(), matched.modifiedMillis(), matched.sha256()));
                    stateStore.save(new SourceStateStore.State(files, ignored));
                }
            }
            if (stateVanished) {
                // 状态在两次读取之间消失：退回无状态路径，锁外扫描反查指纹
                return removeFromStateWithoutState(documentId);
            }
            log.info("已为手动删除的导入文档留下墓碑: docId={}", documentId);
            return true;
        } catch (Exception e) {
            log.warn("从目录导入状态移除文档失败: docId={}, 原因={}", documentId, e.toString());
            return false;
        }
    }

    /**
     * 状态文件缺失时的墓碑：扫描已配置源根，按 {@link #documentIdFor} 反查文档对应的源文件，
     * 命中即以其当前指纹写入新状态；找不到视为该文档不属于目录导入，只记 debug。
     *
     * @return 墓碑已写入或无需墓碑为 true；读取/写入失败为 false
     */
    private boolean removeFromStateWithoutState(String documentId) {
        RagProperties.Sources sources = properties.getSources();
        // 与拆分前一致：只扫描存在的目录，缺失的根目录静默跳过（不产生扫描告警）
        List<SourceScanner.Root> roots = SourceScanner.resolveRoots(sources).stream()
                .filter(root -> Files.isDirectory(root.path()))
                .toList();
        List<SourceScanner.Candidate> candidates = SourceScanner.scan(roots, sources).candidates();
        for (SourceScanner.Candidate candidate : candidates) {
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
                return true;
            } catch (Exception e) {
                log.warn("目录导入状态缺失且读取源文件失败，无法留下墓碑: docId={}, file={}, 原因={}",
                        documentId, candidate.file(), e.toString());
                return false;
            }
        }
        log.debug("目录导入状态缺失，未在已配置源目录中找到文档对应的源文件，无需墓碑: docId={}",
                documentId);
        return true;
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
        watcher.close();
    }

    /**
     * 调度结果（F-10-6）：受理、已在运行/排队（本次触发登记为补扫）与调度器已关闭
     * 必须可区分，回执文案不能把三者混为一谈。
     */
    private enum ScheduleResult {
        QUEUED, BUSY, REJECTED
    }

    private ScheduleResult scheduleScan(String trigger) {
        return scheduleScan(trigger, false);
    }

    private ScheduleResult scheduleScan(String trigger, boolean force) {
        synchronized (runLock) {
            if (running || queued) {
                pendingScan = true;
                if (force) {
                    pendingForce = true;
                }
                log.debug("目录导入已在运行/排队，{} 触发将在本轮后补扫", trigger);
                return ScheduleResult.BUSY;
            }
            queued = true;
            // 或运算保留：运行中 syncAsync(true) 已登记的 force 升级不得被补扫的 false 冲掉
            pendingForce = pendingForce || force;
        }
        try {
            scheduler.execute(() -> {
                // 只在调度成功后更新：调度器已关闭时状态不得显示一个从未运行的触发
                lastTrigger = trigger;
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
            return ScheduleResult.REJECTED;
        }
        return ScheduleResult.QUEUED;
    }

    private void runScheduled(String trigger, boolean force) {
        try {
            Summary summary = sync(force);
            log.info("{}目录导入完成: {}", trigger, summary);
        } catch (Exception e) {
            log.warn("{}目录导入失败: {}", trigger, e.toString());
        }
    }

    /**
     * 取锁失败后的延迟重排：没有扫描运行/排队且没有已排队的重试时，30 秒后再试一次
     * （最多一次，见 {@link #MAX_RETRIES}）。
     *
     * <p>这样 {@code syncAsync} 的 {@code accepted=true} 表示“已受理、最终会执行”，
     * {@code rag_sync_status} 同时能看到 {@code lastError}；调度器已关闭时保留错误可见。
     *
     * @param force 是否保留强制全量语义
     */
    private void scheduleRetry(boolean force) {
        synchronized (runLock) {
            if (running || queued || retryScheduled || retryAttempts >= MAX_RETRIES) {
                return;
            }
            retryScheduled = true;
            retryAttempts++;
        }
        try {
            ScheduledFuture<?> scheduled = scheduler.schedule(() -> {
                synchronized (runLock) {
                    retryScheduled = false;
                    retryFuture = null;
                }
                scheduleScan("延迟补扫", force);
            }, RETRY_DELAY_SECONDS, TimeUnit.SECONDS);
            synchronized (runLock) {
                retryFuture = scheduled;
            }
        } catch (RejectedExecutionException e) {
            synchronized (runLock) {
                retryScheduled = false;
                retryFuture = null;
            }
            log.debug("目录导入调度器已关闭，无法延迟重排: {}", e.toString());
        }
    }

    private Summary doSync(boolean force, String startedAt, long startedNanos) {
        RagProperties.Sources sources = properties.getSources();
        List<SourceScanner.Root> roots = SourceScanner.resolveRoots(sources);
        Set<String> configuredLabels = new HashSet<>();
        for (SourceScanner.Root root : roots) {
            configuredLabels.add(root.key());
        }

        SourceScanner.ScanResult scan = SourceScanner.scan(roots, sources);
        List<SourceScanner.Candidate> candidates = scan.candidates();
        Set<String> seenKeys = scan.seenKeys();
        Set<String> scannedRoots = scan.scannedRoots();
        Set<String> partialRoots = scan.partialRoots();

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

        for (SourceScanner.Candidate candidate : candidates) {
            if (!activity.isHeldByCurrentThread()) {
                // 不只是“同名租约存在”：本线程的租约必须仍是现役持有者。
                // 被强制释放后即使另一个 sources 租约接管，也必须立即停止，避免双写。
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
                if (tombstone != null && sha256.equals(tombstone.sha256())) {
                    // 手动删除后源文件未变：保持删除状态，只更新墓碑时间戳。
                    // F-10-2 裁决：不受 force 影响——force 的契约是“忽略指纹、绕过单轮上限”，
                    // 不是撤销删除；内容真正变化（sha 不同）才会清墓碑重新导入。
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
                        // 先判空白再摘墓碑：已墓碑文件变空时保留墓碑，避免空文件被当新文件反复尝试。
                        // 保留墓碑 sha（恢复原内容时仍不重导），但刷新 size/mtime：
                        // 下一轮按指纹直接跳过，不再每轮整读该文件
                        if (tombstone != null) {
                            ignored.put(candidate.key(), new SourceStateStore.IgnoredFile(
                                    tombstone.documentId(), candidate.rootKey(), candidate.rootPath(),
                                    candidate.file(), size, modified, tombstone.sha256()));
                        }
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

        // 空根保护：根目录“没有任何目录项”才视为疑似挂载失败；
        // 有目录项但没有候选文件是合法清空（用户删光 Markdown），必须正常清理。
        // delete-missing 与墓碑清理共用同一判定：挂载失败时两者都不能丢状态。
        Map<String, Integer> entriesByRoot = scan.rootEntries();
        Map<String, Integer> stateByRoot = new LinkedHashMap<>();
        for (SourceStateStore.FileState state : files.values()) {
            stateByRoot.merge(state.rootPath(), 1, Integer::sum);
        }
        Set<String> rootsWithState = new LinkedHashSet<>(stateByRoot.keySet());
        for (SourceStateStore.IgnoredFile tombstone : ignored.values()) {
            rootsWithState.add(tombstone.rootPath());
        }
        Set<String> emptyRoots = new HashSet<>();
        for (String rootPath : rootsWithState) {
            if (!scannedRoots.contains(rootPath) || partialRoots.contains(rootPath)) {
                continue;
            }
            if (entriesByRoot.getOrDefault(rootPath, 0) > 0) {
                continue;
            }
            emptyRoots.add(rootPath);
        }

        if (sources.isDeleteMissing()) {
            for (String rootPath : emptyRoots) {
                log.warn("源根目录无任何目录项，跳过 delete-missing（可能是挂载失败）: {}", rootPath);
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

        // 源文件已消失的墓碑可以丢弃；文件重新出现时按新文件导入。
        // 空根（疑似挂载失败）必须保留墓碑：否则挂载恢复后手动删除的文档会“复活”
        ignored.entrySet().removeIf(entry -> {
            SourceStateStore.IgnoredFile tombstone = entry.getValue();
            return scannedRoots.contains(tombstone.rootPath())
                    && !partialRoots.contains(tombstone.rootPath())
                    && !emptyRoots.contains(tombstone.rootPath())
                    && !seenKeys.contains(entry.getKey());
        });

        try {
            persistState(files, ignored, snapshot.state().ignored());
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

    /**
     * 保存本轮状态，并在 stateStore 监视器内合并本轮开始后并发写入的墓碑。
     *
     * <p>{@link #removeFromState(String)} 可能在整轮扫描期间落盘墓碑；若直接用扫描开始时的
     * 快照覆盖，墓碑会丢失、手动删除的文件下一轮会被重新导入。基线（本轮开始时已存在的
     * 墓碑）仍以本轮处理结果为准；只有新出现的墓碑被合并进来，并移除对应的文件条目。
     *
     * @param files           本轮文件状态
     * @param ignored         本轮墓碑
     * @param baselineIgnored 本轮开始时的墓碑（用于区分并发新增）
     */
    private void persistState(Map<String, SourceStateStore.FileState> files,
            Map<String, SourceStateStore.IgnoredFile> ignored,
            Map<String, SourceStateStore.IgnoredFile> baselineIgnored) {
        synchronized (stateStore) {
            SourceStateStore.Snapshot latest = stateStore.load();
            if (!latest.present()) {
                stateStore.save(new SourceStateStore.State(files, ignored));
                return;
            }
            Map<String, SourceStateStore.FileState> mergedFiles = new LinkedHashMap<>(files);
            Map<String, SourceStateStore.IgnoredFile> mergedIgnored = new LinkedHashMap<>(ignored);
            for (Map.Entry<String, SourceStateStore.IgnoredFile> entry
                    : latest.state().ignored().entrySet()) {
                if (baselineIgnored.containsKey(entry.getKey())) {
                    continue;
                }
                mergedFiles.remove(entry.getKey());
                mergedIgnored.put(entry.getKey(), entry.getValue());
            }
            SourceStateStore.State merged =
                    new SourceStateStore.State(mergedFiles, mergedIgnored);
            // F-10-9：与磁盘最新状态等价时不再整份重写（省掉临时文件 + fsync + rename）。
            // 重读 latest 仍是必需的读-改-写合并，不能用扫描开始时的快照替代。
            if (merged.equals(latest.state())) {
                return;
            }
            stateStore.save(merged);
        }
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
                root = SourceScanner.defaultLabel(Path.of(root));
            }
            long size = parseLong(metadata.get(META_SOURCE_SIZE));
            long modified = parseLong(metadata.get(META_SOURCE_MTIME));
            if (size < 0 || modified < 0) {
                continue;
            }
            String key = SourceScanner.key(root, file);
            files.put(key, new SourceStateStore.FileState(
                    document.documentId(), root, rootPath, file, size, modified, sha256,
                    document.updatedAt()));
        }
        if (!files.isEmpty()) {
            log.info("从归档重建目录导入状态: {} 篇", files.size());
        }
        return new SourceStateStore.Snapshot(new SourceStateStore.State(files, Map.of()), false);
    }

    private static Map<String, String> buildMetadata(RagProperties.Sources sources,
            SourceScanner.Candidate candidate, long size, long modified, String sha256) {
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
        } catch (NoSuchAlgorithmException e) {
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

    private void startWatcher(RagProperties.Sources sources) {
        watcher.start(sources);
    }

    /**
     * 注册 watcher 并启动监听线程；委托给 {@link SourceWatcher}，失败时由 watcher 关闭
     * 传入的 {@link WatchService}，避免 fd 泄漏。
     *
     * @param sources 源目录配置
     * @param service 已创建的 WatchService（失败时由 watcher 关闭）
     */
    void startWatcher(RagProperties.Sources sources, WatchService service) {
        watcher.start(sources, service);
    }

    /**
     * 递归注册目录及其子目录的 watch key；委托给 {@link SourceWatcher}，排除规则始终
     * 相对源根目录判定。
     *
     * @param dir        要注册的目录（可以是源根下的新目录）
     * @param service    WatchService
     * @param sources    源目录配置
     * @param sourceRoot 该目录所属的源根目录（用于 relativize）
     */
    void registerRecursively(Path dir, WatchService service,
            RagProperties.Sources sources, Path sourceRoot) {
        watcher.registerRecursively(dir, service, sources, sourceRoot);
    }

    /**
     * 一次扫描的统计。
     *
     * @param startedAt  开始时间（ISO-8601）
     * @param finishedAt 结束时间（ISO-8601）
     * @param durationMs 耗时（毫秒）
     * @param roots      已访问的根目录数（含部分扫描）
     * @param discovered 发现的候选文件数
     * @param indexed    新增文档数
     * @param updated    更新文档数
     * @param skipped    跳过数（未变化/空白/超限/墓碑）
     * @param deleted    删除文档数（源文件清空 / delete-missing / 移除根目录）
     * @param failed     失败数
     * @param truncated  是否因单轮上限（max-files-per-scan）或线程中断提前结束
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
     * @param runId    本次触发 id（受理日志与回执可见；扫描进度日志不带它）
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
