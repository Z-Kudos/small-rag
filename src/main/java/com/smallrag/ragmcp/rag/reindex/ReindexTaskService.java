package com.smallrag.ragmcp.rag.reindex;

import com.smallrag.ragmcp.rag.IndexActivityGuard;

import com.smallrag.ragmcp.rag.vectorstore.CleanupResult;
import com.smallrag.ragmcp.rag.RagService;

import com.smallrag.ragmcp.config.QdrantProperties;
import com.smallrag.ragmcp.config.RagProperties;
import com.smallrag.ragmcp.rag.archive.DocumentArchive;
import jakarta.annotation.PreDestroy;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;

import java.time.Instant;
import java.util.ArrayList;
import java.util.Deque;
import java.util.Iterator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedDeque;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

/**
 * 异步重建任务：提交后立即返回 taskId，由后台线程执行，进度快照持久化到 Qdrant。
 *
 * <p>同一时刻只允许一个重建任务（{@code rag_reindex} 全量 / {@code rag_rebuild}），
 * 重复提交会返回错误。任务状态机：
 * {@code queued → clearing? → reindexing → completed|aborted|cancelled|failed}；
 * 进程重启时未完成的任务进入 {@code interrupted}，由 {@code resume-on-startup}
 * 自动续接（或 {@code rag_task_resume} 手动续接、{@code rag_task_cancel} 放弃）。
 *
 * <p>单实例部署：任务与目录导入通过 {@link IndexActivityGuard} 的进程内活动锁
 * 串行化，不再有跨副本租约或 fencing token。每次 Qdrant 写入前仍校验活动锁，
 * 被看门狗撤销后立即停止写入。
 *
 * <p>持久化（{@link ReindexStateStore}）：任务快照写入 Qdrant 的独立集合
 * {@code <rag.qdrant.collection-name>_reindex_state}，跟随 Qdrant 的持久化，
 * 不依赖应用容器的文件系统；快照保留最近 {@value #MAX_RETAINED_TASKS} 个。
 *
 * <p>看门狗（{@code rag.reindex.*}）：
 * <ul>
 *   <li>心跳：每次进度事件刷新 {@code lastProgressAt}；</li>
 *   <li>停滞：超过 {@code stall-timeout-seconds} 无进度只标记 {@code stalled} 并告警，保留写权限；</li>
 *   <li>硬超时：超过 {@code hard-timeout-seconds} 无进度则<b>撤销写权限</b>
 *       （{@link ReindexListener#isWritable()} 变 false）、取消在途 Embedding 调用并中断线程；</li>
 *   <li>释放：线程在 {@code join-timeout-seconds} 内退出则立即释放活动锁；否则进入
 *       {@code recovery-grace-seconds} 宽限期，到期强制释放；</li>
 *   <li>取消：{@link #cancel(String)} 为协作式，在下一篇文档开始前生效。</li>
 * </ul>
 *
 * <p>线程模型：每个任务独立线程（daemon），避免卡死的线程占住队列导致后续任务永远排不上。
 *
 * @author zjk
 */
@Component
@Slf4j
public class ReindexTaskService {

    static final int MAX_RETAINED_TASKS = 20;

    /**
     * 检查点落盘节流的最小间隔：每处理这么多篇文档至少落盘一次。
     *
     * <p>间隔随已完成数量放大到约 10%（{@code max(20, 已完成/10)}），
     * 因此崩溃续接最多重做约 10% 的已完成文档（集合较小时为固定的 20 篇）；
     * 重做幂等，point id 由文档与切分签名确定性生成。
     */
    static final int CHECKPOINT_EVERY_DOCS = 20;

    /**
     * 检查点落盘节流：距上次落盘超过这么多毫秒至少落盘一次。
     */
    static final long CHECKPOINT_EVERY_MILLIS = 5_000L;

    private static final Set<String> TERMINAL_STATUSES =
            Set.of("completed", "aborted", "cancelled", "failed");

    static final String STATUS_INTERRUPTED = "interrupted";

    private final RagService ragService;
    private final DocumentArchive documentArchive;
    private final RagProperties properties;
    private final QdrantProperties qdrantProperties;
    private final ReindexStateStore stateStore;
    private final IndexActivityGuard activity;
    private final ScheduledExecutorService watchdog;
    private final Map<String, Task> tasks = new ConcurrentHashMap<>();
    private final Deque<String> taskOrder = new ConcurrentLinkedDeque<>();
    private final AtomicReference<String> runningTaskId = new AtomicReference<>();

    /**
     * 重启后恢复出来的未完成任务；由 {@link #onApplicationReady()} 处分。
     */
    private volatile Task recoveredTask;

    public ReindexTaskService(RagService ragService, DocumentArchive documentArchive,
            RagProperties properties, QdrantProperties qdrantProperties, ReindexStateStore stateStore,
            IndexActivityGuard activity) {
        this.ragService = ragService;
        this.documentArchive = documentArchive;
        this.properties = properties;
        this.qdrantProperties = qdrantProperties;
        this.stateStore = stateStore;
        this.activity = activity;
        this.watchdog = Executors.newSingleThreadScheduledExecutor(
                runnable -> daemonThread(runnable, "rag-reindex-watchdog"));
        RagProperties.Reindex config = properties.getReindex();
        if (config.getStallTimeoutSeconds() > 0 || config.getHardTimeoutSeconds() > 0) {
            long interval = config.effectiveCheckIntervalSeconds();
            watchdog.scheduleWithFixedDelay(this::checkStalled, interval, interval, TimeUnit.SECONDS);
        }
        restore();
    }

