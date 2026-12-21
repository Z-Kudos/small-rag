package com.smallrag.ragmcp.rag.reindex;

import lombok.extern.slf4j.Slf4j;
import okhttp3.Call;
import okhttp3.Interceptor;

import java.io.IOException;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 任务级主动取消作用域：把取消信号与该任务发起的 OkHttp 调用关联起来。
 *
 * <p>重建线程在任务开始时 {@link #open()}（绑定到当前线程），OpenAI SDK 的 OkHttp
 * 拦截器通过 {@link #interceptor()} 把在途 {@link Call} 登记进来；看门狗硬超时调用
 * {@link #cancel()} 直接取消这些调用，避免线程一直卡在 socket 读上直到 read timeout。
 *
 * <p>作用域通过 {@link ThreadLocal} 绑定，因此必须在同一线程内 open / 发起调用 / close。
 * 非重建线程没有绑定作用域，拦截器直接放行。
 *
 * @author zjk
 */
@Slf4j
public final class CancellationScope implements AutoCloseable {

    private static final ThreadLocal<CancellationScope> CURRENT = new ThreadLocal<>();

    private final Set<Call> inFlight = ConcurrentHashMap.newKeySet();
    private final CancellationScope previous;

    private volatile boolean cancelled;
    private volatile boolean closed;

    private CancellationScope(CancellationScope previous) {
        this.previous = previous;
    }

    /**
     * 在当前线程打开作用域；必须用 try-with-resources 关闭。
     *
     * <p>嵌套语义：同线程重复 open 时，外层作用域会被取消（它已不再是最内层，
     * 无法再保证其登记的在途调用会被关闭流程回收）；内层关闭后恢复外层绑定，
     * 但外层保持已取消状态。调用方不应在同线程合法嵌套两个都需要继续工作的作用域。
     *
     * @return 新作用域
     */
    public static CancellationScope open() {
        CancellationScope previous = CURRENT.get();
        CancellationScope scope = new CancellationScope(previous);
        CURRENT.set(scope);
        if (previous != null) {
            // 泄漏防护：旧作用域先取消，避免其在途调用失管
            previous.cancel();
        }
        return scope;
    }

    /**
     * 注册到 OpenAI SDK 的 OkHttp 客户端：把在途调用登记到当前线程的作用域。
     *
     * <p>没有绑定作用域（普通入库 / 检索调用）时直接放行。
     *
     * @return OkHttp 拦截器
     */
    public static Interceptor interceptor() {
        return chain -> {
            CancellationScope scope = CURRENT.get();
            if (scope == null) {
                return chain.proceed(chain.request());
            }
            if (scope.cancelled) {
                throw new IOException("重建任务已撤销，调用未发出");
            }
            Call call = chain.call();
            scope.inFlight.add(call);
            try {
                if (scope.cancelled) {
                    throw new IOException("重建任务已撤销，调用未发出");
                }
                return chain.proceed(chain.request());
            } finally {
                scope.inFlight.remove(call);
            }
        };
    }

    /**
     * 取消作用域内所有在途调用；可重复调用。
     */
    public void cancel() {
        cancelled = true;
        int count = inFlight.size();
        for (Call call : inFlight) {
            call.cancel();
        }
        if (count > 0) {
            log.debug("已主动取消 {} 个在途 Embedding 调用", count);
        }
    }

    /**
     * @return 是否已取消
     */
    public boolean isCancelled() {
        return cancelled;
    }

    @Override
    public void close() {
        cancel();
        closed = true;
        if (CURRENT.get() == this) {
            // 恢复外层绑定，但跳过已关闭的作用域：乱序关闭时不能把线程永久绑定到
            // 已关闭且已取消的外层（否则后续调用全部被拒绝且无法再清除）
            CancellationScope restored = previous;
            while (restored != null && restored.closed) {
                restored = restored.previous;
            }
            if (restored == null) {
                CURRENT.remove();
            } else {
                CURRENT.set(restored);
            }
        }
    }
}
