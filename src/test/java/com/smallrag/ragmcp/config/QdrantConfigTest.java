package com.smallrag.ragmcp.config;

import com.google.common.util.concurrent.Futures;
import com.smallrag.ragmcp.rag.KnowledgeBaseProbe;
import io.grpc.Status;
import io.grpc.StatusRuntimeException;
import io.qdrant.client.QdrantClient;
import io.qdrant.client.grpc.Collections.CollectionConfig;
import io.qdrant.client.grpc.Collections.CollectionInfo;
import io.qdrant.client.grpc.Collections.CollectionOperationResponse;
import io.qdrant.client.grpc.Collections.CollectionParams;
import io.qdrant.client.grpc.Collections.Distance;
import io.qdrant.client.grpc.Collections.PayloadSchemaType;
import io.qdrant.client.grpc.Collections.VectorParams;
import io.qdrant.client.grpc.Collections.VectorParamsMap;
import io.qdrant.client.grpc.Collections.VectorsConfig;
import io.qdrant.client.grpc.Points;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.beans.factory.SmartInitializingSingleton;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;

import java.net.ConnectException;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * @author zjk
 */
class QdrantConfigTest {

    private static final String COLLECTION = new QdrantProperties().getCollectionName();

    private static CollectionInfo collectionInfo(long vectorSize) {
        return CollectionInfo.newBuilder()
                .setConfig(CollectionConfig.newBuilder()
                        .setParams(CollectionParams.newBuilder()
                                .setVectorsConfig(VectorsConfig.newBuilder()
                                        .setParams(VectorParams.newBuilder()
                                                .setSize(vectorSize)
                                                .setDistance(Distance.Cosine)))))
                .build();
    }

    private static void stubPayloadIndexes(QdrantClient client) {
        when(client.createPayloadIndexAsync(anyString(), anyString(), any(PayloadSchemaType.class),
                any(), any(), any(), any()))
                .thenReturn(Futures.immediateFuture(Points.UpdateResult.getDefaultInstance()));
    }

    private static SmartInitializingSingleton initializer(QdrantClient client, QdrantProperties properties) {
        QdrantCollectionManager manager = new QdrantCollectionManager(
                client, properties, mock(ScheduledExecutorService.class));
        return new QdrantConfig().qdrantCollectionInitializer(manager);
    }

    @Test
    void existingCollectionWithUnreadableDimensionFailsFast() {
        QdrantClient client = mock(QdrantClient.class);
        when(client.collectionExistsAsync(COLLECTION))
                .thenReturn(Futures.immediateFuture(true));
        when(client.getCollectionInfoAsync(COLLECTION))
                .thenReturn(Futures.immediateFuture(CollectionInfo.newBuilder().build()));

        QdrantProperties properties = new QdrantProperties();
        SmartInitializingSingleton initializer = initializer(client, properties);

        // 集合已存在但维度不可读时不得静默放行（fail-fast 旁路）
        assertThatThrownBy(initializer::afterSingletonsInstantiated)
                .isInstanceOf(QdrantCollectionManager.DimensionMismatchException.class)
                .hasMessageContaining("维度不可读")
                .hasMessageContaining("EMBEDDING_DIMENSION")
                .hasMessageContaining("EMBEDDING_MODEL");
    }

    @Test
    void existingCollectionWithMismatchedDimensionFailsFast() {
        QdrantClient client = mock(QdrantClient.class);
        QdrantProperties properties = new QdrantProperties();
        when(client.collectionExistsAsync(COLLECTION)).thenReturn(Futures.immediateFuture(true));
        when(client.getCollectionInfoAsync(COLLECTION))
                .thenReturn(Futures.immediateFuture(collectionInfo(properties.getDimension() + 1L)));

        SmartInitializingSingleton initializer = initializer(client, properties);

        // 真正的维度不一致分支：异常类型与两个维度值都必须可区分
        assertThatThrownBy(initializer::afterSingletonsInstantiated)
                .isInstanceOf(QdrantCollectionManager.DimensionMismatchException.class)
                .hasMessageContaining("集合维度=" + (properties.getDimension() + 1))
                .hasMessageContaining("rag.qdrant.dimension=" + properties.getDimension());
    }

