package com.smallrag.ragmcp.rag.reindex;

import com.smallrag.ragmcp.rag.IndexActivityGuard;

/**
 * 单个重建任务的工作线程句柄：worker 线程、取消作用域与活动锁租约。
 *
 * <p>本类不持有自己的锁：所有字段都由所属 {@link ReindexTask} 的监视器保护，
 * 因此方法必须在持有该监视器时调用（{@link ReindexTask} 的同步方法内）。这样状态机判断
 * （如 {@code abandon} 的 worker 检查、{@code beginResume} 的存活检查）与句柄变更保持原子，
 * 也不会引入任务监视器之外的第二把锁。
 *
 * @author zjk
 */
final class TaskWorkerHandle {

    private Thread workerThread;
    private CancellationScope scope;
    private IndexActivityGuard.Lease lease;

    void bindWorker(Thread thread) {
        workerThread = thread;
    }

    void bindScope(CancellationScope cancellationScope) {
        scope = cancellationScope;
    }

    void bindLease(IndexActivityGuard.Lease acquired) {
        lease = acquired;
    }

    IndexActivityGuard.Lease takeLease() {
        IndexActivityGuard.Lease current = lease;
        lease = null;
        return current;
    }

    boolean hasLease() {
        return lease != null;
    }

    /**
     * 把任务租约转交给当前（worker）线程；无租约时为空操作。
     */
    void transferLeaseToCurrentThread() {
        if (lease != null) {
            lease.transferToCurrentThread();
        }
    }

    Thread workerThread() {
        return workerThread;
    }

    boolean retainsReferences() {
        return workerThread != null || scope != null;
    }

    boolean hasWorker() {
        return workerThread != null;
    }

    /**
     * @return worker 是否仍存活（关停挂起后可能残留未退出的线程）
     */
    boolean hasLiveWorker() {
        return workerThread != null && workerThread.isAlive();
    }

    /**
     * 取消作用域内在途调用并中断 worker；任一引用为空时跳过。
     */
    void cancelAndInterrupt() {
        if (scope != null) {
            scope.cancel();
        }
        if (workerThread != null) {
            workerThread.interrupt();
        }
    }

    /**
     * 释放 worker/scope 引用（任务重新中断或进入终态后不再需要）。
     */
    void releaseReferences() {
        workerThread = null;
        scope = null;
    }
}
