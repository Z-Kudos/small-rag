package com.smallrag.ragmcp.rag.reindex;

import lombok.extern.slf4j.Slf4j;

/**
 * 单个重建任务的快照落盘器：序号保护保存、保留窗口摘除协调与持久化删除。
 *
 * <p>锁纪律：{@link #saveMonitor} 只保护序号与后端写入，绝不获取任务监视器；
 * 调用方 {@link ReindexTask} 在落盘返回后才释放终态内存，因此不存在
 * {@code saveMonitor → task} 的嵌套，更不会出现反向的 {@code task → saveMonitor}
 * （任务监视器内的快照捕获只分配序号，不落盘）。
 *
 * @author zjk
 */
@Slf4j
final class TaskSnapshotWriter {

    private final String taskId;
    private final ReindexStateStore stateStore;

    /** 落盘串行化锁：与任务监视器分离，慢 IO 不阻塞进度更新与看门狗。 */
    private final Object saveMonitor = new Object();
    /** 已成功落盘的最大序号：由 {@link #saveMonitor} 保护。 */
    private long lastSavedSequence;
    /**
     * 已被保留窗口摘除：置位后不再落盘，且删除持久化记录与置位在同一
     * {@link #saveMonitor} 内协调，避免在途快照把已删除任务写回。
     */
    private boolean trimmed;

    TaskSnapshotWriter(String taskId, ReindexStateStore stateStore) {
        this.taskId = taskId;
        this.stateStore = stateStore;
    }

    /**
     * 落盘快照：同一任务内按序号单调保存，旧快照不会覆盖新快照；失败只告警，不打断重建。
     *
     * <p>序号比较在 {@link #saveMonitor} 内完成并与保存原子化：两个线程分别持有新/旧快照时，
     * 无论谁先拿到锁，后到的旧快照都会因序号更小被丢弃。只有保存成功才推进
     * {@code lastSavedSequence}：保存失败时磁盘仍是更早的状态，后续旧快照不会被误判为“已更新”。
     *
     * <p><b>该假设的边界</b>：它只在“保存确实未生效”时成立。Qdrant 后端在超时/中断后
     * 可能仍有迟到的 upsert 在服务端完成（见 {@code QdrantReindexStateBackend} 的已接受限制），
     * 此时失败的那次保存可能已覆盖磁盘，而序号未推进。后果是最终状态可能回退到较旧检查点，
     * 重启后重做（幂等），不丢数据。
     *
     * @param snapshot 监视器外取得的快照，可为 null（快照构建失败）
     * @return true 表示落盘成功；false 表示快照为空、已被摘除、序号过期或落盘失败。
     *         失败时调用方保留终态内存；终态快照由 {@link ReindexTask#savePersisted}
     *         立即重试，非终态快照靠后续进度事件重写
     */
    boolean save(ReindexTask.SequencedSnapshot snapshot) {
        if (snapshot == null) {
            return false;
        }
        synchronized (saveMonitor) {
            if (trimmed) {
                // 已被保留窗口摘除：不能再把任务写回状态后端
                return false;
            }
            if (snapshot.sequence() < lastSavedSequence) {
                log.debug("丢弃过期重建任务快照: taskId={}, sequence={}, saved={}",
                        taskId, snapshot.sequence(), lastSavedSequence);
                return false;
            }
            try {
                stateStore.save(snapshot.persisted());
                lastSavedSequence = snapshot.sequence();
                return true;
            } catch (Exception e) {
                log.warn("重建任务状态持久化失败: taskId={}, 原因={}", taskId, e.toString());
                return false;
            }
        }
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
}
