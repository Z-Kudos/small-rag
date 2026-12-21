package com.smallrag.ragmcp.config;

import io.grpc.Status;
import io.grpc.StatusRuntimeException;
import io.qdrant.client.QdrantClient;
import io.qdrant.client.grpc.Collections.CollectionInfo;
import io.qdrant.client.grpc.Collections.CollectionParams;
import io.qdrant.client.grpc.Collections.Distance;
import io.qdrant.client.grpc.Collections.PayloadSchemaType;
import io.qdrant.client.grpc.Collections.VectorParams;
import io.qdrant.client.grpc.Collections.VectorsConfig;
import lombok.extern.slf4j.Slf4j;

import java.time.Duration;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/**
 * Qdrant 集合生命周期管理：幂等创建集合、校验维度，并在连接类失败后
 * 由 daemon 线程按 {@link #RETRY_INTERVAL_MS} 周期重试。
 *
 * <p>启动线程上的首次 {@link #ensureAtStartup()} 保留 fail-fast 语义：
 * 维度不一致直接抛出阻断启动。后台重试只针对连接类失败；重试中若发现
 * 维度不一致，记录 error 并停止（daemon 线程不能决定进程退出）。
 *
 * @author zjk
 */
@Slf4j
class QdrantCollectionManager implements AutoCloseable {

    /** 连接类失败后的后台重试间隔。 */
    static final long RETRY_INTERVAL_MS = 30_000L;

    /**
     * 在 {@code rag.qdrant.init-timeout-ms} 之上追加的余量：同一超时同时用于
     * {@code Future.get} 等待与 payload 索引 RPC 的 gRPC deadline，留出回调/调度开销，
     * 避免 RPC 刚返回、等待方却已先超时。
     */
    static final long INIT_TIMEOUT_MARGIN_MS = 1_000L;

    /**
     * 过滤 / 图查询依赖的 payload 字段：统一建 keyword 索引。
     *
     * <p>{@code tags} 是数组字段：Qdrant 的 keyword 索引会为数组的每个元素建索引，
     * 因此命中任一标签的过滤同样走索引。已有集合在下次 {@link #ensure()} 时补齐。
     */
    static final List<String> PAYLOAD_INDEX_FIELDS =
            List.of("doc_id", "parent_id", "heading_path", "chunk_type", "tags", "category");

    private final QdrantClient client;
    private final QdrantProperties properties;
    private final ScheduledExecutorService retryScheduler;
    private final boolean ownsRetryScheduler;

    /**
     * 本进程内已确认存在的 payload 索引（{@code collection + '\0' + field}）。
     * 避免每次 ensure / 重试都重复发起 RPC；进程重启后由 “already exists” 分支重新填充。
     */
    private final Set<String> ensuredPayloadIndexes = ConcurrentHashMap.newKeySet();

    QdrantCollectionManager(QdrantClient client, QdrantProperties properties) {
        this(client, properties, Executors.newSingleThreadScheduledExecutor(runnable -> {
            Thread thread = new Thread(runnable, "qdrant-collection-init");
            thread.setDaemon(true);
            return thread;
        }), true);
    }

    /**
     * 可测试性构造器：允许注入调度器。
     *
     * <p>{@code close()} 只关闭本类自建的调度器：注入的调度器由调用方拥有，
     * 关闭它会把共享资源一起销毁。
     */
    QdrantCollectionManager(QdrantClient client, QdrantProperties properties,
            ScheduledExecutorService retryScheduler) {
        this(client, properties, retryScheduler, false);
    }

    QdrantCollectionManager(QdrantClient client, QdrantProperties properties,
            ScheduledExecutorService retryScheduler, boolean ownsRetryScheduler) {
        this.client = client;
        this.properties = properties;
        this.retryScheduler = retryScheduler;
        this.ownsRetryScheduler = ownsRetryScheduler;
    }

    /**
     * 启动时调用一次：连接类失败不阻断启动，改为后台重试；
     * 维度不一致仍在调用线程（主线程）抛出。
     */
    void ensureAtStartup() {
        try {
            ensure();
        } catch (DimensionMismatchException e) {
            throw e;
        } catch (Exception e) {
            if (Thread.currentThread().isInterrupted()) {
                throw e;
            }
            if (!isRetryable(e)) {
                log.error("Qdrant 集合初始化失败（非连接类错误，不再重试）: collection={}, 原因={}",
                        properties.getCollectionName(), e.toString());
                return;
            }
            log.warn("Qdrant 集合初始化失败（不阻断启动，{}s 后后台重试）: collection={}, 原因={}",
                    RETRY_INTERVAL_MS / 1000, properties.getCollectionName(), e.toString());
            scheduleRetry();
        }
    }

