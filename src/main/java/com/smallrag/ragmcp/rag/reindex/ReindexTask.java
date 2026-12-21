package com.smallrag.ragmcp.rag.reindex;

import com.smallrag.ragmcp.rag.Exceptions;
import com.smallrag.ragmcp.rag.IndexActivityGuard;
import com.smallrag.ragmcp.rag.reindex.ReindexTaskService.ReindexTaskView;
import lombok.extern.slf4j.Slf4j;

import java.time.Instant;
import java.util.LinkedHashSet;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;
import java.util.function.LongSupplier;

/**
 * 单个异步重建任务的可变状态与状态机（{@link ReindexListener} 实现）。
 *
 * <p>状态机：{@code queued → clearing? → reindexing → completed|aborted|cancelled|failed}；
 * 进程重启时未完成的任务由 {@link ReindexTaskService} 标为 {@code interrupted} 后续接或放弃。
 *
 * <p>职责拆分：本类保留状态机与业务字段；快照落盘的序号与摘除协调由
 * {@link TaskSnapshotWriter} 承担，worker 线程/取消作用域/租约由 {@link TaskWorkerHandle} 承担。
 * 快照在任务监视器内捕获并分配单调序号，落盘在 {@link TaskSnapshotWriter} 的独立保存锁内
 * 按序号单调执行，慢 IO 不阻塞进度更新与看门狗；终态快照落盘后由
 * {@link #releaseTerminalMemory()} 释放已完成集合与 worker/scope 引用。
 *
 * @author zjk
 */
@Slf4j
final class ReindexTask implements ReindexListener {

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

    /** 终态快照落盘的尝试次数：终态后没有后续事件，失败只能在这里立即重试。 */
    private static final int TERMINAL_SAVE_ATTEMPTS = 3;

    /** 任务状态：唯一字符串来源，服务层与持久化快照共用。 */
    static final String STATUS_QUEUED = "queued";
    static final String STATUS_CLEARING = "clearing";
    static final String STATUS_REINDEXING = "reindexing";
    static final String STATUS_INTERRUPTED = "interrupted";
    static final String STATUS_COMPLETED = "completed";
    static final String STATUS_ABORTED = "aborted";
    static final String STATUS_CANCELLED = "cancelled";
    static final String STATUS_FAILED = "failed";

    /** 任务模式：单篇/全量重建的持久化标识。 */
    static final String MODE_REINDEX = "reindex";
    static final String MODE_REBUILD = "rebuild";

    private static final Set<String> TERMINAL_STATUSES =
            Set.of(STATUS_COMPLETED, STATUS_ABORTED, STATUS_CANCELLED, STATUS_FAILED);

    final String taskId;
    final String mode;
    private final String startedAt;
    private final Set<String> completedDocumentIds = new LinkedHashSet<>();
    private final IndexActivityGuard activity;
    /**
     * 终态回调：在任务监视器内、{@code notifyAll()} 之后执行。
     * 实现必须无锁、无阻塞（只更新 volatile/并发结构），否则会延迟所有
     * {@link #awaitTerminal(long)} 等待者，并可能与服务层锁形成死锁。
     */
    private final Consumer<ReindexTask> onTerminal;
    private final TaskSnapshotWriter writer;
    private final TaskWorkerHandle workers;
    private String status = STATUS_QUEUED;
    private int total;
    private int processed;
    private int succeeded;
    private int failed;
    private String currentDocumentId;
    private long lastProgressAtMillis = System.currentTimeMillis();
    private final LongSupplier nanoClock;
    private long lastProgressAtNanos;
    private int pendingCheckpointDocs;
    private long lastCheckpointAtNanos;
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
    /** 快照序号：只在任务监视器内递增，决定落盘顺序。 */
    private long persistSequence;

    ReindexTask(String taskId, String mode, int total, IndexActivityGuard activity,
            ReindexStateStore stateStore, Consumer<ReindexTask> onTerminal) {
        this(taskId, mode, total, activity, stateStore, onTerminal, System::nanoTime);
    }

    /**
     * @param nanoClock 单调时钟来源（测试注入）；只用于持续时间判定，墙钟仍用于对外时间戳
     */
    ReindexTask(String taskId, String mode, int total, IndexActivityGuard activity,
            ReindexStateStore stateStore, Consumer<ReindexTask> onTerminal,
            LongSupplier nanoClock) {
        this.taskId = taskId;
        this.mode = mode;
        this.total = total;
        this.startedAt = Instant.now().toString();
        this.activity = activity;
        this.writer = new TaskSnapshotWriter(taskId, stateStore);
        this.workers = new TaskWorkerHandle();
        this.onTerminal = onTerminal;
        this.nanoClock = nanoClock;
        this.lastProgressAtNanos = nanoClock.getAsLong();
        this.lastCheckpointAtNanos = nanoClock.getAsLong();
    }