    /**
     * 从状态存储恢复任务快照。单实例下不需要抢锁：最近一个未完成任务直接标为
     * {@code interrupted}，等待自动/手动续接。
     */
    private void restore() {
        for (ReindexStateStore.PersistedTask persisted : stateStore.loadAll()) {
            Task task = new Task(persisted);
            tasks.put(task.taskId, task);
            taskOrder.addLast(task.taskId);
        }
        trim();

        Task candidate = latestUnfinished();
        if (candidate == null) {
            return;
        }
        // 其余未终态任务（正常单互斥下不可达）逐个放弃，避免陈旧状态残留且无人可续接
        for (Task other : tasks.values()) {
            if (other != candidate && !other.isTerminal()) {
                other.abandon();
                log.warn("恢复时发现多个未终态重建任务，放弃非最新任务: taskId={}", other.taskId);
            }
        }
        if (candidate.isRevoked()) {
            candidate.abortRevoked();
            log.warn("重启前重建任务写权限已撤销，直接置为 failed: taskId={}", candidate.taskId);
            return;
        }
        if (candidate.isCancelRequested()) {
            candidate.abandon();
            log.info("重启前已请求取消重建任务，直接置为 cancelled: taskId={}", candidate.taskId);
            return;
        }
        candidate.markInterrupted();
        Optional<IndexActivityGuard.Lease> lease = activity.tryAcquire(activityLabel(candidate.taskId));
        if (lease.isEmpty()) {
            // 锁被他者占用：快照已落盘为 interrupted，但不自称持锁、不占 runningTaskId，
            // 待锁释放后由 resume() 的 ensureActivity 补取（否则与“持有锁”宣称矛盾）
            log.warn("恢复重建任务时索引活动锁已被占用: taskId={}, owner={}",
                    candidate.taskId, activity.owner().orElse("unknown"));
            return;
        }
        candidate.bindLease(lease.get());
        runningTaskId.set(candidate.taskId);
        recoveredTask = candidate;
        log.warn("恢复未完成的重建任务，等待续接: taskId={}, mode={}, processed={}/{}",
                candidate.taskId, candidate.mode, candidate.processed, candidate.total);
    }

    /**
     * @return 最近一个未进入终态的任务；没有时为空
     */
    private Task latestUnfinished() {
        Iterator<String> iterator = taskOrder.descendingIterator();
        while (iterator.hasNext()) {
            Task candidate = tasks.get(iterator.next());
            if (candidate != null && !candidate.isTerminal()) {
                return candidate;
            }
        }
        return null;
    }

    /**
     * @return 是否存在重启时恢复出来、等待续接的重建任务
     */
    public boolean hasRecoveredTask() {
        return recoveredTask != null;
    }

    /**
     * 应用就绪后按配置自动续接重启前未完成的任务。
     */
    @EventListener(ApplicationReadyEvent.class)
    @Order(0)
    public void onApplicationReady() {
        Task task = recoveredTask;
        if (task == null) {
            return;
        }
        if (!properties.getReindex().isResumeOnStartup()) {
            log.warn("重启前未完成的重建任务已保留（status=interrupted, 持有任务锁），"
                    + "可调用 rag_task_resume 继续或 rag_task_cancel 放弃: taskId={}", task.taskId);
            return;
        }
        try {
            resume(task.taskId);
        } catch (Exception e) {
            // 不取消任务：活动锁仍由任务持有，用户可以稍后手动 rag_task_resume 或 rag_task_cancel
            log.error("自动续接重建任务失败，任务保持 interrupted（可手动续接或放弃）: taskId={}, 原因={}",
                    task.taskId, e.toString());
        }
    }

    /**
     * 提交重建任务；归档不可用或全量重建时归档为空会同步抛错，不会产生任务。
     *
     * @param mode       任务类型：{@code reindex} 或 {@code rebuild}
     * @param clearFirst 是否先清空本服务写入的片段
     * @return 刚创建的任务快照（通常为 {@code queued}，执行很快时可能已完成）
     */
    public ReindexTaskView submit(String mode, boolean clearFirst) {
        if (!documentArchive.isEnabled()) {
            throw new IllegalStateException("原始文档归档不可用，无法执行该管理操作");
        }
        int total = documentArchive.listSummaries().size();
        if (total == 0 && clearFirst) {
            throw new IllegalStateException("没有归档文档，拒绝清空向量库");
        }

        String taskId = UUID.randomUUID().toString();
        String label = activityLabel(taskId);
        Optional<IndexActivityGuard.Lease> lease = activity.tryAcquire(label);
        if (lease.isEmpty()) {
            throw new IllegalStateException(busyMessage(activity.owner().orElse(null)));
        }
        if (!runningTaskId.compareAndSet(null, taskId)) {
            activity.release(lease.get());
            throw new IllegalStateException(busyMessage(runningTaskId.get()));
        }

        Task task = new Task(taskId, mode, total);
        task.bindLease(lease.get());
        tasks.put(taskId, task);
        taskOrder.addLast(taskId);
        trim();
        persist(task);

        startWorker(task, clearFirst);
        return task.snapshot();
    }