    /**
     * 应用关闭时停止后台重试线程，避免 QdrantClient 关闭后仍执行排队中的重试。
     *
     * <p>只关闭本类创建的调度器；构造器注入的调度器归调用方所有，不在此处销毁。
     */
    @Override
    public void close() {
        if (ownsRetryScheduler) {
            retryScheduler.shutdownNow();
        }
    }

    /**
     * 幂等初始化：集合不存在时创建，随后校验维度。可安全重复调用。
     */
    void ensure() {
        String collection = properties.getCollectionName();
        long timeout = properties.getInitTimeoutMs() + INIT_TIMEOUT_MARGIN_MS;
        try {
            boolean exists = Boolean.TRUE.equals(
                    await(client.collectionExistsAsync(collection), timeout));
            if (!exists) {
                createCollection(collection, timeout);
            }
            validateDimension(collection, timeout);
            ensurePayloadIndexes(collection, timeout);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Qdrant 集合初始化被中断: collection=" + collection, e);
        } catch (ExecutionException | TimeoutException e) {
            throw new IllegalStateException("Qdrant 集合初始化失败: collection=" + collection
                    + "，原因=" + reason(e), e);
        }
    }

    /**
     * 等待异步 RPC：{@code Future.get} 超时只放弃等待、不会取消底层调用，
     * 必须显式取消，否则 30s 后的重试会与仍在途的 gRPC 请求重叠。
     *
     * @param future  异步调用
     * @param timeout 等待上限（毫秒）
     * @return 调用结果
     */
    private static <T> T await(Future<T> future, long timeout)
            throws InterruptedException, ExecutionException, TimeoutException {
        try {
            return future.get(timeout, TimeUnit.MILLISECONDS);
        } catch (TimeoutException e) {
            future.cancel(true);
            throw e;
        } catch (InterruptedException e) {
            // 中断同样是放弃等待：取消底层调用，并恢复中断标志交给调用方处理
            future.cancel(true);
            Thread.currentThread().interrupt();
            throw e;
        }
    }

    private void createCollection(String collection, long timeout)
            throws InterruptedException, ExecutionException, TimeoutException {
        VectorParams vectorParams = VectorParams.newBuilder()
                .setSize(properties.getDimension())
                .setDistance(Distance.Cosine)
                .build();
        await(client.createCollectionAsync(collection, vectorParams), timeout);
        log.info("Qdrant 集合创建成功: {}, 维度={}, 距离=Cosine",
                collection, properties.getDimension());
    }

    private void validateDimension(String collection, long timeout)
            throws InterruptedException, ExecutionException, TimeoutException {
        Integer actual = readVectorSize(collection, timeout);
        // 与 createCollection 的成功日志区分：此处只表示“已读到集合信息并校验维度”
        log.info("Qdrant 集合维度校验: collection={}, 配置维度={}, 集合维度={}",
                collection, properties.getDimension(), actual);
        if (actual == null) {
            // 集合已证明存在，此处仅维度不可读：按 fail-fast 处理，不得带病放行
            throw new DimensionMismatchException(String.format(
                    "Qdrant 集合已存在但维度不可读，拒绝静默跳过维度校验：collection=%s。%n"
                            + "请确认 Qdrant 可用后重启；若集合维度与 EMBEDDING_MODEL 的输出不一致，"
                            + "请让 EMBEDDING_DIMENSION（rag.qdrant.dimension）与模型维度一致，"
                            + "或改名 / 重建集合并全量重建索引。",
                    collection));
        }
        if (actual != properties.getDimension()) {
            throw new DimensionMismatchException(String.format(
                    "Qdrant 集合维度与配置不一致：collection=%s, 集合维度=%d, rag.qdrant.dimension=%d。%n"
                            + "请让 EMBEDDING_DIMENSION（rag.qdrant.dimension）与 EMBEDDING_MODEL 的输出维度一致，"
                            + "或改用新集合名 / 重建集合并全量重建索引。",
                    collection, actual, properties.getDimension()));
        }
    }

    /**
     * 幂等创建过滤字段的 keyword payload 索引。
     *
     * <p>已存在的索引由 Qdrant 返回 already-exists 错误：视为成功并记住，
     * 每个字段每个进程只告警/记录一次；其他错误（连接类）沿用 ensure 的
     * 重试语义向上抛出。
     */
    private void ensurePayloadIndexes(String collection, long timeout)
            throws InterruptedException, ExecutionException, TimeoutException {
        for (String field : PAYLOAD_INDEX_FIELDS) {
            String key = collection + '\0' + field;
            if (ensuredPayloadIndexes.contains(key)) {
                continue;
            }
            try {
                await(client.createPayloadIndexAsync(collection, field, PayloadSchemaType.Keyword,
                        null, false, null, Duration.ofMillis(timeout)), timeout);
                ensuredPayloadIndexes.add(key);
                log.info("Qdrant payload 索引就绪: collection={}, field={}, type=keyword", collection, field);
            } catch (ExecutionException e) {
                if (isAlreadyExists(e)) {
                    ensuredPayloadIndexes.add(key);
                    log.info("Qdrant payload 索引已存在，跳过: collection={}, field={}", collection, field);
                    continue;
                }
                throw e;
            }
        }
    }