    @Test
    void createsMissingCollectionWithConfiguredDimensionAndCosine() {
        QdrantClient client = mock(QdrantClient.class);
        QdrantProperties properties = new QdrantProperties();
        when(client.collectionExistsAsync(COLLECTION)).thenReturn(Futures.immediateFuture(false));
        when(client.createCollectionAsync(eq(COLLECTION), any(VectorParams.class)))
                .thenReturn(Futures.immediateFuture(CollectionOperationResponse.getDefaultInstance()));
        when(client.getCollectionInfoAsync(COLLECTION))
                .thenReturn(Futures.immediateFuture(collectionInfo(properties.getDimension())));
        stubPayloadIndexes(client);
        QdrantCollectionManager manager = new QdrantCollectionManager(
                client, properties, mock(ScheduledExecutorService.class));

        manager.ensure();

        ArgumentCaptor<VectorParams> params = ArgumentCaptor.forClass(VectorParams.class);
        verify(client).createCollectionAsync(eq(COLLECTION), params.capture());
        assertThat(params.getValue().getSize()).isEqualTo(properties.getDimension());
        assertThat(params.getValue().getDistance()).isEqualTo(Distance.Cosine);
        // 创建之后必须再校验维度，而不是创建完就放行
        verify(client).getCollectionInfoAsync(COLLECTION);
    }

    @Test
    void namedVectorsConfigFailsFastAsUnreadableDimension() {
        QdrantClient client = mock(QdrantClient.class);
        QdrantProperties properties = new QdrantProperties();
        when(client.collectionExistsAsync(COLLECTION)).thenReturn(Futures.immediateFuture(true));
        when(client.getCollectionInfoAsync(COLLECTION)).thenReturn(Futures.immediateFuture(
                CollectionInfo.newBuilder()
                        .setConfig(CollectionConfig.newBuilder()
                                .setParams(CollectionParams.newBuilder()
                                        .setVectorsConfig(VectorsConfig.newBuilder()
                                                .setParamsMap(VectorParamsMap.newBuilder()
                                                        .putMap("text", VectorParams.newBuilder()
                                                                .setSize(properties.getDimension())
                                                                .setDistance(Distance.Cosine).build())))))
                        .build()));
        QdrantCollectionManager manager = new QdrantCollectionManager(
                client, properties, mock(ScheduledExecutorService.class));

        // named vectors 的维度不可从 Params 分支读取：必须 fail-fast 而不是静默跳过
        assertThatThrownBy(manager::ensure)
                .isInstanceOf(QdrantCollectionManager.DimensionMismatchException.class)
                .hasMessageContaining("维度不可读");
    }

    @Test
    void absurdVectorSizeFailsAsUnreadableDimensionNotArithmetic() {
        QdrantClient client = mock(QdrantClient.class);
        QdrantProperties properties = new QdrantProperties();
        when(client.collectionExistsAsync(COLLECTION)).thenReturn(Futures.immediateFuture(true));
        when(client.getCollectionInfoAsync(COLLECTION))
                .thenReturn(Futures.immediateFuture(collectionInfo((long) Integer.MAX_VALUE + 1L)));
        QdrantCollectionManager manager = new QdrantCollectionManager(
                client, properties, mock(ScheduledExecutorService.class));

        assertThatThrownBy(manager::ensure)
                .isInstanceOf(QdrantCollectionManager.DimensionMismatchException.class)
                .hasMessageContaining("维度不可读");
    }

    @Test
    void invalidPropertiesFailFastOnValidate() {
        // 校验由 CommonRagConfig 的校验器在绑定后执行（qdrant 模式），
        // 不再经 QdrantConfig.qdrantClient 重复调用：这里直接验证 validate() 本身
        QdrantProperties properties = new QdrantProperties();
        properties.setDimension(0);
        assertThatThrownBy(properties::validate)
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("dimension");

        QdrantProperties badPort = new QdrantProperties();
        badPort.setPort(70_000);
        assertThatThrownBy(badPort::validate)
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("port");

        QdrantProperties blankHost = new QdrantProperties();
        blankHost.setHost(" ");
        assertThatThrownBy(blankHost::validate)
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("QDRANT_HOST");

        QdrantProperties blankCollection = new QdrantProperties();
        blankCollection.setCollectionName("");
        assertThatThrownBy(blankCollection::validate)
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("QDRANT_COLLECTION");
    }

