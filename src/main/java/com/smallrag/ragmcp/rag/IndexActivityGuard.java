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
 * 内部按租约引用比较而不是标签内容，因此过期持有者的重复释放不会误放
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
     * 当前线程持有的租约。ThreadLocal 天然按线程隔离：租约被转交后，
     * 原线程的登记仍存在，但 {@link Lease#ownerThread} 已指向新线程，
     * 因此原线程不会再被判定为持有者。
     */
    private final ThreadLocal<Lease> current = new ThreadLocal<>();

    /**
     * 一次获取的活动锁凭据；释放按引用比较，只有同一实例能释放。
     *
     * <p>实现 {@link AutoCloseable} 以支持 try-with-resources：
     * {@code acquireServiceWrite} 的嵌套复用返回 null，try-with-resources 对 null 资源安全。
     */
    public static final class Lease implements AutoCloseable {

        private final IndexActivityGuard guard;
        private final String label;
        private volatile Thread ownerThread;

        private Lease(IndexActivityGuard guard, String label) {
            this.guard = guard;
            this.label = label;
        }

        /**
         * @return 获取时的活动标识
         */
        public String label() {
            return label;
        }

        /**
         * 把租约转交给当前线程（重建任务的工作线程）。
         *
         * <p>只更新所有者线程并登记当前线程的 ThreadLocal；原线程即使仍保留
         * 同一租约的登记，也会因所有者线程不符而不再被判定为持有者。
         *
         * <p>顺序有意为“先登记、后发布”：{@link #isHeldByCurrentThread()} 同时要求
         * ThreadLocal 指向现役租约且 {@code ownerThread} 是当前线程。先登记可保证移交
         * 期间旧 owner（若仍登记）至少还被识别为持有者，不会出现“没有任何线程持有”
         * 的窗口而让嵌套写入被误拒；worker 自身在方法返回后两条条件都满足。
         * 若先发布 {@code ownerThread}，旧 owner 会在 worker 尚未登记时立刻失去资格，
         * 窗口内反而无人持有。
         */
        public void transferToCurrentThread() {
            guard.current.set(this);
            ownerThread = Thread.currentThread();
        }

        /** 释放本租约（已释放或已被看门狗强制释放时为空操作）。 */
        @Override
        public void close() {
            guard.releaseServiceWrite(this);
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
        Lease lease = new Lease(this, label);
        if (!holder.compareAndSet(null, new Holder(label, lease))) {
            log.debug("索引活动锁已被占用: current={}, requested={}", owner().orElse(null), label);
            return Optional.empty();
        }
        lease.ownerThread = Thread.currentThread();
        current.set(lease);
        return Optional.of(lease);
    }

    /**
     * 释放活动锁：仅当当前持有者的租约与传入租约是同一引用时才释放。
     *
     * <p>有意按租约令牌而不是 {@code ownerThread} 校验：看门狗与关停路径需要从
     * 非持有线程强制释放（工作线程可能已卡死或尚未退出）。释放资格由是否持有同一
     * 租约引用决定，而不是由调用线程决定；同名标签的 ABA 风险也由租约引用比较
     * （{@code current.lease() != lease}）保证，不要改成 owner 校验。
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
                // 看门狗可能已强制释放：本线程的陈旧登记也要清掉，避免长期线程池
                // 线程一直持有 Lease（及其 guard / Thread 引用）
                if (this.current.get() == lease) {
                    this.current.remove();
                }
                log.debug("忽略非持有者的释放请求: current={}, requested={}",
                        current == null ? null : current.label(), lease.label());
                return false;
            }
            if (holder.compareAndSet(current, null)) {
                // ThreadLocal 按线程隔离：只清理“本线程登记且仍指向该租约”的条目
                if (this.current.get() == lease) {
                    this.current.remove();
                }
                return true;
            }
        }
    }

    /**
     * 服务层写入门控：当前线程已持有现役租约时复用（返回 null），否则获取
     * {@code service-write:<kind>}；被其他索引活动占用时快速失败。
     *
     * <p>单篇写入服务（RagService / ChunkEditService）共用同一协议：嵌套复用、
     * 快速失败与错误文案只在此处维护。
     *
     * @param kind 写入类型
     * @return 本次获取的租约；嵌套写入时为 null
     * @throws IllegalStateException 其他索引活动持有锁时
     */
    public Lease acquireServiceWrite(String kind) {
        if (isHeldByCurrentThread()) {
            return null;
        }
        return tryAcquire("service-write:" + kind)
                .orElseThrow(() -> new IllegalStateException(
                        "索引活动进行中（" + owner().orElse("unknown") + "），请稍后重试"));
    }

    /**
     * 释放 {@link #acquireServiceWrite(String)} 获取的租约；嵌套写入（null）为空操作。
     *
     * @param lease 本次获取的租约，可为 null
     */
    public void releaseServiceWrite(Lease lease) {
        if (lease != null) {
            release(lease);
        }
    }

    /**
     * 清除当前线程的租约登记（重建任务工作线程退出前调用）。
     *
     * <p>只解绑 ThreadLocal，不释放锁；锁仍由任务持有的租约按令牌释放。
     */
    public void clearCurrentThreadLease() {
        current.remove();
    }

    /**
     * 当前线程是否持有现役租约。
     *
     * <p>要求 ThreadLocal 指向当前持有者的租约，且租约的所有者线程就是当前线程：
     * 租约被转交给工作线程后，提交线程即使登记未清也不再判定为持有者。
     *
     * @return true 表示当前线程持有活动锁
     */
    public boolean isHeldByCurrentThread() {
        Lease lease = current.get();
        Holder holderNow = holder.get();
        return lease != null && holderNow != null && holderNow.lease() == lease
                && lease.ownerThread == Thread.currentThread();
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