    /**
     * 续接 {@code interrupted} 状态的任务：从上次成功的文档之后继续，不重新清空。
     *
     * @param taskId 任务 id；为空表示最近一次任务
     * @return 续接后的任务快照
     * @throws IllegalArgumentException 没有可续接的任务
     * @throws IllegalStateException    任务不在 interrupted 状态或索引活动锁被占用
     */
    public ReindexTaskView resume(String taskId) {
        Task task = resolve(taskId)
                .orElseThrow(() -> new IllegalArgumentException("没有可续接的重建任务"));
        if (task.isTerminal()) {
            throw new IllegalStateException("任务已结束，无法续接: " + task.taskId);
        }
        if (!task.isInterrupted()) {
            throw new IllegalStateException("只有 interrupted 状态的任务可以续接，当前: "
                    + task.snapshot().status());
        }
        // 并发重复 resume 以 interrupted→queued 的原子认领为准：失败者不得释放胜者锁/标记
        SequencedSnapshot resumed;
        synchronized (task) {
            boolean acquiredHere = ensureActivity(task);
            boolean claimedRunningHere = false;
            if (!Objects.equals(runningTaskId.get(), task.taskId)) {
                claimedRunningHere = runningTaskId.compareAndSet(null, task.taskId);
                if (!claimedRunningHere) {
                    if (acquiredHere) {
                        releaseLease(task);
                    }
                    throw new IllegalStateException(busyMessage(runningTaskId.get()));
                }
            }
            resumed = task.beginResume();
            if (resumed == null) {
                if (acquiredHere) {
                    releaseLease(task);
                }
                if (claimedRunningHere) {
                    runningTaskId.compareAndSet(task.taskId, null);
                }
                throw new IllegalStateException("只有 interrupted 状态的任务可以续接，当前: "
                        + task.snapshot().status());
            }
            if (recoveredTask == task) {
                recoveredTask = null;
            }
        }
        savePersisted(task, resumed);
        boolean clearFirst = "rebuild".equals(task.mode) && !task.isCleared();
        log.info("续接重建任务: taskId={}, mode={}, 跳过已完成 {} 篇, clearFirst={}",
                task.taskId, task.mode, task.completedCount(), clearFirst);
        startWorker(task, clearFirst);
        return task.snapshot();
    }

    /**
     * 续接前确保索引活动锁可用（与目录导入互斥）；不持有则尝试获取并绑定到任务。
     *
     * @return true 表示本次调用获取了锁（失败回滚时只应释放自己获取的锁）；false 表示锁已由本任务持有
     */
    private boolean ensureActivity(Task task) {
        String label = activityLabel(task.taskId);
        if (task.hasLease() && activity.isHeldBy(label)) {
            return false;
        }
        Optional<IndexActivityGuard.Lease> lease = activity.tryAcquire(label);
        if (lease.isEmpty()) {
            throw new IllegalStateException("其他索引活动正在执行，请稍后重试: "
                    + activity.owner().orElse("unknown"));
        }
        task.bindLease(lease.get());
        return true;
    }

    /**
     * 已占用活动锁时的提示：区分“正常执行中”“重启待续接”“已撤销、正在释放写锁”。
     */
    private String busyMessage(String ownerLabel) {
        if (ownerLabel == null || ownerLabel.isBlank()) {
            return "已有索引写入活动正在执行，请稍后重试";
        }
        if (IndexActivityGuard.SOURCES.equals(ownerLabel)) {
            return "目录导入正在执行，请稍后重试";
        }
        String taskId = ownerLabel.startsWith("reindex:")
                ? ownerLabel.substring("reindex:".length())
                : ownerLabel;
        Task owner = tasks.get(taskId);
        if (owner == null) {
            return "已有索引写入活动正在执行，请先用 rag_task_status 查询: " + ownerLabel;
        }
        if (owner.isInterrupted()) {
            return "上一个重建任务在重启时中断，已保留写锁；请用 rag_task_resume 继续或 "
                    + "rag_task_cancel 放弃: " + taskId;
        }
        if (owner.isRevoked() && !owner.isTerminal()) {
            return "上一个重建任务已撤销写权限，正在释放写锁（最长 "
                    + properties.getReindex().effectiveRecoveryGraceSeconds(
                            qdrantProperties.getRequestTimeoutMs())
                    + " 秒），请稍后重试: " + taskId;
        }
        return "已有重建任务正在执行，请先用 rag_task_status 查询: " + taskId;
    }

    /**
     * 请求取消任务：运行中在文档边界停止；{@code interrupted} 任务立即置为 cancelled 并释放写锁。
     *
     * @param taskId 任务 id；为空表示最近一次任务
     * @return 收到取消请求后的任务快照
     * @throws IllegalArgumentException 没有可取消的任务
     * @throws IllegalStateException    任务已经结束
     */
    public ReindexTaskView cancel(String taskId) {
        Task task = resolve(taskId)
                .orElseThrow(() -> new IllegalArgumentException("没有可取消的重建任务"));
        if (task.isTerminal()) {
            throw new IllegalStateException("任务已结束，无法取消: " + task.taskId);
        }
        if (task.isInterrupted()) {
            task.abandon();
            releaseLock(task);
            trim();
            log.info("已放弃重启时中断的重建任务并释放写锁: taskId={}", task.taskId);
            return task.snapshot();
        }
        task.requestCancel();
        log.info("已请求取消重建任务（协作式，文档边界生效）: taskId={}", task.taskId);
        return task.snapshot();
    }

    /**
     * 查询任务进度；taskId 为空时返回最近一次任务（含已结束的）。
     *
     * @param taskId 任务 id，可为空
     * @return 任务快照；从未提交过任务或任务已被清理时为空
     */
    public Optional<ReindexTaskView> status(String taskId) {
        return resolve(taskId).map(Task::snapshot);
    }

    private Optional<Task> resolve(String taskId) {
        if (taskId == null || taskId.isBlank()) {
            String latest = taskOrder.peekLast();
            return latest == null ? Optional.empty() : Optional.ofNullable(tasks.get(latest));
        }
        return Optional.ofNullable(tasks.get(taskId));
    }

    /**
     * 测试与诊断用：任务内部仍保留的已完成文档 id（终态释放后应为空）。
     *
     * @param taskId 任务 id
     * @return 已完成文档 id 副本；任务不存在时为空集
     */
    Set<String> retainedCompletedDocumentIds(String taskId) {
        Task task = tasks.get(taskId);
        return task == null ? Set.of() : task.completedDocumentIds();
    }

    /**
     * 测试与诊断用：任务是否仍持有 worker / 取消作用域引用（终态释放后应为 false）。
     *
     * @param taskId 任务 id
     * @return true 表示仍持有引用
     */
    boolean retainsWorkerReferences(String taskId) {
        Task task = tasks.get(taskId);
        return task != null && task.retainsWorkerReferences();
    }

