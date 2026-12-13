package com.smallrag.ragmcp.rag.reindex;

import com.smallrag.ragmcp.rag.IndexActivityGuard;
import com.smallrag.ragmcp.rag.reindex.ReindexTaskService.ReindexTaskView;
import lombok.extern.slf4j.Slf4j;

import java.time.Instant;
import java.util.LinkedHashSet;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;

/**
 * 单个异步重建任务的可变状态与状态机（{@link ReindexListener} 实现）。
 *
 * <p>状态机：{@code queued → clearing? → reindexing → completed|aborted|cancelled|failed}；
 * 进程重启时未完成的任务由 {@link ReindexTaskService} 标为 {@code interrupted} 后续接或放弃。
 *
 * <p>快照与落盘：{@link #captureLocked()} 在任务监视器内分配单调序号，
 * {@link #savePersisted(SequencedSnapshot)} 在独立的 {@link #saveMonitor} 内按序号单调落盘，
 * 慢 IO 不阻塞进度更新与看门狗；终态快照落盘后由 {@link #releaseTerminalMemory()}
 * 释放已完成集合与 worker/scope 引用。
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

    private static final Set<String> TERMINAL_STATUSES =
            Set.of("completed", "aborted", "cancelled", "failed");

    static final String STATUS_INTERRUPTED = "interrupted";

    final String taskId;
    final String mode;
    private final String startedAt;
    private final Set<String> completedDocumentIds = new LinkedHashSet<>();
    private final IndexActivityGuard activity;
    private final ReindexStateStore stateStore;
    private final Consumer<ReindexTask> onTerminal;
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
    /**
     * 已被保留窗口摘除：置位后不再落盘，且删除持久化记录与置位在同一
     * {@link #saveMonitor} 内协调，避免在途快照把已删除任务写回。
     */
    private boolean trimmed;

    ReindexTask(String taskId, String mode, int total, IndexActivityGuard activity,
            ReindexStateStore stateStore, Consumer<ReindexTask> onTerminal) {
        this.taskId = taskId;
        this.mode = mode;
        this.total = total;
        this.startedAt = Instant.now().toString();
        this.activity = activity;
        this.stateStore = stateStore;
        this.onTerminal = onTerminal;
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
        this.error = view.error();
        this.terminal = TERMINAL_STATUSES.contains(view.status());
        this.revoked = view.revoked();
        this.cancelRequested = view.cancelRequested();
        this.cleared = persisted.cleared();
        this.activity = activity;
        this.stateStore = stateStore;
        this.onTerminal = onTerminal;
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
                case ABORTED -> {
                    if (!progress.aborted()) {
                        // aborted 字段与 Stage.ABORTED 语义重复：以 stage 为准，只做一致性告警
                        log.warn("ABORTED 阶段的 aborted 标志为 false，按阶段处理: taskId={}", taskId);
                    }
                    snapshot = markTerminal("aborted");
                }
                case CANCELLED -> snapshot = markTerminal(
                        hardTimeoutTriggered ? "failed" : "cancelled");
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
        workerThread = thread;
    }

    synchronized void bindLease(IndexActivityGuard.Lease acquired) {
        lease = acquired;
    }

    synchronized IndexActivityGuard.Lease takeLease() {
        IndexActivityGuard.Lease current = lease;
        lease = null;
        return current;
    }

    synchronized boolean hasLease() {
        return lease != null;
    }

    /**
     * 把任务租约转交给当前（worker）线程；无租约时为空操作。
     */
    synchronized void transferLeaseToCurrentThread() {
        if (lease != null) {
            lease.transferToCurrentThread();
        }
    }

    synchronized Thread workerThread() {
        return workerThread;
    }

    synchronized boolean retainsWorkerReferences() {
        return workerThread != null || scope != null;
    }

    synchronized void bindScope(CancellationScope cancellationScope) {
        scope = cancellationScope;
    }

    synchronized long idleSeconds() {
        return Math.max(0, (System.currentTimeMillis() - lastProgressAtMillis) / 1000);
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

    void requestCancel() {
        SequencedSnapshot snapshot;
        synchronized (this) {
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
            lastProgressAtMillis = System.currentTimeMillis();
            workerThread = null;
            scope = null;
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
            lastProgressAtMillis = System.currentTimeMillis();
            if (scope != null) {
                scope.cancel();
            }
            if (workerThread != null) {
                workerThread.interrupt();
            }
            snapshot = captureLocked();
        }
        savePersisted(snapshot);
    }

    synchronized boolean isSuspendedForRestart() {
        return suspendedForRestart;
    }

    /**
     * 供 {@link #persist()} 使用：无论工作线程随后写入什么终态，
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
            // 已终态的任务必须落盘真实终态：关停挂起后 worker 仍可能完成，
            // 若继续伪装成 interrupted，重启后会错误地把它当作可续接任务
            ReindexTaskView view = suspendedForRestart && !terminal ? interruptedSnapshot() : snapshot();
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
            if (workerThread != null && workerThread.isAlive()) {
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
            if (scope != null) {
                scope.cancel();
            }
            if (workerThread != null) {
                workerThread.interrupt();
            }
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
            snapshot = markTerminal(hardTimeoutTriggered ? "failed" : "completed");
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
                error = rootMessage(throwable);
            }
            snapshot = markTerminal("failed");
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
            snapshot = markTerminal("failed");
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
            if (terminal || workerThread != null || !STATUS_INTERRUPTED.equals(status)) {
                // 仅无工作线程挂起/待续接的任务可被放弃；运行中任务走协作取消路径
                return false;
            }
            cancelRequested = true;
            snapshot = markTerminal("cancelled");
        }
        savePersisted(snapshot);
        return true;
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
        onTerminal.accept(this);
        notifyAll();
        return captureLocked();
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
        if (!suspendedForRestart) {
            // 关停续接仍需要检查点：挂起期间不得清空已完成集合
            completedDocumentIds.clear();
        }
        workerThread = null;
        scope = null;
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
        int percent = total <= 0 ? 0 : (int) Math.round(processed * 100.0 / total);
        String releaseAt = lockReleaseAtMillis <= 0
                ? null
                : Instant.ofEpochMilli(lockReleaseAtMillis).toString();
        return new ReindexTaskView(taskId, mode, status, total, processed, succeeded, failed,
                percent, currentDocumentId, Instant.ofEpochMilli(lastProgressAtMillis).toString(),
                stalled, cancelRequested, startedAt, finishedAt, "aborted".equals(status), error,
                revoked, releaseAt);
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
     * <p>等待 worker 退出的窗口内任务可能已经完成：终态快照必须保留，
     * 否则重启后会把已结束的任务误判为可续接并重复重建。
     *
     * @return true 表示写入了 interrupted 快照；false 表示任务已终态、未覆盖
     */
    boolean persistInterruptedIfNotTerminal() {
        SequencedSnapshot snapshot;
        synchronized (this) {
            if (terminal) {
                return false;
            }
            snapshot = captureLocked();
        }
        savePersisted(snapshot);
        return true;
    }

    /**
     * 落盘快照：同一任务内按序号单调保存，旧快照不会覆盖新快照；失败只告警，不打断重建。
     *
     * <p>序号比较在 {@link #saveMonitor} 内完成并与保存原子化：两个线程分别持有新/旧快照时，
     * 无论谁先拿到锁，后到的旧快照都会因序号更小被丢弃。只有保存成功才推进
     * {@code lastSavedSequence}：保存失败时磁盘仍是更早的状态，后续旧快照不会被误判为“已更新”。
     *
     * <p>落盘之后释放终态任务的常驻内存（{@link #releaseTerminalMemory()}，非终态为空操作）：
     * 终态快照已持久化，内存中的已完成集合与 worker/scope 引用不再需要。
     *
     * @param snapshot 监视器外取得的快照，可为 null（快照构建失败）
     */
    void savePersisted(SequencedSnapshot snapshot) {
        if (snapshot == null) {
            return;
        }
        synchronized (saveMonitor) {
            if (trimmed) {
                // 已被保留窗口摘除：不能再把任务写回状态后端
                return;
            }
            if (snapshot.sequence() < lastSavedSequence) {
                log.debug("丢弃过期重建任务快照: taskId={}, sequence={}, saved={}",
                        taskId, snapshot.sequence(), lastSavedSequence);
                return;
            }
            try {
                stateStore.save(snapshot.persisted());
                lastSavedSequence = snapshot.sequence();
            } catch (Exception e) {
                log.warn("重建任务状态持久化失败: taskId={}, 原因={}", taskId, e.toString());
            }
        }
        releaseTerminalMemory();
    }

    /**
     * 标记任务已被保留窗口摘除：之后的快照一律不再落盘。
     */
    void markTrimmed() {
        synchronized (saveMonitor) {
            trimmed = true;
        }
    }

    /**
     * 撤销摘除标记（后端删除失败、任务保留到下轮重试时）。
     */
    void unmarkTrimmed() {
        synchronized (saveMonitor) {
            trimmed = false;
        }
    }

    /**
     * 在 {@link #saveMonitor} 内删除持久化记录：与在途快照落盘原子化，
     * 不会出现“删除后又写回”的复活窗口。
     *
     * @return true 表示删除成功
     */
    boolean deletePersisted() {
        synchronized (saveMonitor) {
            return stateStore.delete(taskId);
        }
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