    ReindexTask(ReindexStateStore.PersistedTask persisted, IndexActivityGuard activity,
            ReindexStateStore stateStore, Consumer<ReindexTask> onTerminal) {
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
        this.error = Exceptions.redactSecrets(view.error());
        this.terminal = TERMINAL_STATUSES.contains(view.status());
        this.revoked = view.revoked();
        this.cancelRequested = view.cancelRequested();
        this.cleared = persisted.cleared();
        this.activity = activity;
        this.writer = new TaskSnapshotWriter(taskId, stateStore);
        this.workers = new TaskWorkerHandle();
        this.onTerminal = onTerminal;
        this.nanoClock = System::nanoTime;
        this.lastProgressAtNanos = nanoClock.getAsLong();
        this.lastCheckpointAtNanos = lastProgressAtNanos;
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
            touchProgressLocked();
            stalled = false;
            if (progress.total() > 0) {
                total = progress.total();
            }
            processed = progress.processed();
            succeeded = progress.succeeded();
            failed = progress.failed();
            currentDocumentId = progress.currentDocumentId();
            switch (progress.stage()) {
                case CLEARING -> {
                    // 关停挂起后状态保持 interrupted：worker 的进度不得把它改回运行态
                    if (!suspendedForRestart) {
                        status = STATUS_CLEARING;
                    }
                }
                case REINDEXING -> {
                    if (!suspendedForRestart) {
                        status = STATUS_REINDEXING;
                    }
                }
                case COMPLETED -> snapshot = markTerminal(
                        hardTimeoutTriggered ? STATUS_FAILED : STATUS_COMPLETED);
                case ABORTED -> {
                    if (!progress.aborted()) {
                        // aborted 字段与 Stage.ABORTED 语义重复：以 stage 为准，只做一致性告警
                        log.warn("ABORTED 阶段的 aborted 标志为 false，按阶段处理: taskId={}", taskId);
                    }
                    // 与 COMPLETED/CANCELLED 一致：看门狗硬超时导致的中止是 failed 而不是 aborted
                    snapshot = markTerminal(hardTimeoutTriggered ? STATUS_FAILED : STATUS_ABORTED);
                }
                case CANCELLED -> snapshot = markTerminal(
                        hardTimeoutTriggered ? STATUS_FAILED : STATUS_CANCELLED);
            }
        }
        savePersisted(snapshot);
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
        savePersisted(snapshot);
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
            long now = nanoClock.getAsLong();
            // 间隔随已完成数量放大（约 10%）：崩溃最多重做约 10% 或 5 秒进度，
            // 重做幂等（point id 确定性生成）。
            // 时间节流用单调时钟：墙钟回拨会长期不落盘，向前跳变会虚假触发。
            if (pendingCheckpointDocs >= checkpointInterval()
                    || now - lastCheckpointAtNanos >= TimeUnit.MILLISECONDS.toNanos(CHECKPOINT_EVERY_MILLIS)) {
                snapshot = captureLocked();
                pendingCheckpointDocs = 0;
                lastCheckpointAtNanos = now;
            }
        }
        savePersisted(snapshot);
    }

    @Override
    public synchronized boolean isCancelled() {
        return cancelRequested;
    }

    @Override
    public synchronized boolean isWritable() {
        return !revoked && !suspendedForRestart
                && activity.isHeldBy(IndexActivityGuard.reindex(taskId));
    }

    synchronized void bindWorker(Thread thread) {
        workers.bindWorker(thread);
    }

    synchronized void bindLease(IndexActivityGuard.Lease acquired) {
        workers.bindLease(acquired);
    }

    synchronized IndexActivityGuard.Lease takeLease() {
        return workers.takeLease();
    }

    synchronized boolean hasLease() {
        return workers.hasLease();
    }

    /**
     * 把任务租约转交给当前（worker）线程；无租约时为空操作。
     */
    synchronized void transferLeaseToCurrentThread() {
        workers.transferLeaseToCurrentThread();
    }

    synchronized Thread workerThread() {
        return workers.workerThread();
    }

    synchronized boolean retainsWorkerReferences() {
        return workers.retainsReferences();
    }

    synchronized void bindScope(CancellationScope cancellationScope) {
        workers.bindScope(cancellationScope);
    }

    synchronized long idleSeconds() {
        // 持续时间只看单调时钟：NTP 跳变不能造成假硬超时或长期不标记停滞
        return Math.max(0, TimeUnit.NANOSECONDS.toSeconds(nanoClock.getAsLong() - lastProgressAtNanos));
    }

    /** 刷新进度时间（监视器内调用）：墙钟供展示，单调时钟供持续时间判定。 */
    private void touchProgressLocked() {
        lastProgressAtMillis = System.currentTimeMillis();
        lastProgressAtNanos = nanoClock.getAsLong();
    }

    synchronized boolean markStalled() {
        if (stalled) {
            return false;
        }
        stalled = true;
        return true;
    }

    synchronized void clearStalled() {
        stalled = false;
    }

    /**
     * 请求协作式取消；终态任务不再改写快照（避免 completed 上出现 cancelRequested=true）。
     */
    void requestCancel() {
        SequencedSnapshot snapshot;
        synchronized (this) {
            if (terminal) {
                return;
            }
            cancelRequested = true;
            snapshot = captureLocked();
        }
        savePersisted(snapshot);
    }

    synchronized boolean isCancelRequested() {
        return cancelRequested;
    }

    synchronized boolean isInterrupted() {
        return STATUS_INTERRUPTED.equals(status);
    }

    /**
     * 把任务归入可续接的 {@code interrupted} 状态（重启恢复流程）。
     *
     * <p>会重置 {@code cancelRequested} 与 {@code hardTimeoutTriggered}：调用方必须
     * <b>先</b>处理取消 / 撤销意图（{@link #isCancelRequested()}、{@link #isRevoked()}），
     * 否则已请求取消的任务会被暴露成可续接。
     */
    void markInterrupted() {
        SequencedSnapshot snapshot;
        synchronized (this) {
            if (terminal) {
                return;
            }
            status = STATUS_INTERRUPTED;
            stalled = false;
            cancelRequested = false;
            hardTimeoutTriggered = false;
            touchProgressLocked();
            workers.releaseReferences();
            snapshot = captureLocked();
        }
        savePersisted(snapshot);
    }

    /**
     * 服务关闭时挂起任务：停止写入并中断线程，但把状态落盘为 {@code interrupted}，
     * 同时保留任务锁，重启后自动/手动续接。
     *
     * <p>与 {@link #revoke(String)} 的区别：撤销是单向失败，不期望续接。
     */
    void suspendForRestart() {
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
            touchProgressLocked();
            workers.cancelAndInterrupt();
            snapshot = captureLocked();
        }
        savePersisted(snapshot);
    }

    synchronized boolean isSuspendedForRestart() {
        return suspendedForRestart;
    }

    /**
     * 供 {@link #persist()} 使用：关停挂起期间，除真正的 {@code completed} 终态外，
     * 落盘的都是可续接的 {@code interrupted} 快照（failed/aborted/cancelled 不覆盖）。
     */
    private synchronized ReindexTaskView interruptedSnapshot() {
        return new ReindexTaskView(taskId, mode, STATUS_INTERRUPTED, total, processed,
                succeeded, failed, percent(processed, total), currentDocumentId,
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
            // 终态覆盖优先级：关停挂起后只有真正的 completed 可以覆盖 interrupted；
            // worker 因关停中断而 failed/aborted（或 cancelled）时，落盘仍是可续接的
            // interrupted 快照（含检查点里的已完成集合），重启后不会丢失续接能力。
            boolean completedTerminal = terminal && STATUS_COMPLETED.equals(status);
            ReindexTaskView view = suspendedForRestart && !completedTerminal
                    ? interruptedSnapshot()
                    : snapshot();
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
    SequencedSnapshot beginResume() {
        synchronized (this) {
            if (terminal || !STATUS_INTERRUPTED.equals(status)) {
                return null;
            }
            // 关停挂起时 worker 可能仍存活：不得为同一任务再启动第二个 worker
            if (workers.hasLiveWorker()) {
                return null;
            }
            // 撤销/取消是单向意图：不得借续接悄悄清除
            if (revoked || cancelRequested) {
                return null;
            }
            status = STATUS_QUEUED;
            finishedAt = null;
            error = null;
            stalled = false;
            suspendedForRestart = false;
            hardTimeoutTriggered = false;
            touchProgressLocked();
            return captureLocked();
        }
    }

    /**
     * 撤销写权限：单向操作，成功后旧任务不可能恢复写入。
     *
     * <p>快照落盘在调用线程（看门狗）上同步执行：状态后端慢或不可用时，本调用与后续的
     * {@link #abortRevoked()} 最多阻塞一个后端请求超时（Qdrant {@code request-timeout-ms} /
     * SQLite {@code busy_timeout}），锁释放与状态重载只会被推迟、不会丢失。审计 F-9-2
     * 已接受该取舍：worker 已被撤销写权限，是时延问题而不是数据问题。
     *
     * @param reason 失败原因
     * @return true 表示本次调用完成了撤销
     */
    boolean revoke(String reason) {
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
            workers.cancelAndInterrupt();
            snapshot = captureLocked();
        }
        savePersisted(snapshot);
        return true;
    }

    synchronized boolean isRevoked() {
        return revoked;
    }

    synchronized boolean isCleared() {
        return cleared;
    }

    synchronized int completedCount() {
        return completedDocumentIds.size();
    }

    /**
     * 检查点间隔：至少 {@value #CHECKPOINT_EVERY_DOCS} 篇，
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

    synchronized Set<String> completedDocumentIds() {
        return Set.copyOf(completedDocumentIds);
    }

    synchronized void markLockReleaseAt(long millis) {
        lockReleaseAtMillis = millis;
    }

    synchronized void markLockReleased() {
        lockReleaseAtMillis = 0L;
    }

    void finish() {
        SequencedSnapshot snapshot;
        synchronized (this) {
            if (terminal) {
                return;
            }
            snapshot = markTerminal(hardTimeoutTriggered ? STATUS_FAILED : STATUS_COMPLETED);
        }
        savePersisted(snapshot);
    }

    void fail(Throwable throwable) {
        SequencedSnapshot snapshot;
        synchronized (this) {
            if (terminal) {
                return;
            }
            if (error == null) {
                // error 经任务快照进入成功回执（rag_task_status 等），写入点即脱敏（I-1）
                error = Exceptions.redactSecrets(Exceptions.rootMessage(throwable));
            }
            snapshot = markTerminal(STATUS_FAILED);
        }
        savePersisted(snapshot);
    }

    /**
     * 宽限期结束：无论线程是否退出，任务都必须进入 failed 终态。
     */
    void abortRevoked() {
        SequencedSnapshot snapshot;
        synchronized (this) {
            if (terminal) {
                return;
            }
            if (error == null) {
                error = "重建任务已撤销写权限";
            }
            snapshot = markTerminal(STATUS_FAILED);
        }
        savePersisted(snapshot);
    }

    /**
     * 放弃（重启时中断的任务）：无工作线程且仍处于 interrupted 时进入 cancelled 终态。
     *
     * <p>状态检查与终态转换在同一任务监视器内完成，与 {@link #beginResume()} 互斥：
     * 已被续接认领为 {@code queued} 的任务不会被放弃，也不会为已取消任务再启动 worker。
     *
     * @return true 表示本次调用真正转入了终态
     */
    boolean abandon() {
        SequencedSnapshot snapshot;
        synchronized (this) {
            if (terminal || workers.hasWorker() || !STATUS_INTERRUPTED.equals(status)) {
                // 仅无工作线程挂起/待续接的任务可被放弃；运行中任务走协作取消路径
                return false;
            }
            cancelRequested = true;
            snapshot = markTerminal(STATUS_CANCELLED);
        }
        savePersisted(snapshot);
        return true;
    }

    /**
     * 置终态并捕获待落盘快照（调用方必须持有监视器）：先唤醒等待者，再执行终态回调，
     * 最后返回快照由调用方锁外落盘。
     *
     * @param finalStatus 终态
     * @return 带序号的快照
     */
    private SequencedSnapshot markTerminal(String finalStatus) {
        status = finalStatus;
        finishedAt = Instant.now().toString();
        terminal = true;
        SequencedSnapshot snapshot = captureLocked();
        notifyAll();
        onTerminal.accept(this);
        return snapshot;
    }

    /**
     * 终态快照落盘后释放常驻内存：终态任务不可续接，已完成集合与 worker/scope 引用
     * 不再需要；对外状态视图（processed/succeeded 等）不受影响。
     *
     * <p>由 {@link #savePersisted(SequencedSnapshot)} 在落盘之后调用，非终态为空操作。
     */
    private synchronized void releaseTerminalMemory() {
        if (!terminal) {
            return;
        }
        if (!suspendedForRestart || STATUS_COMPLETED.equals(status)) {
            // 关停续接仍需要检查点：挂起期间不得清空已完成集合；
            // completed 终态不可续接（beginResume 只接受 interrupted），检查点不再需要
            completedDocumentIds.clear();
        }
        workers.releaseReferences();
    }

    synchronized boolean isTerminal() {
        return terminal;
    }

    synchronized boolean awaitTerminal(long millis) {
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

    synchronized ReindexTaskView snapshot() {
        String releaseAt = lockReleaseAtMillis <= 0
                ? null
                : Instant.ofEpochMilli(lockReleaseAtMillis).toString();
        return new ReindexTaskView(taskId, mode, status, total, processed, succeeded, failed,
                percent(processed, total), currentDocumentId,
                Instant.ofEpochMilli(lastProgressAtMillis).toString(),
                stalled, cancelRequested, startedAt, finishedAt, STATUS_ABORTED.equals(status), error,
                revoked, releaseAt);
    }

    /**
     * 进度百分比（F-9-6）：契约见 {@link ReindexTaskView#percent()}，夹取到 0-100。
     * 用 long 运算避免大计数溢出；total 非正时为 0。
     */
    private static int percent(int processed, int total) {
        if (total <= 0) {
            return 0;
        }
        long value = Math.round(processed * 100.0 / total);
        return (int) Math.max(0L, Math.min(100L, value));
    }

    /**
     * 带单调序号的任务快照：序号在任务监视器内分配，落盘时据此拒绝旧快照覆盖新快照。
     *
     * @param sequence  快照序号
     * @param persisted 待落盘内容
     */
    record SequencedSnapshot(long sequence, ReindexStateStore.PersistedTask persisted) {
    }

    /**
     * 持久化任务状态（submit / shutdown 等未持有任务监视器的路径）：
     * 在任务监视器内取快照，写盘在监视器外执行。
     */
    void persist() {
        SequencedSnapshot snapshot;
        synchronized (this) {
            snapshot = captureLocked();
        }
        savePersisted(snapshot);
    }

    /**
     * 关停专用：仅在任务仍未进入终态时落盘可续接快照（interrupted，保留已完成集合）。
     *
     * <p>等待 worker 退出的窗口内任务可能已经完成：{@code completed} 终态快照必须保留，
     * 否则重启后会把已结束的任务误判为可续接并重复重建。被关停中断导致的
     * failed/aborted 终态不在此列：它们的落盘视图已按 interrupted 写入。
     *
     * @return true 表示写入了 interrupted 快照；false 表示任务已终态，或落盘失败
     */
    boolean persistInterruptedIfNotTerminal() {
        SequencedSnapshot snapshot;
        synchronized (this) {
            if (terminal) {
                return false;
            }
            snapshot = captureLocked();
        }
        return savePersisted(snapshot);
    }

    /**
     * 落盘快照并在落盘成功后释放终态内存（非终态为空操作）。
     *
     * <p>序号保护、摘除协调与失败告警由 {@link TaskSnapshotWriter} 负责；
     * 只有真正落盘成功才释放：失败时保留已完成集合与 worker/scope 引用，
     * 避免后续快照写成缺少检查点的空集合。
     *
     * <p>终态快照额外做有限次立即重试：进入终态后不再有进度事件，错过这次落盘
     * 就只能等重启时按旧检查点恢复为 interrupted（续接幂等，最多重做一段）。
     *
     * @param snapshot 监视器外取得的快照，可为 null（快照构建失败）
     * @return true 表示快照已落盘
     */
    boolean savePersisted(SequencedSnapshot snapshot) {
        if (snapshot == null) {
            return false;
        }
        boolean terminalView = TERMINAL_STATUSES.contains(snapshot.persisted().view().status());
        boolean saved = writer.save(snapshot);
        for (int attempt = 1; !saved && terminalView && attempt < TERMINAL_SAVE_ATTEMPTS; attempt++) {
            saved = writer.save(snapshot);
        }
        if (saved) {
            releaseTerminalMemory();
        }
        return saved;
    }

    /**
     * 标记任务已被保留窗口摘除：之后的快照一律不再落盘。
     */
    void markTrimmed() {
        writer.markTrimmed();
    }

    /**
     * 撤销摘除标记（后端删除失败、任务保留到下轮重试时）。
     */
    void unmarkTrimmed() {
        writer.unmarkTrimmed();
    }

    /**
     * 删除持久化记录：与在途快照落盘在同一保存锁内原子化，不会出现“删除后又写回”。
     *
     * @return true 表示删除成功
     */
    boolean deletePersisted() {
        return writer.deletePersisted();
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

}