    @Test
    void initializerRetriesAfterConnectionFailure() {
        QdrantClient client = mock(QdrantClient.class);
        ScheduledExecutorService scheduler = mock(ScheduledExecutorService.class);
        QdrantProperties properties = new QdrantProperties();
        when(client.collectionExistsAsync(COLLECTION))
                .thenReturn(Futures.immediateFailedFuture(new ConnectException("connection refused")))
                .thenReturn(Futures.immediateFuture(true));
        when(client.getCollectionInfoAsync(COLLECTION))
                .thenReturn(Futures.immediateFuture(collectionInfo(properties.getDimension())));
        stubPayloadIndexes(client);

        QdrantCollectionManager manager =
                new QdrantCollectionManager(client, properties, scheduler);

        // 连接类失败不得抛到主线程（不阻断启动）
        assertThatCode(manager::ensureAtStartup).doesNotThrowAnyException();

        ArgumentCaptor<Runnable> retry = ArgumentCaptor.forClass(Runnable.class);
        verify(scheduler).schedule(retry.capture(),
                eq(QdrantCollectionManager.RETRY_INTERVAL_MS), eq(TimeUnit.MILLISECONDS));
        retry.getValue().run();

        verify(client, times(2)).collectionExistsAsync(COLLECTION);
        // 第二次成功后不再调度重试
        verify(scheduler, times(1)).schedule(any(Runnable.class), anyLong(), any(TimeUnit.class));
    }

    @Test
    void nonRetryableFailureDoesNotScheduleRetry() {
        QdrantClient client = mock(QdrantClient.class);
        ScheduledExecutorService scheduler = mock(ScheduledExecutorService.class);
        QdrantProperties properties = new QdrantProperties();
        when(client.collectionExistsAsync(COLLECTION))
                .thenReturn(Futures.immediateFailedFuture(new StatusRuntimeException(
                        Status.PERMISSION_DENIED.withDescription("no access"))));

        QdrantCollectionManager manager =
                new QdrantCollectionManager(client, properties, scheduler);

        // 权限错误是永久性配置问题：记录 error 后停止，不得每 30s 无限重试
        assertThatCode(manager::ensureAtStartup).doesNotThrowAnyException();
        verify(scheduler, never()).schedule(any(Runnable.class), anyLong(), any(TimeUnit.class));
    }

    @Test
    void dimensionMismatchOnRetryStopsRetrying() {
        QdrantClient client = mock(QdrantClient.class);
        ScheduledExecutorService scheduler = mock(ScheduledExecutorService.class);
        QdrantProperties properties = new QdrantProperties();
        when(client.collectionExistsAsync(COLLECTION))
                .thenReturn(Futures.immediateFailedFuture(new ConnectException("connection refused")))
                .thenReturn(Futures.immediateFuture(true));
        when(client.getCollectionInfoAsync(COLLECTION))
                .thenReturn(Futures.immediateFuture(collectionInfo(properties.getDimension() + 1L)));

        QdrantCollectionManager manager =
                new QdrantCollectionManager(client, properties, scheduler);
        manager.ensureAtStartup();

        ArgumentCaptor<Runnable> retry = ArgumentCaptor.forClass(Runnable.class);
        verify(scheduler).schedule(retry.capture(),
                eq(QdrantCollectionManager.RETRY_INTERVAL_MS), eq(TimeUnit.MILLISECONDS));

        // daemon 重试遇到维度不一致：记录 error 并停止，不抛到调度线程外
        assertThatCode(() -> retry.getValue().run()).doesNotThrowAnyException();
        verify(scheduler, times(1)).schedule(any(Runnable.class), anyLong(), any(TimeUnit.class));
    }

    @Test
    void retryStopsOnNonRetryableError() {
        QdrantClient client = mock(QdrantClient.class);
        ScheduledExecutorService scheduler = mock(ScheduledExecutorService.class);
        QdrantProperties properties = new QdrantProperties();
        when(client.collectionExistsAsync(COLLECTION))
                .thenReturn(Futures.immediateFailedFuture(new ConnectException("connection refused")))
                .thenReturn(Futures.immediateFailedFuture(new StatusRuntimeException(
                        Status.PERMISSION_DENIED.withDescription("no access"))));

        QdrantCollectionManager manager =
                new QdrantCollectionManager(client, properties, scheduler);
        manager.ensureAtStartup();

        ArgumentCaptor<Runnable> retry = ArgumentCaptor.forClass(Runnable.class);
        verify(scheduler).schedule(retry.capture(),
                eq(QdrantCollectionManager.RETRY_INTERVAL_MS), eq(TimeUnit.MILLISECONDS));
        retry.getValue().run();

        // 首次连接失败可重试；重试遇到权限错误后停止，不再排下一轮
        verify(scheduler, times(1)).schedule(any(Runnable.class), anyLong(), any(TimeUnit.class));
    }

    @Test
    void closeDoesNotStopInjectedRetryScheduler() {
        ScheduledExecutorService scheduler = mock(ScheduledExecutorService.class);
        QdrantCollectionManager manager = new QdrantCollectionManager(
                mock(QdrantClient.class), new QdrantProperties(), scheduler);

        manager.close();

        // 注入的调度器归调用方所有：关闭它等于销毁别人的共享资源
        verify(scheduler, never()).shutdownNow();
    }

