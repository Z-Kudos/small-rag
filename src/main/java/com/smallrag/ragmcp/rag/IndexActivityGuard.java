package com.smallrag.ragmcp.rag;

import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicReference;

/**
 * 单实例索引写入活动的互斥标记。
 *
 * <p>重建任务（{@code reindex:<taskId>}）与目录导入（{@code sources}）都会写入
 * Qdrant 与归档；两者并发会互相删除/覆盖对方刚写入的片段，因此用同一个
 * 进程内 owner 标记串行化。单实例部署不需要续租或跨进程锁。
 *
 * <p>获取成功后返回一次性 {@link Lease} 句柄；释放必须出示同一个句柄。
 * 内部按引用比较令牌而不是标签内容，因此过期持有者的重复释放不会误放
 * 同名标签的新持有者（ABA 防护）。
 *
 * @author zjk
 */
@Component
@Slf4j
public class IndexActivityGuard {

    /**
     * 目录导入活动标识。
     */
    public static final String SOURCES = "sources";

    /**
     * 向量数据有效期清理活动标识。
     */
    public static final String RETENTION = "retention";

    private final AtomicReference<Holder> holder = new AtomicReference<>();

    /**
     * 一次获取的活动锁凭据；令牌为本次获取新建的对象，只在同一实例上释放有效。
     */
    public static final class Lease {

        private final String label;
        private final Object token = new Object();

        private Lease(String label) {
            this.label = label;
        }

        /**
         * @return 获取时的活动标识
         */
        public String label() {
            return label;
        }
    }

    private record Holder(String label, Lease lease) {
    }

    /**
     * 重建任务活动标识。
     *
     * @param taskId 任务 id
     * @return 活动标识
     */
    public static String reindex(String taskId) {
        return "reindex:" + taskId;
    }

    /**
     * 尝试获取活动锁。
     *
     * @param label 活动标识，例如 {@code reindex:<taskId>} 或 {@code sources}
     * @return 获取成功时返回租约；标签空白或锁已被占用时为空
     */
    public Optional<Lease> tryAcquire(String label) {
        if (label == null || label.isBlank()) {
            return Optional.empty();
        }
        Lease lease = new Lease(label);
        if (!holder.compareAndSet(null, new Holder(label, lease))) {
            log.debug("索引活动锁已被占用: current={}, requested={}", owner().orElse(null), label);
            return Optional.empty();
        }
        return Optional.of(lease);
    }

    /**
     * 释放活动锁：仅当当前持有者的租约与传入租约是同一引用时才释放。
     *
     * @param lease 获取时返回的租约
     * @return true 表示本次调用释放了锁
     */
    public boolean release(Lease lease) {
        if (lease == null) {
            return false;
        }
        while (true) {
            Holder current = holder.get();
            if (current == null || current.lease() != lease) {
                log.debug("忽略非持有者的释放请求: current={}, requested={}",
                        current == null ? null : current.label(), lease.label());
                return false;
            }
            if (holder.compareAndSet(current, null)) {
                return true;
            }
        }
    }

    /**
     * 当前实例是否持有该活动锁。
     *
     * @param label 活动标识
     * @return true 表示持有
     */
    public boolean isHeldBy(String label) {
        Holder current = holder.get();
        return label != null && current != null && Objects.equals(current.label(), label);
    }

    /**
     * @return 当前活动标识
     */
    public Optional<String> owner() {
        Holder current = holder.get();
        return current == null ? Optional.empty() : Optional.of(current.label());
    }
}
