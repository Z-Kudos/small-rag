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

import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

/**
 * 异步重建任务：提交后立即返回 taskId，由后台线程执行，进度快照持久化到向量库后端。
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
 * <p>持久化（{@link ReindexStateStore}）：任务快照写入向量库后端的独立命名空间
 * （Qdrant 为 {@code <rag.qdrant.collection-name>_reindex_state} 集合，SQLite 为同文件
 * {@code reindex_state} 表），跟随该后端的持久化策略，不依赖应用容器的文件系统；
 * 快照保留最近 {@value ReindexTaskRegistry#MAX_RETAINED_TASKS} 个。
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
 * <p>线程模型：每个任务独立 daemon 线程；同一时刻只允许一个任务（活动锁互斥 + runningTaskId），
 * 没有排队或调度器，锁被占用时新的提交直接报错。卡死的线程由看门狗撤销写权限，
 * 并在 join 超时后经宽限期强制释放任务锁，而不是让后续任务排队等待。
 *
 * @author zjk
 */
@Component
@Slf4j
public class ReindexTaskService {

    /**
     * 状态不可读时的后台重载间隔（秒）：看门狗周期性重试，成功后无需重启。
     */
    static final long STATE_RELOAD_INTERVAL_SECONDS = 30;

    /**
     * 关停时等待 worker 退出的上限（毫秒）：恰好在中断后给 worker 一个收尾窗口，
     * 与 join-timeout-seconds 的“硬超时后等待”语义不同，后者由配置控制。
     */
    static final long SHUTDOWN_WAIT_MS = 2_000L;

    private final RagService ragService;
    private final DocumentArchive documentArchive;
    private final RagProperties properties;
    private final QdrantProperties qdrantProperties;
    private final ReindexStateStore stateStore;
    private final IndexActivityGuard activity;
    private final ScheduledExecutorService watchdog;
    private final ReindexTaskRegistry registry;

    /**
     * 重启后有未完成任务待处理（即使活动锁暂时被其他活动占用）。
     *
     * <p>是否已拿到活动锁由 {@link ReindexTask#hasLease()} 区分：拿不到锁时任务仍需对
     * 启动流程可见，否则自动重切不会跳过、自动续接也没有重试入口。
     */
    private volatile ReindexTask pendingRecoveredTask;

    /**
     * 启动时状态后端不可读：持久化任务暂时不可见。
     *
     * <p>置位期间 {@link #submit(String, boolean)}、{@link #resume(String)}、
     * {@link #cancel(String)} 与 {@link #status(String)} 都以明确错误拒绝，避免覆盖不可见状态；
     * {@link #hasRecoveredTask()} 保守返回 true，让启动自动重切跳过。
     * 看门狗每 {@value #STATE_RELOAD_INTERVAL_SECONDS} 秒重试读取，成功后恢复任务并清除标志。
     */
    private volatile boolean stateUnreadable;

    /**
     * {@link #resume(String)} 与 {@link #shutdown()} 的生命周期互斥：关停的
     * “挂起 → 落盘 → 释放锁” 不得与续接的 “认领 → 落盘 → 启动 worker” 交错，
     * 否则会在关停后启动无锁的孤儿 worker 并覆盖续接状态。
     */
    private final Object lifecycleMonitor = new Object();

    /** 已进入关停流程：由 {@link #lifecycleMonitor} 保护，之后拒绝提交 / 续接 / 取消。 */
    private boolean shuttingDown;

    public ReindexTaskService(RagService ragService, DocumentArchive documentArchive,
            RagProperties properties, QdrantProperties qdrantProperties, ReindexStateStore stateStore,
            IndexActivityGuard activity) {
        this.ragService = ragService;
        this.documentArchive = documentArchive;
        this.properties = properties;
        this.qdrantProperties = qdrantProperties;
        this.stateStore = stateStore;
        this.activity = activity;
        this.registry = new ReindexTaskRegistry(stateStore);
        this.watchdog = Executors.newSingleThreadScheduledExecutor(
                runnable -> daemonThread(runnable, "rag-reindex-watchdog"));
        RagProperties.Reindex config = properties.getReindex();
        if (config.getStallTimeoutSeconds() > 0 || config.getHardTimeoutSeconds() > 0) {
            long interval = config.effectiveCheckIntervalSeconds();
            watchdog.scheduleWithFixedDelay(this::checkStalled, interval, interval, TimeUnit.SECONDS);
        }
        watchdog.scheduleWithFixedDelay(this::reloadStateIfUnreadable,
                STATE_RELOAD_INTERVAL_SECONDS, STATE_RELOAD_INTERVAL_SECONDS, TimeUnit.SECONDS);
        restore();
    }