    @Test
    void closeStopsOwnedRetryScheduler() {
        ScheduledExecutorService scheduler = mock(ScheduledExecutorService.class);
        QdrantCollectionManager manager = new QdrantCollectionManager(
                mock(QdrantClient.class), new QdrantProperties(), scheduler, true);

        manager.close();

        // 自建调度器必须停止，否则后台重试线程会泄漏到 QdrantClient 关闭之后
        verify(scheduler).shutdownNow();
    }

    @Test
    void payloadIndexesCreatedOnceAcrossEnsureCalls() {
        QdrantClient client = mock(QdrantClient.class);
        QdrantProperties properties = new QdrantProperties();
        when(client.collectionExistsAsync(COLLECTION)).thenReturn(Futures.immediateFuture(true));
        when(client.getCollectionInfoAsync(COLLECTION))
                .thenReturn(Futures.immediateFuture(collectionInfo(properties.getDimension())));
        stubPayloadIndexes(client);
        QdrantCollectionManager manager = new QdrantCollectionManager(
                client, properties, mock(ScheduledExecutorService.class));

        manager.ensure();
        manager.ensure();

        // 两次 ensure 只建一次：过滤字段（含 tags 数组字段与 category）统一用 keyword 索引
        ArgumentCaptor<String> fields = ArgumentCaptor.forClass(String.class);
        ArgumentCaptor<PayloadSchemaType> types = ArgumentCaptor.forClass(PayloadSchemaType.class);
        verify(client, times(QdrantCollectionManager.PAYLOAD_INDEX_FIELDS.size()))
                .createPayloadIndexAsync(eq(COLLECTION), fields.capture(),
                types.capture(), any(), any(), any(), any());
        assertThat(fields.getAllValues())
                .containsExactlyElementsOf(QdrantCollectionManager.PAYLOAD_INDEX_FIELDS);
        assertThat(types.getAllValues()).containsOnly(PayloadSchemaType.Keyword);
    }

    @Test
    void existingPayloadIndexIsTolerated() {
        QdrantClient client = mock(QdrantClient.class);
        QdrantProperties properties = new QdrantProperties();
        when(client.collectionExistsAsync(COLLECTION)).thenReturn(Futures.immediateFuture(true));
        when(client.getCollectionInfoAsync(COLLECTION))
                .thenReturn(Futures.immediateFuture(collectionInfo(properties.getDimension())));
        when(client.createPayloadIndexAsync(anyString(), anyString(), any(PayloadSchemaType.class),
                any(), any(), any(), any()))
                .thenReturn(Futures.immediateFailedFuture(new StatusRuntimeException(
                        Status.ALREADY_EXISTS.withDescription("Index already exists"))));
        QdrantCollectionManager manager = new QdrantCollectionManager(
                client, properties, mock(ScheduledExecutorService.class));

        // 已存在的索引是幂等 no-op：不得让启动失败
        assertThatCode(manager::ensure).doesNotThrowAnyException();
        verify(client, times(QdrantCollectionManager.PAYLOAD_INDEX_FIELDS.size()))
                .createPayloadIndexAsync(anyString(), anyString(),
                any(PayloadSchemaType.class), any(), any(), any(), any());
    }

    @Test
    void payloadIndexConnectionFailureSchedulesRetry() {
        QdrantClient client = mock(QdrantClient.class);
        ScheduledExecutorService scheduler = mock(ScheduledExecutorService.class);
        QdrantProperties properties = new QdrantProperties();
        when(client.collectionExistsAsync(COLLECTION)).thenReturn(Futures.immediateFuture(true));
        when(client.getCollectionInfoAsync(COLLECTION))
                .thenReturn(Futures.immediateFuture(collectionInfo(properties.getDimension())));
        when(client.createPayloadIndexAsync(anyString(), anyString(), any(PayloadSchemaType.class),
                any(), any(), any(), any()))
                .thenReturn(Futures.immediateFailedFuture(new ConnectException("connection refused")));
        QdrantCollectionManager manager = new QdrantCollectionManager(client, properties, scheduler);

        // 连接类失败沿用既有重试语义：不阻断启动，30s 后重试
        assertThatCode(manager::ensureAtStartup).doesNotThrowAnyException();

        verify(scheduler).schedule(any(Runnable.class),
                eq(QdrantCollectionManager.RETRY_INTERVAL_MS), eq(TimeUnit.MILLISECONDS));
    }

