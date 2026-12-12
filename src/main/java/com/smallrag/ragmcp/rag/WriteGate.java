package com.smallrag.ragmcp.rag;

/**
 * 单篇写入门控：包装 {@link IndexActivityGuard} 的获取/释放，供写入路径复用。
 *
 * <p>当前线程已持有现役租约时直接放行（嵌套写入，如目录导入或重建任务内部
 * 回调），返回 {@code null} 表示复用了外层租约；否则尝试获取
 * {@code service-write:<kind>} 租约，被其他索引活动占用时快速失败。
 *
 * <p>从 {@link RagService} 抽出，行为不变。
 *
 * @author zjk
 */
class WriteGate {

    private final IndexActivityGuard activity;

    WriteGate(IndexActivityGuard activity) {
        this.activity = activity;
    }

    /**
     * 获取写入租约，或在当前线程已持有租约时复用外层租约。
     *
     * <p>返回非空租约时由调用方在 finally {@link #release(IndexActivityGuard.Lease)}；
     * 返回 null 表示复用了外层租约，不得释放。
     *
     * @param kind 写入类型，用于活动标识 {@code service-write:<kind>}
     * @return 本次获取的租约；嵌套写入时为 null
     * @throws IllegalStateException 其他索引活动持有锁时
     */
    IndexActivityGuard.Lease acquire(String kind) {
        if (activity.isHeldByCurrentThread()) {
            return null;
        }
        return activity.tryAcquire("service-write:" + kind)
                .orElseThrow(() -> new IllegalStateException(
                        "索引活动进行中（" + activity.owner().orElse("unknown") + "），请稍后重试"));
    }

    /**
     * 释放 {@link #acquire(String)} 获取的租约；嵌套写入（null）为空操作。
     *
     * @param lease 本次获取的租约，可为 null
     */
    void release(IndexActivityGuard.Lease lease) {
        if (lease != null) {
            activity.release(lease);
        }
    }
}
