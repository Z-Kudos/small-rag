package com.smallrag.ragmcp.rag.vectorstore;

import java.util.concurrent.ExecutionException;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/**
 * Qdrant 异步调用的等待助手。
 *
 * <p>{@code Future.get(timeout)} 超时只让调用线程放弃等待，不会取消底层 gRPC 调用；
 * 不取消的话，超时后的 RPC 仍会占用资源直到服务端返回，并与后续重试重叠。
 *
 * @author zjk
 */
final class QdrantFutures {

    private QdrantFutures() {
    }

    /**
     * 等待异步调用；超时时取消底层调用再抛出。
     *
     * @param future    异步调用
     * @param timeoutMs 等待上限（毫秒）
     * @param <T>       结果类型
     * @return 调用结果
     * @throws InterruptedException 等待被中断
     * @throws ExecutionException   调用失败
     * @throws TimeoutException     等待超时（底层调用已取消）
     */
    static <T> T await(Future<T> future, long timeoutMs)
            throws InterruptedException, ExecutionException, TimeoutException {
        try {
            return future.get(timeoutMs, TimeUnit.MILLISECONDS);
        } catch (TimeoutException e) {
            future.cancel(true);
            throw e;
        }
    }
}