    /**
     * 从状态存储恢复任务快照。单实例下不需要跨副本租约：最近一个未完成任务直接标为
     * {@code interrupted}，等待自动/手动续接；仍在进程内获取 {@link IndexActivityGuard} 活动锁。
     *
     * <p>读取失败时置 {@link #stateUnreadable} 并拒绝任务操作，由看门狗每
     * {@value #STATE_RELOAD_INTERVAL_SECONDS} 秒重试（{@link #reloadStateIfUnreadable()}）。
     */
    private void restore() {
        try {
            restoreTasks(stateStore.loadAllOrThrow());
            stateUnreadable = false;
        } catch (Exception e) {
            stateUnreadable = true;
            log.error("重建任务状态不可读，任务操作暂时被拒绝（后台每 {} 秒重试）: {}",
                    STATE_RELOAD_INTERVAL_SECONDS, e.toString());
        }
    }

    /**
     * 后台重载不可读的状态：成功后恢复任务并清除标志，不要求重启；失败保持标志并继续拒绝操作。
     */
    void reloadStateIfUnreadable() {
        if (!stateUnreadable) {
            return;
        }
        try {
            restoreTasks(stateStore.loadAllOrThrow());
            stateUnreadable = false;
            log.warn("重建任务状态已恢复可读，任务操作解除限制");
            // 启动时不可读会让 ApplicationReadyEvent 的自动续接直接返回；恢复后在此补一次，
            // 否则任务停在 interrupted 并长期占用活动锁，启动自动重切也已跳过
            ReindexTask task = pendingRecoveredTask;
            if (task != null && properties.getReindex().isResumeOnStartup()) {
                try {
                    resume(task.taskId);
                } catch (Exception e) {
                    log.error("状态恢复后自动续接失败，可手动 rag_task_resume 或 rag_task_cancel: "
                            + "taskId={}, 原因={}", task.taskId, e.toString());
                }
            }
        } catch (Exception e) {
            log.warn("重建任务状态仍不可读，{} 秒后重试: {}", STATE_RELOAD_INTERVAL_SECONDS,
                    e.toString());
        }
    }

