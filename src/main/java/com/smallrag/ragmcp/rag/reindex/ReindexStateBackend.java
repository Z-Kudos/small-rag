package com.smallrag.ragmcp.rag.reindex;

import java.util.List;

/**
 * 重建任务状态（快照 + 检查点）的底层存储。
 *
 * <p>单机实现不保存任何锁状态，互斥由进程内活动锁完成。
 * 生产实现：{@link QdrantReindexStateBackend}（独立状态集合）、
 * {@link SqliteReindexStateBackend}（同文件独立表）。测试可注入内存实现。
 *
 * @author zjk
 */
public interface ReindexStateBackend {

    /**
     * 读取全部任务状态。
     *
     * <p>顺序不限：按 {@code startedAt} 排序的契约由 {@link ReindexStateStore#loadAllOrThrow()} 统一兑现。
     *
     * @return 任务状态列表；读取失败应抛出运行时异常
     */
    List<ReindexStateStore.PersistedTask> loadAll();

    /**
     * 保存或覆盖任务状态。
     *
     * @param task 任务状态
     */
    void save(ReindexStateStore.PersistedTask task);

    /**
     * 删除任务状态。
     *
     * @param taskId 任务 id
     */
    void delete(String taskId);

    /**
     * 存储位置的诊断描述。
     *
     * @return 例如 {@code qdrant:small_rag_text_reindex_state}
     */
    String location();
}