    private void startWorker(Task task, boolean clearFirst) {
        Thread worker = daemonThread(() -> execute(task, clearFirst), "rag-reindex-" + shortId(task.taskId));
        task.bindWorker(worker);
        try {
            worker.start();
        } catch (RuntimeException | Error e) {
            log.error("重建任务启动失败: taskId={}, 原因={}", task.taskId, e.toString());
            task.fail(e);
            releaseLock(task);
            trim();
        }
    }

    private void execute(Task task, boolean clearFirst) {
        try (CancellationScope scope = CancellationScope.open()) {
            task.bindScope(scope);
            // 租约由提交/恢复线程获取，执行线程是新建的 worker：先转交所有权，
            // 让服务层门控把本线程识别为持锁者。
            task.transferLeaseToCurrentThread();
            try {
                RagService.RebuildResult result =
                        ragService.reindexArchived(clearFirst, task, task.completedDocumentIds());
                if ("rebuild".equals(task.mode) && !result.aborted() && !task.isCancelled()
                        && task.isWritable()) {
                    cleanupOrphans(task);
                }
                task.finish();
            } catch (Exception e) {
                log.error("重建任务失败: taskId={}, 原因={}", task.taskId, e.toString());
                task.fail(e);
            } catch (Throwable t) {
                // Error（如 OOM）也必须让任务进入终态，否则状态会永久停在 reindexing
                log.error("重建任务异常终止: taskId={}, 原因={}", task.taskId, t.toString());
                task.fail(t);
                throw t;
            } finally {
                activity.clearCurrentThreadLease();
            }
        } finally {
            releaseLock(task);
            Thread.interrupted();
            trim();
        }
    }

    /**
     * 全量重建完成后的孤儿清理；失败只告警，不影响已成功的重建。
     */
    private void cleanupOrphans(Task task) {
        try {
            CleanupResult cleanup = ragService.cleanupOrphans();
            if (cleanup == null) {
                return;
            }
            log.info("重建任务孤儿清理完成: taskId={}, parentPoints={}, orphanParents={}",
                    task.taskId, cleanup.parentPoints(), cleanup.orphanParents());
        } catch (Exception e) {
            log.warn("重建任务孤儿清理失败（不影响重建结果）: taskId={}, 原因={}",
                    task.taskId, e.toString());
        }
    }

    /**
     * 释放任务写锁；按租约令牌比较，避免误放后续任务的锁。
     */
    private synchronized void releaseLock(Task task) {
        if (task.isSuspendedForRestart()) {
            // 服务关闭挂起：由 shutdown() 统一处理写锁
            return;
        }
        if (Objects.equals(runningTaskId.get(), task.taskId)) {
            runningTaskId.set(null);
            task.markLockReleased();
        }
        releaseLease(task);
    }

    /**
     * 从任务字段取出并释放租约；任务未持有租约时为空操作。
     */
    private void releaseLease(Task task) {
        if (task == null) {
            return;
        }
        IndexActivityGuard.Lease lease = task.takeLease();
        if (lease != null) {
            activity.release(lease);
        }
    }

    /**
     * 带单调序号的任务快照：序号在任务监视器内分配，落盘时据此拒绝旧快照覆盖新快照。
     *
     * @param sequence  快照序号
     * @param persisted 待落盘内容
     */
    private record SequencedSnapshot(long sequence, ReindexStateStore.PersistedTask persisted) {
    }

    /**
     * 持久化任务状态（submit / shutdown 等未持有任务监视器的路径）：
     * 在任务监视器内取快照，写盘在监视器外执行。
     */
    private void persist(Task task) {
        SequencedSnapshot snapshot;
        synchronized (task) {
            snapshot = task.captureLocked();
        }
        savePersisted(task, snapshot);
    }

    /**
     * 落盘快照：同一任务内按序号单调保存，旧快照不会覆盖新快照；失败只告警，不打断重建。
     *
     * <p>序号比较在 {@link Task#saveMonitor} 内完成并与保存原子化：两个线程分别持有新/旧快照时，
     * 无论谁先拿到锁，后到的旧快照都会因序号更小被丢弃。只有保存成功才推进
     * {@code lastSavedSequence}：保存失败时磁盘仍是更早的状态，后续旧快照不会被误判为“已更新”。
     *
     * <p>落盘之后释放终态任务的常驻内存（{@link Task#releaseTerminalMemory()}，非终态为空操作）：
     * 终态快照已持久化，内存中的已完成集合与 worker/scope 引用不再需要。
     *
     * @param task     任务
     * @param snapshot 监视器外取得的快照，可为 null（快照构建失败）
     */
    private void savePersisted(Task task, SequencedSnapshot snapshot) {
        if (snapshot == null) {
            return;
        }
        synchronized (task.saveMonitor) {
            if (snapshot.sequence() < task.lastSavedSequence) {
                log.debug("丢弃过期重建任务快照: taskId={}, sequence={}, saved={}",
                        task.taskId, snapshot.sequence(), task.lastSavedSequence);
                return;
            }
            try {
                stateStore.save(snapshot.persisted());
                task.lastSavedSequence = snapshot.sequence();
            } catch (Exception e) {
                log.warn("重建任务状态持久化失败: taskId={}, 原因={}", task.taskId, e.toString());
            }
        }
        task.releaseTerminalMemory();
    }

    /**
     * 看门狗：只做“标记停滞”，硬超时才撤销写权限并中断；任何异常都不能让定时任务停止。
     */
    private void checkStalled() {
        try {
            String taskId = runningTaskId.get();
            if (taskId == null) {
                return;
            }
            Task task = tasks.get(taskId);
            if (task == null || task.isTerminal() || task.isRevoked() || task.isInterrupted()) {
                return;
            }

            RagProperties.Reindex config = properties.getReindex();
            long idleSeconds = task.idleSeconds();
            if (config.getStallTimeoutSeconds() <= 0) {
                task.clearStalled();
            } else if (idleSeconds < config.getStallTimeoutSeconds()) {
                task.clearStalled();
            } else if (task.markStalled()) {
                ReindexTaskView view = task.snapshot();
                log.warn("重建任务疑似停滞: taskId={}, status={}, 当前文档={}, 已 {} 秒无进度（阈值 {} 秒）",
                        taskId, view.status(), view.currentDocumentId(), idleSeconds,
                        config.getStallTimeoutSeconds());
            }
            if (config.getHardTimeoutSeconds() > 0 && idleSeconds >= config.getHardTimeoutSeconds()) {
                forceTimeout(task, idleSeconds, config);
            }
        } catch (Exception e) {
            log.warn("重建看门狗检查失败: {}", e.toString());
        }
    }