    private void restoreTasks(List<ReindexStateStore.PersistedTask> persistedTasks) {
        for (ReindexStateStore.PersistedTask persisted : persistedTasks) {
            if (registry.get(persisted.view().taskId()) == null) {
                registry.add(new ReindexTask(persisted, activity, stateStore, this::onTaskTerminal));
            }
        }
        registry.trim();

        ReindexTask candidate = registry.latestUnfinished();
        if (candidate == null) {
            return;
        }
        // 其余未终态任务（正常单互斥下不可达）逐个放弃，避免陈旧状态残留且无人可续接
        for (ReindexTask other : registry.all()) {
            if (other != candidate && !other.isTerminal()) {
                // abandon 只接受 interrupted：先把陈旧任务归入可放弃状态
                other.markInterrupted();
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
            candidate.markInterrupted();
            candidate.abandon();
            log.info("重启前已请求取消重建任务，直接置为 cancelled: taskId={}", candidate.taskId);
            return;
        }
        candidate.markInterrupted();
        // 先把“有待恢复任务”暴露给启动流程，再尝试取锁：锁被占用时任务也不能隐身
        pendingRecoveredTask = candidate;
        Optional<IndexActivityGuard.Lease> lease = activity.tryAcquire(activityLabel(candidate.taskId));
        if (lease.isEmpty()) {
            // 锁被他者占用：快照已落盘为 interrupted，但不自称持锁、不占 runningTaskId，
            // 待锁释放后由 resume() 的 ensureActivity 补取（否则与“持有锁”宣称矛盾）
            log.warn("恢复重建任务时索引活动锁已被占用: taskId={}, owner={}",
                    candidate.taskId, activity.owner().orElse("unknown"));
            return;
        }
        candidate.bindLease(lease.get());
        // 租约已绑定到任务：构造线程的 ThreadLocal 登记不再需要（由 worker 转交所有权）
        activity.clearCurrentThreadLease();
        registry.restoreRunning(candidate.taskId);
        ReindexTaskView view = candidate.snapshot();
        log.warn("恢复未完成的重建任务，等待续接: taskId={}, mode={}, processed={}/{}",
                view.taskId(), view.mode(), view.processed(), view.total());
    }

    /**
     * 任务进入终态时清除“重启待续接”标记（原在任务状态机内完成）。
     *
     * @param task 进入终态的任务
     */
    private void onTaskTerminal(ReindexTask task) {
        if (pendingRecoveredTask == task) {
            pendingRecoveredTask = null;
        }
    }

    /**
     * @return 是否存在重启时恢复出来、等待续接的重建任务（不要求活动锁已到手）；
     *         状态不可读时保守返回 true，让启动自动重切跳过
     */
    public boolean hasRecoveredTask() {
        return stateUnreadable || pendingRecoveredTask != null;
    }

    /**
     * 应用就绪后按配置自动续接重启前未完成的任务。
     */
    @EventListener(ApplicationReadyEvent.class)
    @Order(0)
    public void onApplicationReady() {
        ReindexTask task = pendingRecoveredTask;
        if (task == null) {
            return;
        }
        if (!properties.getReindex().isResumeOnStartup()) {
            log.warn("重启前未完成的重建任务已保留（status=interrupted{}），"
                    + "可调用 rag_task_resume 继续或 rag_task_cancel 放弃: taskId={}",
                    task.hasLease() ? "，持有任务锁" : "，活动锁暂由其他活动占用", task.taskId);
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
        ensureStateReadable();
        if (!documentArchive.isEnabled()) {
            throw new IllegalStateException("原始文档归档不可用，无法执行该管理操作");
        }
        int total = documentArchive.listSummaries().size();
        if (total == 0 && clearFirst) {
            throw new IllegalStateException("没有归档文档，拒绝清空向量库");
        }

        String taskId = UUID.randomUUID().toString();
        String label = activityLabel(taskId);
        ReindexTask task;
        synchronized (lifecycleMonitor) {
            // 检查与“登记 + 启动 worker”必须和 shutdown() 的置位在同一监视器内：
            // 否则关停可以在检查之后、worker 启动之前完整执行，留下没有看门狗/宽限期的 worker。
            if (shuttingDown) {
                throw new IllegalStateException("服务正在关闭，无法提交重建任务");
            }
            Optional<IndexActivityGuard.Lease> lease = activity.tryAcquire(label);
            if (lease.isEmpty()) {
                throw new IllegalStateException(busyMessage(activity.owner().orElse(null)));
            }
            if (!registry.claimRunning(taskId)) {
                activity.release(lease.get());
                throw new IllegalStateException(busyMessage(registry.runningTaskId()));
            }
            task = new ReindexTask(taskId, mode, total, activity, stateStore,
                    this::onTaskTerminal);
            task.bindLease(lease.get());
            registry.add(task);
            startWorker(task, clearFirst);
        }
        // 落盘与保留窗口清理留在监视器外：快照带单调序号，worker 更新的快照不会被这里的
        // 旧快照覆盖，慢 IO 也不会阻塞 shutdown() 进入。
        registry.trim();
        task.persist();
        // 所有权已交给 worker：调用线程不再自认持有者，避免同一线程的后续写请求
        // 被 gateWrite 当作“嵌套写入”放行（只解绑 ThreadLocal，不释放锁）
        activity.clearCurrentThreadLease();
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
        ensureStateReadable();
        synchronized (lifecycleMonitor) {
            if (shuttingDown) {
                throw new IllegalStateException("服务正在关闭，无法续接重建任务: " + taskId);
            }
            ReindexTask task = registry.resolve(taskId)
                    .orElseThrow(() -> new IllegalArgumentException("没有可续接的重建任务"));
            if (task.isTerminal()) {
                throw new IllegalStateException("任务已结束，无法续接: " + task.taskId);
            }
            if (!task.isInterrupted()) {
                throw new IllegalStateException("只有 interrupted 状态的任务可以续接，当前: "
                        + task.snapshot().status());
            }
            // 并发重复 resume 以 interrupted→queued 的原子认领为准：失败者不得释放胜者锁/标记
            ReindexTask.SequencedSnapshot resumed;
            synchronized (task) {
                boolean acquiredHere = ensureActivity(task);
                boolean claimedRunningHere = false;
                if (!registry.isRunning(task.taskId)) {
                    claimedRunningHere = registry.claimRunning(task.taskId);
                    if (!claimedRunningHere) {
                        if (acquiredHere) {
                            releaseLease(task);
                        }
                        throw new IllegalStateException(busyMessage(registry.runningTaskId()));
                    }
                }
                resumed = task.beginResume();
                if (resumed == null) {
                    if (acquiredHere) {
                        releaseLease(task);
                    }
                    if (claimedRunningHere) {
                        registry.clearClaimedRunning(task.taskId);
                    }
                    throw new IllegalStateException("只有 interrupted 状态的任务可以续接，当前: "
                            + task.snapshot().status());
                }
                if (pendingRecoveredTask == task) {
                    pendingRecoveredTask = null;
                }
            }
            task.savePersisted(resumed);
            boolean clearFirst = ReindexTask.MODE_REBUILD.equals(task.mode) && !task.isCleared();
            log.info("续接重建任务: taskId={}, mode={}, 跳过已完成 {} 篇, clearFirst={}",
                    task.taskId, task.mode, task.completedCount(), clearFirst);
            startWorker(task, clearFirst);
            // 所有权已交给 worker：调用线程不再自认持有者（只解绑 ThreadLocal，不释放锁）
            activity.clearCurrentThreadLease();
            return task.snapshot();
        }
    }

    /**
     * 续接前确保索引活动锁可用（与目录导入互斥）；不持有则尝试获取并绑定到任务。
     *
     * @return true 表示本次调用获取了锁（失败回滚时只应释放自己获取的锁）；false 表示锁已由本任务持有
     */
    private boolean ensureActivity(ReindexTask task) {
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
     * 撤销宽限期需要覆盖的“在途写”超时（毫秒）。
     *
     * <p>只在 Qdrant 后端计入 gRPC deadline：SQLite 的在途写受 busy_timeout 约束，
     * 与 Qdrant 配置无关，否则 SQLite 部署会被无意义的 deadline 抬高宽限期下限。
     *
     * @return 在途写超时毫秒数；0 表示只使用配置的宽限期
     */
    long inFlightWriteTimeoutMs() {
        return properties.getVectorStore().isSqlite() ? 0L : qdrantProperties.getRequestTimeoutMs();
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
        ReindexTask owner = registry.get(taskId);
        if (owner == null) {
            return "已有索引写入活动正在执行，请先用 rag_task_status 查询: " + ownerLabel;
        }
        if (owner.isInterrupted()) {
            return "上一个重建任务在重启时中断，已保留写锁；请用 rag_task_resume 继续或 "
                    + "rag_task_cancel 放弃: " + taskId;
        }
        if (owner.isRevoked() && !owner.isTerminal()) {
            RagProperties.Reindex config = properties.getReindex();
            return "上一个重建任务已撤销写权限，正在释放写锁（等待线程退出最多 "
                    + config.getJoinTimeoutSeconds() + " 秒，之后宽限期最长 "
                    + config.effectiveRecoveryGraceSeconds(inFlightWriteTimeoutMs())
                    + " 秒），请稍后重试: " + taskId;
        }
        if (owner.isTerminal()) {
            // 终态但仍占着锁（例如宽限期释放前的 revoked 任务）：不能提示“正在执行”
            return "上一个重建任务已结束（status=" + owner.snapshot().status()
                    + "），可用 rag_task_status 查询或直接重试: " + taskId;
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
        ensureStateReadable();
        ensureNotShuttingDown("取消重建任务");
        ReindexTask task = registry.resolve(taskId)
                .orElseThrow(() -> new IllegalArgumentException("没有可取消的重建任务"));
        if (task.isTerminal()) {
            throw new IllegalStateException("任务已结束，无法取消: " + task.taskId);
        }
        if (task.isInterrupted()) {
            // abandon 在任务监视器内复查状态，并与 resume 的 beginResume 互斥：
            // 只有真正转入终态才释放锁，不得误放已续接任务的租约
            if (task.abandon()) {
                releaseLock(task);
                registry.trim();
                log.info("已放弃重启时中断的重建任务并释放写锁: taskId={}", task.taskId);
                return task.snapshot();
            }
            if (task.isTerminal()) {
                return task.snapshot();
            }
            // resume 已抢先认领：按运行中任务继续协作取消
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
     * @throws IllegalStateException 重建任务状态不可读（无法区分“无任务”与“任务不可见”）
     */
    public Optional<ReindexTaskView> status(String taskId) {
        ensureStateReadable();
        return registry.resolve(taskId).map(ReindexTask::snapshot);
    }

    /**
     * 关停开始后拒绝任务生命周期操作（取消）：与 {@link #resume(String)} / {@link #submit}
     * 的关停判定一致，避免关停窗口内改写快照。
     *
     * @param action 操作描述，用于错误文案
     */
    private void ensureNotShuttingDown(String action) {
        synchronized (lifecycleMonitor) {
            if (shuttingDown) {
                throw new IllegalStateException("服务正在关闭，无法" + action);
            }
        }
    }

    /**
     * 状态不可读时拒绝任务操作：不可见任务可能仍在持久化层，写入会覆盖它们。
     */
    private void ensureStateReadable() {
        if (stateUnreadable) {
            throw new IllegalStateException("重建任务状态暂时不可读（状态存储后端不可用），已拒绝该操作以免覆盖不可见任务；后台每 "
                    + STATE_RELOAD_INTERVAL_SECONDS + " 秒自动重试");
        }
    }

    /**
     * 测试与诊断用：任务内部仍保留的已完成文档 id（终态释放后应为空）。
     *
     * @param taskId 任务 id
     * @return 已完成文档 id 副本；任务不存在时为空集
     */
    Set<String> retainedCompletedDocumentIds(String taskId) {
        ReindexTask task = registry.get(taskId);
        return task == null ? Set.of() : task.completedDocumentIds();
    }

    /**
     * 测试与诊断用：任务是否仍持有 worker / 取消作用域引用（终态释放后应为 false）。
     *
     * @param taskId 任务 id
     * @return true 表示仍持有引用
     */
    boolean retainsWorkerReferences(String taskId) {
        ReindexTask task = registry.get(taskId);
        return task != null && task.retainsWorkerReferences();
    }

    private void startWorker(ReindexTask task, boolean clearFirst) {
        Thread worker = daemonThread(() -> execute(task, clearFirst), "rag-reindex-" + shortId(task.taskId));
        task.bindWorker(worker);
        try {
            worker.start();
        } catch (RuntimeException | Error e) {
            log.error("重建任务启动失败: taskId={}, 原因={}", task.taskId, e.toString());
            task.fail(e);
            releaseLock(task);
            registry.trim();
        }
    }

    private void execute(ReindexTask task, boolean clearFirst) {
        try (CancellationScope scope = CancellationScope.open()) {
            task.bindScope(scope);
            // 租约由提交/恢复线程获取，执行线程是新建的 worker：先转交所有权，
            // 让服务层门控把本线程识别为持锁者。
            task.transferLeaseToCurrentThread();
            try {
                RagService.RebuildResult result =
                        ragService.reindexArchived(clearFirst, task, task.completedDocumentIds());
                if (ReindexTask.MODE_REBUILD.equals(task.mode) && !result.aborted() && !task.isCancelled()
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
            registry.trim();
        }
    }

    /**
     * 全量重建完成后的孤儿清理；失败只告警，不影响已成功的重建。
     */
    private void cleanupOrphans(ReindexTask task) {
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
     *
     * <p>关停/宽限期路径的租约保留裁决见 {@link #releaseTaskLock}（T3：非 revoked 终态
     * 与存活 worker 不由关停强释）。
     */
    private synchronized void releaseLock(ReindexTask task) {
        releaseTaskLock(task, false, true);
    }

    /**
     * 释放任务锁的统一实现（F-9-3）：清运行标记与宽限期时间戳，必要时收尾 revoked 任务
     * 并释放租约。
     *
     * <p>{@code markLockReleased} 无条件执行：它只清宽限期时间戳（仅 revoked 路径非空），
     * 运行标记已被其它路径释放时同样幂等，不改变 T3 的租约保留裁决。
     *
     * @param task           目标任务
     * @param abortRevoked   是否强制收尾 revoked 任务（宽限期/关停的 revoked 分支）
     * @param releaseLeaseNow 是否在此释放租约；false 表示留给 worker finally（T3 裁决）
     * @return {@code registry.releaseRunning} 是否真正释放了运行标记（供调用方决定日志）
     */
    private boolean releaseTaskLock(ReindexTask task, boolean abortRevoked, boolean releaseLeaseNow) {
        boolean released = registry.releaseRunning(task.taskId);
        task.markLockReleased();
        if (abortRevoked) {
            task.abortRevoked();
        }
        if (releaseLeaseNow) {
            releaseLease(task);
        }
        return released;
    }

    /**
     * 从任务字段取出并释放租约；任务未持有租约时为空操作。
     */
    private void releaseLease(ReindexTask task) {
        if (task == null) {
            return;
        }
        IndexActivityGuard.Lease lease = task.takeLease();
        if (lease != null) {
            activity.release(lease);
        }
    }

    /**
     * 看门狗：只做“标记停滞”，硬超时才撤销写权限并中断；任何异常都不能让定时任务停止。
     */
    private void checkStalled() {
        try {
            String taskId = registry.runningTaskId();
            if (taskId == null) {
                return;
            }
            ReindexTask task = registry.get(taskId);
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
     * 硬超时：撤销写权限 → 取消在途调用 → 中断线程 → 异步确认线程退出 → 必要时宽限期后强制释放锁。
     *
     * <p>不在看门狗线程上 {@code join}：单线程调度器一旦阻塞，宽限期释放与状态重载都会被顺延。
     * 线程退出的确认放到 join 超时后的调度任务里；通常那时线程已退出、锁已由其 finally 释放。
     */
    private void forceTimeout(ReindexTask task, long idleSeconds, RagProperties.Reindex config) {
        if (!registry.isRunning(task.taskId)) {
            return;
        }
        // 必须在 revoke 之前捕获：revoke 会中断 worker，worker 可能很快进入终态并在
        // 落盘后由 releaseTerminalMemory 清空 worker 引用；之后再读会把“引用已清空”
        // 误当成“线程已退出”，跳过对存活线程的 join 判断而提前释放任务锁。
        Thread worker = task.workerThread();
        String reason = "看门狗：连续 " + idleSeconds + " 秒无进度，已强制终止";
        if (!task.revoke(reason)) {
            return;
        }
        log.error("重建任务硬超时，已撤销写权限、取消在途调用并中断线程: taskId={}, 已 {} 秒无进度",
                task.taskId, idleSeconds);

        long joinMs = TimeUnit.SECONDS.toMillis(Math.max(1, config.getJoinTimeoutSeconds()));
        try {
            watchdog.schedule(() -> releaseAfterJoinTimeout(task, config, worker), joinMs,
                    TimeUnit.MILLISECONDS);
        } catch (RejectedExecutionException e) {
            // 调度器已关停（关停窗口）：不再等待，直接按宽限期兜底
            releaseAfterGrace(task);
        }
    }

    /**
     * join 超时后的异步检查：线程已退出则确认释放；否则标记宽限期并调度强制释放。
     *
     * @param task   已撤销的任务
     * @param config 看门狗配置
     * @param worker 撤销前捕获的 worker 线程引用；null 表示任务本就没有 worker
     */
    private void releaseAfterJoinTimeout(ReindexTask task, RagProperties.Reindex config,
            Thread worker) {
        try {
            // 等待 worker 线程真实退出（终态可能先于孤儿清理等收尾工作置位，不能以终态代替线程退出）
            boolean exited = worker == null ? task.awaitTerminal(1) : !worker.isAlive();
            if (exited) {
                if (registry.isRunning(task.taskId)) {
                    releaseLock(task);
                    log.error("重建任务已被看门狗终止: taskId={}", task.taskId);
                    registry.trim();
                }
                return;
            }
            long graceSeconds = config.effectiveRecoveryGraceSeconds(inFlightWriteTimeoutMs());
            long graceMs = TimeUnit.SECONDS.toMillis(graceSeconds);
            task.markLockReleaseAt(System.currentTimeMillis() + graceMs);
            log.error("重建工作线程未在 {} 秒内退出，写权限已撤销；{} 秒宽限期后强制释放任务锁: taskId={}",
                    config.getJoinTimeoutSeconds(), graceSeconds, task.taskId);
            try {
                watchdog.schedule(() -> releaseAfterGrace(task), graceMs, TimeUnit.MILLISECONDS);
            } catch (RejectedExecutionException e) {
                releaseAfterGrace(task);
            }
        } catch (Exception e) {
            log.warn("重建任务宽限期调度失败: taskId={}, 原因={}", task.taskId, e.toString());
        }
    }

    /**
     * 宽限期到期：强制释放任务锁。旧任务已无写权限，此时新任务可安全接管。
     */
    private void releaseAfterGrace(ReindexTask task) {
        try {
            if (releaseTaskLock(task, true, true)) {
                log.error("重建任务宽限期已过，已强制释放任务锁: taskId={}", task.taskId);
            }
            registry.trim();
        } catch (Exception e) {
            log.warn("重建任务宽限期释放锁失败: taskId={}, 原因={}", task.taskId, e.toString());
        }
    }

    @PreDestroy
    void shutdown() {
        synchronized (lifecycleMonitor) {
            if (shuttingDown) {
                return;
            }
            shuttingDown = true;
            watchdog.shutdownNow();
            String taskId = registry.runningTaskId();
            ReindexTask task = taskId == null ? null : registry.get(taskId);
            if (task == null || task.isTerminal() || task.isRevoked()) {
                // 提前返回也要清干净：卡死的 worker 不得让 runningTaskId 永久占用，
                // revoked 任务要落 failed 终态而不是重启后依赖 restore 兜底
                if (task != null) {
                    // 只有 revoked 保留强释：其写权限已被撤销，旧 worker 不可能再写；
                    // 非 revoked 终态不得强释——终态在 cleanupOrphans 完成前已置位，
                    // worker 可能仍在无栅栏的孤儿清理中，租约留到其 finally 释放。
                    // markLockReleased 只清宽限期时间戳（仅 revoked 路径非空），
                    // 对非 revoked 终态为无操作，不与“租约未释放”冲突。
                    releaseTaskLock(task, task.isRevoked(), task.isRevoked());
                } else if (taskId != null) {
                    registry.releaseRunning(taskId);
                }
                return;
            }
            // 必须在 suspendForRestart 之前捕获（与 forceTimeout 同一纪律）：挂起后 worker
            // 可能很快进入终态并在落盘后由 releaseTerminalMemory 清空引用；之后再读会把
            // “引用已清空”误当成“线程已退出”，在 worker 仍可能于收尾中时提前释放租约
            Thread worker = task.workerThread();
            task.suspendForRestart();
            if (worker != null) {
                // 无 worker 的 interrupted 任务（重启恢复后尚未续接）等待终态必然超时
                try {
                    task.awaitTerminal(SHUTDOWN_WAIT_MS);
                } catch (Exception e) {
                    log.debug("等待重建线程退出失败: taskId={}, 原因={}", task.taskId, e.toString());
                }
            }
            // 等待期间任务可能已转终态：completed 快照优先，不得覆盖为 interrupted（否则重启会错误续接）；
            // 被关停中断导致的 failed/aborted 已按 interrupted 视图落盘，同样保持可续接
            if (task.persistInterruptedIfNotTerminal()) {
                if (properties.getReindex().isResumeOnStartup()) {
                    log.warn("服务关闭：重建任务已保存为 interrupted，重启后自动续接: taskId={}",
                            task.taskId);
                } else {
                    log.warn("服务关闭：重建任务已保存为 interrupted，resume-on-startup=false，"
                            + "重启后需手动 rag_task_resume: taskId={}", task.taskId);
                }
            } else if (task.isSuspendedForRestart() && !ReindexTask.STATUS_COMPLETED.equals(task.snapshot().status())) {
                log.warn("服务关闭：worker 因中断进入 {} 终态，已保留可续接的 interrupted 快照: taskId={}",
                        task.snapshot().status(), task.taskId);
            } else if (!task.isTerminal()) {
                log.warn("服务关闭：保存 interrupted 快照失败，重启后按更旧检查点恢复（续接幂等）: taskId={}",
                        task.taskId);
            } else {
                log.info("服务关闭：重建任务已进入终态，保留终态快照: taskId={}, status={}",
                        task.taskId, task.snapshot().status());
            }
            // 关停后本实例不再代表该任务持有活动锁：清掉运行标记，否则热重启/测试中永远 busy
            boolean releaseNow = worker == null || !worker.isAlive();
            releaseTaskLock(task, false, releaseNow);
            if (!releaseNow) {
                // 与终态分支同一裁决：有界等待后 worker 仍存活且未撤销时不强释租约，
                // 在途收尾须在租约内完成；线程退出后由 worker finally 的 releaseLock 释放
                // （新实例恢复时拿不到锁会按既有路径登记为待续接、由 resume 补取）。
                log.warn("服务关闭：重建线程仍存活，活动租约保留至线程退出后释放: taskId={}",
                        task.taskId);
            }
        }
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
}
