package com.smallrag.ragmcp.rag.reindex;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Deque;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedDeque;
import java.util.concurrent.atomic.AtomicReference;

/**
 * 重建任务的内存注册表：任务表、保留顺序、当前运行任务与 LRU 清理。
 *
 * <p>除 {@link #trim()} 的收集/摘除块外，所有访问都基于并发容器与原子引用，
 * 因此持任务监视器的调用方（如续接）不会与注册表锁形成环。
 *
 * @author zjk
 */
final class ReindexTaskRegistry {

    static final int MAX_RETAINED_TASKS = 20;

    private final ReindexStateStore stateStore;
    private final Map<String, ReindexTask> tasks = new ConcurrentHashMap<>();
    private final Deque<String> taskOrder = new ConcurrentLinkedDeque<>();
    private final AtomicReference<String> runningTaskId = new AtomicReference<>();

    ReindexTaskRegistry(ReindexStateStore stateStore) {
        this.stateStore = stateStore;
    }

    /**
     * 登记任务到任务表与保留顺序尾部。
     */
    void add(ReindexTask task) {
        tasks.put(task.taskId, task);
        taskOrder.addLast(task.taskId);
    }

    ReindexTask get(String taskId) {
        return tasks.get(taskId);
    }

    /**
     * @return 任务表的值视图（弱一致迭代，与并发表语义一致）
     */
    Collection<ReindexTask> all() {
        return tasks.values();
    }

    /**
     * 解析任务：taskId 为空时返回最近一次任务（含已结束的）。
     */
    Optional<ReindexTask> resolve(String taskId) {
        if (taskId == null || taskId.isBlank()) {
            String latest = taskOrder.peekLast();
            return latest == null ? Optional.empty() : Optional.ofNullable(tasks.get(latest));
        }
        return Optional.ofNullable(tasks.get(taskId));
    }

    /**
     * @return 最近一个未进入终态的任务；没有时为空
     */
    ReindexTask latestUnfinished() {
        Iterator<String> iterator = taskOrder.descendingIterator();
        while (iterator.hasNext()) {
            ReindexTask candidate = tasks.get(iterator.next());
            if (candidate != null && !candidate.isTerminal()) {
                return candidate;
            }
        }
        return null;
    }

    String runningTaskId() {
        return runningTaskId.get();
    }

    boolean isRunning(String taskId) {
        return Objects.equals(runningTaskId.get(), taskId);
    }

    /**
     * 认领当前运行任务：只有空闲时成功。
     */
    boolean claimRunning(String taskId) {
        return runningTaskId.compareAndSet(null, taskId);
    }

    /**
     * 恢复流程直接登记运行任务（无竞争的单线程启动路径）。
     */
    void restoreRunning(String taskId) {
        runningTaskId.set(taskId);
    }

    /**
     * 回滚一次认领（续接失败路径）。
     */
    boolean clearClaimedRunning(String taskId) {
        return runningTaskId.compareAndSet(taskId, null);
    }

    /**
     * 释放当前运行任务标记：仅当仍指向该任务时清空（原子 CAS）。
     *
     * <p>不能先读后写：宽限期释放与 worker 的 finally 可能并发释放同一旧任务，
     * 中间若已有新任务认领标记，后到的旧释放不得清掉新任务的标记。
     *
     * @return true 表示本次调用清空了标记
     */
    boolean releaseRunning(String taskId) {
        return runningTaskId.compareAndSet(taskId, null);
    }

    /**
     * 只清理已结束的任务（内存 + 磁盘），把保留窗口收敛到 {@value #MAX_RETAINED_TASKS}。
     *
     * <p>未终态条目跳过但<b>不中断整轮收集</b>：长期不结束的任务（如重启后未续接的
     * interrupted）不得让其后的终态任务永远无法清理。始终保护当前运行任务与最近一个
     * 未完成任务（即使它们在收集期间刚转终态）。
     *
     * <p>待删 id 在注册表监视器内收集，后端删除在监视器外逐个执行：只有删除成功才摘除内存条目；
     * 删除失败立即停止本轮，保留条目到下轮重试，避免重启后残留行复活。
     */
    void trim() {
        List<String> stale = new ArrayList<>();
        synchronized (this) {
            int excess = taskOrder.size() - MAX_RETAINED_TASKS;
            if (excess <= 0) {
                return;
            }
            String running = runningTaskId.get();
            ReindexTask latestUnfinished = latestUnfinished();
            for (String oldest : taskOrder) {
                if (excess <= 0) {
                    break;
                }
                if (oldest.equals(running)) {
                    continue;
                }
                ReindexTask task = tasks.get(oldest);
                if (task != null && !task.isTerminal()) {
                    continue;
                }
                if (task != null && task == latestUnfinished) {
                    // 最近一个未完成任务可能刚转终态但 worker 尚未收尾：保留到下一轮
                    continue;
                }
                stale.add(oldest);
                excess--;
            }
        }
        for (String taskId : stale) {
            ReindexTask task = tasks.get(taskId);
            if (task != null) {
                // 摘除标记与持久化删除在同一保存锁内协调：在途终态快照不会把任务写回复活
                task.markTrimmed();
                if (!task.deletePersisted()) {
                    // 并发 trim 可能已把该任务摘除：只在仍是同一登记实例时撤销标记，
                    // 否则会把已不在注册表中的任务重新标记为可写，让迟到快照把它写回后端
                    synchronized (this) {
                        if (tasks.get(taskId) == task) {
                            task.unmarkTrimmed();
                        }
                    }
                    return;
                }
            } else if (!stateStore.delete(taskId)) {
                return;
            }
            synchronized (this) {
                taskOrder.remove(taskId);
                if (task != null) {
                    tasks.remove(taskId, task);
                }
            }
        }
    }
}