    @Test
    void ensureFailsFastWhenCollectionProbeTimesOut() {
        QdrantClient client = mock(QdrantClient.class);
        QdrantProperties properties = new QdrantProperties();
        properties.setInitTimeoutMs(1);
        // 永不完成的 future：get(timeout) 必须走 TimeoutException 分支，而不是无限等待
        com.google.common.util.concurrent.SettableFuture<Boolean> pending =
                com.google.common.util.concurrent.SettableFuture.create();
        when(client.collectionExistsAsync(COLLECTION)).thenReturn(pending);
        QdrantCollectionManager manager = new QdrantCollectionManager(
                client, properties, mock(ScheduledExecutorService.class));

        assertThatThrownBy(manager::ensure)
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("集合初始化失败");
        // 超时后必须取消底层 RPC：否则后台重试会与仍在途的调用重叠
        assertThat(pending).isCancelled();
    }

    @Test
    void ensureCancelsCollectionInfoFutureOnTimeout() {
        QdrantClient client = mock(QdrantClient.class);
        QdrantProperties properties = new QdrantProperties();
        properties.setInitTimeoutMs(1);
        when(client.collectionExistsAsync(COLLECTION)).thenReturn(Futures.immediateFuture(true));
        // 永不完成的维度读取 future：超时后必须取消（F-1-1，与其它 RPC 的 await 纪律一致）
        com.google.common.util.concurrent.SettableFuture<CollectionInfo> pending =
                com.google.common.util.concurrent.SettableFuture.create();
        when(client.getCollectionInfoAsync(COLLECTION)).thenReturn(pending);
        QdrantCollectionManager manager = new QdrantCollectionManager(
                client, properties, mock(ScheduledExecutorService.class));

        assertThatThrownBy(manager::ensure)
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("集合初始化失败");
        assertThat(pending).isCancelled();
    }

    @Test
    void knowledgeBaseProbeCancelsCountFutureOnTimeout() {
        QdrantClient client = mock(QdrantClient.class);
        QdrantProperties properties = new QdrantProperties();
        properties.setInitTimeoutMs(1);
        com.google.common.util.concurrent.SettableFuture<Long> pending =
                com.google.common.util.concurrent.SettableFuture.create();
        when(client.countAsync(COLLECTION)).thenReturn(pending);
        KnowledgeBaseProbe probe = new QdrantConfig().knowledgeBaseProbe(client, properties);

        // 探活超时按既有语义降级为“继续检索”（false），但底层 count RPC 必须取消（F-1-2）
        assertThat(probe.isEmpty()).isFalse();
        assertThat(pending).isCancelled();
    }

    @Test
    void ensurePropagatesInterruptAndKeepsFlag() {
        QdrantClient client = mock(QdrantClient.class);
        QdrantProperties properties = new QdrantProperties();
        when(client.collectionExistsAsync(COLLECTION))
                .thenReturn(com.google.common.util.concurrent.SettableFuture.create());
        QdrantCollectionManager manager = new QdrantCollectionManager(
                client, properties, mock(ScheduledExecutorService.class));

        Thread.currentThread().interrupt();
        try {
            // 中断是取消信号：必须保留中断标志并显式报告，不能当成普通超时吞掉
            assertThatThrownBy(manager::ensure)
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining("中断");
            assertThat(Thread.currentThread().isInterrupted()).isTrue();
        } finally {
            Thread.interrupted();
        }
    }

    @Test
    void invalidQdrantPropertiesFailOnBindingEvenWithoutClientBean() {
        // 校验由 CommonRagConfig 的校验器 Bean 在绑定后执行：不依赖 QdrantConfig 的 QdrantClient Bean 方法
        new ApplicationContextRunner()
                .withUserConfiguration(CommonRagConfig.class)
                .withPropertyValues("rag.qdrant.dimension=0")
                .run(context -> {
                    assertThat(context).hasFailed();
                    assertThat(context.getStartupFailure())
                            .hasRootCauseInstanceOf(IllegalStateException.class)
                            .hasStackTraceContaining("dimension");
                });
    }

    @Test
    void interruptedProbeFailureIsNotSwallowedAsUnavailable() {
        QdrantClient client = mock(QdrantClient.class);
        when(client.countAsync(COLLECTION)).thenAnswer(invocation -> {
            // 取消引起的 gRPC 失败可能表现为普通异常，但中断标志已置位
            Thread.currentThread().interrupt();
            throw new IllegalStateException("cancelled");
        });
        KnowledgeBaseProbe probe = new QdrantConfig()
                .knowledgeBaseProbe(client, new QdrantProperties());

        try {
            assertThatThrownBy(probe::isEmpty)
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining("中断");
            // 与 SQLite 探活一致：中断是取消信号，标志保留给上层
            assertThat(Thread.currentThread().isInterrupted()).isTrue();
        } finally {
            Thread.interrupted();
        }
    }
}