    /**
     * 硬超时：撤销写权限 → 取消在途调用 → 中断线程 → 等退出 → 必要时宽限期后强制释放锁。
     */
    private void forceTimeout(Task task, long idleSeconds, RagProperties.Reindex config) {
        if (!task.taskId.equals(runningTaskId.get())) {
            return;
        }
        String reason = "看门狗：连续 " + idleSeconds + " 秒无进度，已强制终止";
        if (!task.revoke(reason)) {
            return;
        }
        log.error("重建任务硬超时，已撤销写权限、取消在途调用并中断线程: taskId={}, 已 {} 秒无进度",
                task.taskId, idleSeconds);

        long joinMs = TimeUnit.SECONDS.toMillis(Math.max(1, config.getJoinTimeoutSeconds()));
        // 等待worker线程真实退出（终态可能先于孤儿清理等收尾工作置位，不能以终态代替线程退出）
        Thread worker = task.workerThread();
        boolean exited;
        if (worker == null) {
            exited = task.awaitTerminal(joinMs);
        } else {
            try {
                worker.join(joinMs);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            exited = !worker.isAlive();
        }
        if (exited) {
            releaseLock(task);
            log.error("重建任务已被看门狗终止: taskId={}", task.taskId);
            trim();
            return;
        }

        long graceSeconds = config.effectiveRecoveryGraceSeconds(qdrantProperties.getRequestTimeoutMs());
        long graceMs = TimeUnit.SECONDS.toMillis(graceSeconds);
        task.markLockReleaseAt(System.currentTimeMillis() + graceMs);
        log.error("重建工作线程未在 {} 秒内退出，写权限已撤销；{} 秒宽限期后强制释放任务锁: taskId={}",
                config.getJoinTimeoutSeconds(), graceSeconds, task.taskId);
        try {
            watchdog.schedule(() -> releaseAfterGrace(task), graceMs, TimeUnit.MILLISECONDS);
        } catch (RejectedExecutionException e) {
            releaseAfterGrace(task);
        }
    }

    /**
     * 宽限期到期：强制释放任务锁。旧任务已无写权限，此时新任务可安全接管。
     */
    private void releaseAfterGrace(Task task) {
        try {
            if (Objects.equals(runningTaskId.get(), task.taskId)) {
                runningTaskId.set(null);
                log.error("重建任务宽限期已过，已强制释放任务锁: taskId={}", task.taskId);
            }
            task.markLockReleased();
            task.abortRevoked();
            releaseLease(task);
            trim();
        } catch (Exception e) {
            log.warn("重建任务宽限期释放锁失败: taskId={}, 原因={}", task.taskId, e.toString());
        }
    }

    /**
     * 只清理已结束的任务（内存 + 磁盘）；最老的未终态任务会让本轮清理暂停，
     * 避免误删正在执行的任务，但其之前已收集的 stale id 仍要删除。
     *
     * <p>待删 id 在服务监视器内收集，后端删除在监视器外逐个执行：只有删除成功才摘除内存条目；
     * 删除失败立即停止本轮，保留条目到下轮重试，避免重启后残留行复活。
     */
    private void trim() {
        List<String> stale = new ArrayList<>();
        synchronized (this) {
            int excess = taskOrder.size() - MAX_RETAINED_TASKS;
            Iterator<String> iterator = taskOrder.iterator();
            while (excess > 0 && iterator.hasNext()) {
                String oldest = iterator.next();
                Task task = tasks.get(oldest);
                if (task != null && !task.isTerminal()) {
                    // 只停止继续收集：已收集的 stale id 仍要删除；下一轮再从该任务处停止
                    break;
                }
                stale.add(oldest);
                excess--;
            }
        }
        for (String taskId : stale) {
            if (!stateStore.delete(taskId)) {
                return;
            }
            synchronized (this) {
                Task task = tasks.get(taskId);
                taskOrder.remove(taskId);
                if (task != null) {
                    tasks.remove(taskId, task);
                }
            }
        }
    }

    @PreDestroy
    void shutdown() {
        watchdog.shutdownNow();
        String taskId = runningTaskId.get();
        Task task = taskId == null ? null : tasks.get(taskId);
        if (task == null || task.isTerminal() || task.isRevoked()) {
            releaseLease(task);
            return;
        }
        task.suspendForRestart();
        try {
            task.awaitTerminal(TimeUnit.SECONDS.toMillis(2));
        } catch (Exception e) {
            log.debug("等待重建线程退出失败: taskId={}, 原因={}", task.taskId, e.toString());
        }
        // 工作线程可能已写入终态：以“中断待续接”状态覆盖
        persist(task);
        releaseLease(task);
        log.warn("服务关闭：重建任务已保存为 interrupted，重启后自动续接: taskId={}",
                task.taskId);
    }

    private static Thread daemonThread(Runnable runnable, String name) {
        Thread thread = new Thread(runnable, name);
        thread.setDaemon(true);
        return thread;
    }

    private static String shortId(String taskId) {
        return taskId.length() <= 8 ? taskId : taskId.substring(0, 8);
    }

    private static String activityLabel(String taskId) {
        return IndexActivityGuard.reindex(taskId);
    }

    /**
     * 任务快照（JSON 字段名即 record 组件名）。
     *
     * @param taskId            任务 id
     * @param mode              {@code reindex} 或 {@code rebuild}
     * @param status            queued / clearing / reindexing / interrupted / completed / aborted / cancelled / failed
     * @param total             待重切文档总数
     * @param processed         已处理数
     * @param succeeded         成功数
     * @param failed            失败数
     * @param percent           进度百分比（0-100，按 processed/total 估算）
     * @param currentDocumentId 当前/最近处理的文档 id
     * @param lastProgressAt    最近一次进度事件时间（ISO-8601），用于判断停滞
     * @param stalled           是否超过停滞阈值但仍在运行
     * @param cancelRequested   是否已收到取消请求（协作式，当前文档处理完后停止）
     * @param startedAt         任务创建时间（ISO-8601）
     * @param finishedAt        结束时间（ISO-8601），未结束为 null
     * @param aborted           是否因连续失败中止
     * @param error             失败原因，成功时为 null
     * @param revoked           写权限是否已被看门狗撤销（撤销后旧任务不能再写索引）
     * @param lockReleaseAt     宽限期结束时间（ISO-8601）；只有“已撤销但线程未退出”时非空
     */
    public record ReindexTaskView(
            String taskId,
            String mode,
            String status,
            int total,
            int processed,
            int succeeded,
            int failed,
            int percent,
            String currentDocumentId,
            String lastProgressAt,
            boolean stalled,
            boolean cancelRequested,
            String startedAt,
            String finishedAt,
            boolean aborted,
            String error,
            boolean revoked,
            String lockReleaseAt) {
    }

    /**
     * 可变任务状态 + 进度监听器实现（{@link ReindexListener}）。
     */
    private final class Task implements ReindexListener {

        private final String taskId;
        private final String mode;
        private final String startedAt;
        private final Set<String> completedDocumentIds = new LinkedHashSet<>();
        private String status = "queued";
        private int total;
        private int processed;
        private int succeeded;
        private int failed;
        private String currentDocumentId;
        private long lastProgressAtMillis = System.currentTimeMillis();
        private int pendingCheckpointDocs;
        private long lastCheckpointAtMillis = System.currentTimeMillis();
        private String finishedAt;
        private String error;
        private boolean terminal;
        private boolean stalled;
        private boolean cancelRequested;
        private boolean hardTimeoutTriggered;
        private boolean revoked;
        private boolean cleared;
        private boolean suspendedForRestart;
        private long lockReleaseAtMillis;
        private Thread workerThread;
        private CancellationScope scope;
        private IndexActivityGuard.Lease lease;
        /** 快照序号：只在任务监视器内递增，决定落盘顺序。 */
        private long persistSequence;
        /** 已成功落盘的最大序号：由 {@link #saveMonitor} 保护。 */
        private long lastSavedSequence;
        /** 落盘串行化锁：与任务监视器分离，慢 IO 不阻塞进度更新与看门狗。 */
        private final Object saveMonitor = new Object();

        private Task(String taskId, String mode, int total) {
            this.taskId = taskId;
            this.mode = mode;
            this.total = total;
            this.startedAt = Instant.now().toString();
        }

        private Task(ReindexStateStore.PersistedTask persisted) {
            ReindexTaskView view = persisted.view();
            this.taskId = view.taskId();
            this.mode = view.mode();
            this.startedAt = view.startedAt();
            this.status = view.status();
            this.total = view.total();
            this.processed = view.processed();
            this.succeeded = view.succeeded();
            this.failed = view.failed();
            this.currentDocumentId = view.currentDocumentId();
            this.lastProgressAtMillis = parseMillis(view.lastProgressAt());
            this.finishedAt = view.finishedAt();
            this.error = view.error();
            this.terminal = TERMINAL_STATUSES.contains(view.status());
            this.revoked = view.revoked();
            this.cancelRequested = view.cancelRequested();
            this.cleared = persisted.cleared();
            // 终态任务不可续接：不再加载已完成集合，避免恢复出的历史任务常驻大集合
            if (!terminal && persisted.completedDocumentIds() != null) {
                this.completedDocumentIds.addAll(persisted.completedDocumentIds());
            }
        }

        @Override
        public void onProgress(ReindexProgress progress) {
            SequencedSnapshot snapshot = null;
            synchronized (this) {
                if (terminal) {
                    return;
                }
                lastProgressAtMillis = System.currentTimeMillis();
                stalled = false;
                if (progress.total() > 0) {
                    total = progress.total();
                }
                processed = progress.processed();
                succeeded = progress.succeeded();
                failed = progress.failed();
                currentDocumentId = progress.currentDocumentId();
                switch (progress.stage()) {
                    case CLEARING -> status = "clearing";
                    case REINDEXING -> status = "reindexing";
                    case COMPLETED -> snapshot = markTerminal(
                            hardTimeoutTriggered ? "failed" : "completed");
                    case ABORTED -> snapshot = markTerminal("aborted");
                    case CANCELLED -> snapshot = markTerminal(
                            hardTimeoutTriggered ? "failed" : "cancelled");
                }
            }
            savePersisted(this, snapshot);
        }

        @Override
        public void onCleared() {
            SequencedSnapshot snapshot;
            synchronized (this) {
                if (terminal) {
                    return;
                }
                cleared = true;
                snapshot = captureLocked();
            }
            savePersisted(this, snapshot);
        }

        @Override
        public void onDocumentFinished(String documentId, boolean success) {
            SequencedSnapshot snapshot = null;
            synchronized (this) {
                if (terminal) {
                    return;
                }
                if (success) {
                    completedDocumentIds.add(documentId);
                }
                pendingCheckpointDocs++;
                long now = System.currentTimeMillis();
                // 间隔随已完成数量放大（约 10%）：崩溃最多重做约 10% 或 5 秒进度，
                // 重做幂等（point id 确定性生成）
                if (pendingCheckpointDocs >= checkpointInterval()
                        || now - lastCheckpointAtMillis >= CHECKPOINT_EVERY_MILLIS) {
                    snapshot = captureLocked();
                    pendingCheckpointDocs = 0;
                    lastCheckpointAtMillis = now;
                }
            }
            savePersisted(this, snapshot);
        }

        @Override
        public synchronized boolean isCancelled() {
            return cancelRequested;
        }

        @Override
        public synchronized boolean isWritable() {
            return !revoked && !suspendedForRestart
                    && activity.isHeldBy(activityLabel(taskId));
        }

        private synchronized void bindWorker(Thread thread) {
            workerThread = thread;
        }

        private synchronized void bindLease(IndexActivityGuard.Lease acquired) {
            lease = acquired;
        }

        private synchronized IndexActivityGuard.Lease takeLease() {
            IndexActivityGuard.Lease current = lease;
            lease = null;
            return current;
        }

        private synchronized boolean hasLease() {
            return lease != null;
        }

        /**
         * 把任务租约转交给当前（worker）线程；无租约时为空操作。
         */
        private synchronized void transferLeaseToCurrentThread() {
            if (lease != null) {
                lease.transferToCurrentThread();
            }
        }

        private synchronized Thread workerThread() {
            return workerThread;
        }

        private synchronized boolean retainsWorkerReferences() {
            return workerThread != null || scope != null;
        }

        private synchronized void bindScope(CancellationScope cancellationScope) {
            scope = cancellationScope;
        }

        private synchronized long idleSeconds() {
            return Math.max(0, (System.currentTimeMillis() - lastProgressAtMillis) / 1000);
        }

        private synchronized boolean markStalled() {
            if (stalled) {
                return false;
            }
            stalled = true;
            return true;
        }

        private synchronized void clearStalled() {
            stalled = false;
        }

        private void requestCancel() {
            SequencedSnapshot snapshot;
            synchronized (this) {
                cancelRequested = true;
                snapshot = captureLocked();
            }
            savePersisted(this, snapshot);
        }

        private synchronized boolean isCancelRequested() {
            return cancelRequested;
        }

        private synchronized boolean isInterrupted() {
            return STATUS_INTERRUPTED.equals(status);
        }

        private void markInterrupted() {
            SequencedSnapshot snapshot;
            synchronized (this) {
                if (terminal) {
                    return;
                }
                status = STATUS_INTERRUPTED;
                stalled = false;
                cancelRequested = false;
                hardTimeoutTriggered = false;
                lastProgressAtMillis = System.currentTimeMillis();
                workerThread = null;
                scope = null;
                snapshot = captureLocked();
            }
            savePersisted(this, snapshot);
        }

        /**
         * 服务关闭时挂起任务：停止写入并中断线程，但把状态落盘为 {@code interrupted}，
         * 同时保留任务锁，重启后自动/手动续接。
         *
         * <p>与 {@link #revoke(String)} 的区别：撤销是单向失败，不期望续接。
         */
        private void suspendForRestart() {
            SequencedSnapshot snapshot;
            synchronized (this) {
                if (terminal) {
                    return;
                }
                suspendedForRestart = true;
                status = STATUS_INTERRUPTED;
                finishedAt = null;
                error = null;
                stalled = false;
                // cancelRequested/revoked 保留不重置：关停前用户已请求的取消意图必须跨重启存活，
                // 否则恢复后会被当作可续接任务重新执行
                hardTimeoutTriggered = false;
                lastProgressAtMillis = System.currentTimeMillis();
                if (scope != null) {
                    scope.cancel();
                }
                if (workerThread != null) {
                    workerThread.interrupt();
                }
                snapshot = captureLocked();
            }
            savePersisted(this, snapshot);
        }

        private synchronized boolean isSuspendedForRestart() {
            return suspendedForRestart;
        }

        /**
         * 供 {@code persist(Task)} 使用：无论工作线程随后写入什么终态，
         * 关停期间落盘的都是可续接的 {@code interrupted} 快照。
         */
        private synchronized ReindexTaskView interruptedSnapshot() {
            int percent = total <= 0 ? 0 : (int) Math.round(processed * 100.0 / total);
            return new ReindexTaskView(taskId, mode, STATUS_INTERRUPTED, total, processed,
                    succeeded, failed, percent, currentDocumentId,
                    Instant.now().toString(), false, cancelRequested, startedAt, null, false, null,
                    revoked, null);
        }

        /**
         * 在任务监视器内构建待落盘快照并分配单调序号（调用方必须持有本对象监视器）。
         *
         * <p>快照构建失败只告警并返回 null：持久化是尽力而为，绝不能反过来打断重建。
         *
         * @return 带序号的快照；构建失败时为 null
         */
        private SequencedSnapshot captureLocked() {
            long sequence = ++persistSequence;
            try {
                ReindexTaskView view = suspendedForRestart ? interruptedSnapshot() : snapshot();
                return new SequencedSnapshot(sequence,
                        new ReindexStateStore.PersistedTask(view, cleared, completedDocumentIds()));
            } catch (Exception e) {
                log.warn("重建任务状态快照失败: taskId={}, 原因={}", taskId, e.toString());
                return null;
            }
        }

        /**
         * 从 interrupted 转入可执行状态；返回 null 表示不能续接。
         *
         * <p>由 {@code resume()} 在任务同步块内调用，快照由调用方在锁外落盘。
         *
         * @return 待落盘快照；不能续接时为 null
         */
        private SequencedSnapshot beginResume() {
            synchronized (this) {
                if (terminal || !STATUS_INTERRUPTED.equals(status)) {
                    return null;
                }
                status = "queued";
                finishedAt = null;
                error = null;
                stalled = false;
                cancelRequested = false;
                revoked = false;
                suspendedForRestart = false;
                hardTimeoutTriggered = false;
                lastProgressAtMillis = System.currentTimeMillis();
                return captureLocked();
            }
        }

        /**
         * 撤销写权限：单向操作，成功后旧任务不可能恢复写入。
         *
         * @param reason 失败原因
         * @return true 表示本次调用完成了撤销
         */
        private boolean revoke(String reason) {
            SequencedSnapshot snapshot;
            synchronized (this) {
                if (terminal || revoked) {
                    return false;
                }
                revoked = true;
                cancelRequested = true;
                hardTimeoutTriggered = true;
                if (error == null) {
                    error = reason;
                }
                if (scope != null) {
                    scope.cancel();
                }
                if (workerThread != null) {
                    workerThread.interrupt();
                }
                snapshot = captureLocked();
            }
            savePersisted(this, snapshot);
            return true;
        }

        private synchronized boolean isRevoked() {
            return revoked;
        }

        private synchronized boolean isCleared() {
            return cleared;
        }

        private synchronized int completedCount() {
            return completedDocumentIds.size();
        }

        /**
         * 检查点间隔：至少 {@value ReindexTaskService#CHECKPOINT_EVERY_DOCS} 篇，
         * 随已完成数量放大到约 10%（{@code max(20, 已完成/10)}），
         * 因此崩溃续接最多重做约 10% 的已完成文档。
         *
         * <p>调用方必须持有任务监视器。
         *
         * @return 当前检查点间隔（篇）
         */
        private int checkpointInterval() {
            return Math.max(CHECKPOINT_EVERY_DOCS, completedDocumentIds.size() / 10);
        }

        private synchronized Set<String> completedDocumentIds() {
            return Set.copyOf(completedDocumentIds);
        }

        private synchronized void markLockReleaseAt(long millis) {
            lockReleaseAtMillis = millis;
        }

        private synchronized void markLockReleased() {
            lockReleaseAtMillis = 0L;
        }

        private void finish() {
            SequencedSnapshot snapshot;
            synchronized (this) {
                if (terminal) {
                    return;
                }
                snapshot = markTerminal(hardTimeoutTriggered ? "failed" : "completed");
            }
            savePersisted(this, snapshot);
        }

        private void fail(Throwable throwable) {
            SequencedSnapshot snapshot;
            synchronized (this) {
                if (terminal) {
                    return;
                }
                if (error == null) {
                    error = rootMessage(throwable);
                }
                snapshot = markTerminal("failed");
            }
            savePersisted(this, snapshot);
        }

        /**
         * 宽限期结束：无论线程是否退出，任务都必须进入 failed 终态。
         */
        private void abortRevoked() {
            SequencedSnapshot snapshot;
            synchronized (this) {
                if (terminal) {
                    return;
                }
                if (error == null) {
                    error = "重建任务已撤销写权限";
                }
                snapshot = markTerminal("failed");
            }
            savePersisted(this, snapshot);
        }

        /**
         * 放弃（重启时中断的任务）：直接进入 cancelled 终态。
         */
        private void abandon() {
            SequencedSnapshot snapshot;
            synchronized (this) {
                if (terminal || workerThread != null) {
                    // 仅无工作线程挂起/待续接的任务可被放弃；运行中任务走协作取消路径
                    return;
                }
                cancelRequested = true;
                snapshot = markTerminal("cancelled");
            }
            savePersisted(this, snapshot);
        }

        /**
         * 置终态并捕获待落盘快照（调用方必须持有监视器）：先唤醒等待者，再由调用方锁外落盘。
         *
         * @param finalStatus 终态
         * @return 带序号的快照
         */
        private SequencedSnapshot markTerminal(String finalStatus) {
            status = finalStatus;
            finishedAt = Instant.now().toString();
            terminal = true;
            if (recoveredTask == this) {
                recoveredTask = null;
            }
            notifyAll();
            return captureLocked();
        }

        /**
         * 终态快照落盘后释放常驻内存：终态任务不可续接，已完成集合与 worker/scope 引用
         * 不再需要；对外状态视图（processed/succeeded 等）不受影响。
         *
         * <p>由 {@link #savePersisted(Task, SequencedSnapshot)} 在落盘之后调用，非终态为空操作。
         */
        private synchronized void releaseTerminalMemory() {
            if (!terminal) {
                return;
            }
            completedDocumentIds.clear();
            workerThread = null;
            scope = null;
        }

        private synchronized boolean isTerminal() {
            return terminal;
        }

        private synchronized boolean awaitTerminal(long millis) {
            long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(Math.max(1, millis));
            while (!terminal) {
                long remaining = deadline - System.nanoTime();
                if (remaining <= 0) {
                    return false;
                }
                try {
                    TimeUnit.NANOSECONDS.timedWait(this, remaining);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    return false;
                }
            }
            return true;
        }

        private synchronized ReindexTaskView snapshot() {
            int percent = total <= 0 ? 0 : (int) Math.round(processed * 100.0 / total);
            String releaseAt = lockReleaseAtMillis <= 0
                    ? null
                    : Instant.ofEpochMilli(lockReleaseAtMillis).toString();
            return new ReindexTaskView(taskId, mode, status, total, processed, succeeded, failed,
                    percent, currentDocumentId, Instant.ofEpochMilli(lastProgressAtMillis).toString(),
                    stalled, cancelRequested, startedAt, finishedAt, "aborted".equals(status), error,
                    revoked, releaseAt);
        }

        private static long parseMillis(String instant) {
            if (instant == null || instant.isBlank()) {
                return System.currentTimeMillis();
            }
            try {
                return Instant.parse(instant).toEpochMilli();
            } catch (RuntimeException e) {
                return System.currentTimeMillis();
            }
        }

        private static String rootMessage(Throwable throwable) {
            Throwable cause = throwable;
            while (cause.getCause() != null && cause.getCause() != cause) {
                cause = cause.getCause();
            }
            String message = cause.getMessage();
            return (message == null || message.isBlank()) ? cause.getClass().getSimpleName() : message;
        }
    }
}