    private static boolean isAlreadyExists(ExecutionException e) {
        Throwable cause = e.getCause();
        if (cause instanceof StatusRuntimeException status
                && status.getStatus().getCode() == Status.Code.ALREADY_EXISTS) {
            return true;
        }
        String message = cause == null ? e.getMessage() : cause.getMessage();
        return message != null && message.toLowerCase(Locale.ROOT).contains("already exists");
    }

    private Integer readVectorSize(String collection, long timeout)
            throws InterruptedException, ExecutionException, TimeoutException {
        CollectionInfo info = await(client.getCollectionInfoAsync(collection), timeout);
        if (!info.hasConfig()) {
            return null;
        }
        CollectionParams params = info.getConfig().getParams();
        if (!params.hasVectorsConfig()) {
            return null;
        }
        VectorsConfig vectorsConfig = params.getVectorsConfig();
        if (vectorsConfig.getConfigCase() != VectorsConfig.ConfigCase.PARAMS) {
            return null;
        }
        long size = vectorsConfig.getParams().getSize();
        // 超过 int 的维度视为不可读：交由 validateDimension 以 DimensionMismatchException fail-fast，
        // 而不是抛 ArithmeticException 被当成可重试故障。
        return size <= 0L || size > Integer.MAX_VALUE ? null : (int) size;
    }

    private void scheduleRetry() {
        try {
            retryScheduler.schedule(this::retry, RETRY_INTERVAL_MS, TimeUnit.MILLISECONDS);
        } catch (RejectedExecutionException e) {
            log.debug("Qdrant 集合初始化重试调度被拒绝（应用正在关闭）: {}", e.toString());
        }
    }

    private void retry() {
        try {
            ensure();
            log.info("Qdrant 集合初始化重试成功: collection={}", properties.getCollectionName());
        } catch (DimensionMismatchException e) {
            log.error("Qdrant 集合维度不一致，停止后台重试（修复配置后重启）: {}", e.getMessage());
        } catch (Exception e) {
            if (Thread.currentThread().isInterrupted()) {
                log.warn("Qdrant 集合初始化重试被中断，停止重试: {}", e.toString());
                return;
            }
            if (!isRetryable(e)) {
                log.error("Qdrant 集合初始化重试失败（非连接类错误），停止后台重试: collection={}, 原因={}",
                        properties.getCollectionName(), e.toString());
                return;
            }
            log.warn("Qdrant 集合初始化重试失败，{}s 后继续: collection={}, 原因={}",
                    RETRY_INTERVAL_MS / 1000, properties.getCollectionName(), e.toString());
            scheduleRetry();
        }
    }

    /**
     * 是否属于可重试的连接类失败：超时、{@link java.io.IOException}（拒绝连接 / DNS / 读写超时）
     * 或 gRPC 的 UNAVAILABLE / DEADLINE_EXCEEDED。
     *
     * <p>维度不一致、算术错误、认证 / 权限等永久性错误不重试：无限重试只会每 30 秒刷一条
     * warn 并掩盖真正的配置问题。
     */
    private static boolean isRetryable(Throwable error) {
        Set<Throwable> seen = Collections.newSetFromMap(new IdentityHashMap<>());
        for (Throwable cause = error; cause != null && seen.add(cause); cause = cause.getCause()) {
            if (cause instanceof DimensionMismatchException || cause instanceof ArithmeticException) {
                return false;
            }
            if (cause instanceof TimeoutException || cause instanceof java.io.IOException) {
                return true;
            }
            if (cause instanceof StatusRuntimeException status) {
                Status.Code code = status.getStatus().getCode();
                if (code == Status.Code.UNAVAILABLE || code == Status.Code.DEADLINE_EXCEEDED) {
                    return true;
                }
            }
        }
        return false;
    }

    private static String reason(Exception e) {
        Throwable cause = e.getCause() != null ? e.getCause() : e;
        return cause.toString();
    }

    /**
     * 集合维度与配置不一致：配置错误，必须阻断启动。
     */
    static final class DimensionMismatchException extends IllegalStateException {
        DimensionMismatchException(String message) {
            super(message);
        }
    }
}
