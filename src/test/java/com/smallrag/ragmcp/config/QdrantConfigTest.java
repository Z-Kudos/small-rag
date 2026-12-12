package com.smallrag.ragmcp.config;

import com.google.common.util.concurrent.Futures;
import io.grpc.Status;
import io.grpc.StatusRuntimeException;
import io.qdrant.client.QdrantClient;
import io.qdrant.client.grpc.Collections.CollectionConfig;
import io.qdrant.client.grpc.Collections.CollectionInfo;
import io.qdrant.client.grpc.Collections.CollectionParams;
import io.qdrant.client.grpc.Collections.Distance;
import io.qdrant.client.grpc.Collections.PayloadSchemaType;
import io.qdrant.client.grpc.Collections.VectorParams;
import io.qdrant.client.grpc.Collections.VectorsConfig;
import io.qdrant.client.grpc.Points;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.beans.factory.SmartInitializingSingleton;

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
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * @author zjk
 */
class QdrantConfigTest {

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

    @Test
    void existingCollectionWithUnreadableDimensionFailsFast() {
        QdrantClient client = mock(QdrantClient.class);
        when(client.collectionExistsAsync("small_rag_text"))
                .thenReturn(Futures.immediateFuture(true));
        when(client.getCollectionInfoAsync("small_rag_text"))
                .thenReturn(Futures.immediateFuture(CollectionInfo.newBuilder().build()));

        QdrantProperties properties = new QdrantProperties();
        SmartInitializingSingleton initializer =
                new QdrantConfig().qdrantCollectionInitializer(client, properties);

        // 集合已存在但维度不可读时不得静默放行（fail-fast 旁路）
        assertThatThrownBy(initializer::afterSingletonsInstantiated)
                .hasMessageContaining("维度")
                .hasMessageContaining("EMBEDDING_DIMENSION")
                .hasMessageContaining("EMBEDDING_MODEL");
    }

    @Test
    void existingCollectionWithMismatchedDimensionFailsFast() {
        QdrantClient client = mock(QdrantClient.class);
        QdrantProperties properties = new QdrantProperties();
        when(client.collectionExistsAsync("small_rag_text")).thenReturn(Futures.immediateFuture(true));
        when(client.getCollectionInfoAsync("small_rag_text"))
                .thenReturn(Futures.immediateFuture(collectionInfo(properties.getDimension() + 1L)));

        SmartInitializingSingleton initializer =
                new QdrantConfig().qdrantCollectionInitializer(client, properties);

        // 真正的维度不一致分支：异常类型与两个维度值都必须可区分
        assertThatThrownBy(initializer::afterSingletonsInstantiated)
                .isInstanceOf(QdrantCollectionManager.DimensionMismatchException.class)
                .hasMessageContaining("集合维度=" + (properties.getDimension() + 1))
                .hasMessageContaining("rag.qdrant.dimension=" + properties.getDimension());
    }

    @Test
    void invalidNumericPropertiesFailFastBeforeConnecting() {
        QdrantProperties properties = new QdrantProperties();
        properties.setDimension(0);
        assertThatThrownBy(() -> new QdrantConfig().qdrantClient(properties))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("dimension");

        QdrantProperties badPort = new QdrantProperties();
        badPort.setPort(70_000);
        assertThatThrownBy(() -> new QdrantConfig().qdrantClient(badPort))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("port");
    }

    @Test
    void initializerRetriesAfterConnectionFailure() {
        QdrantClient client = mock(QdrantClient.class);
        ScheduledExecutorService scheduler = mock(ScheduledExecutorService.class);
        QdrantProperties properties = new QdrantProperties();
        when(client.collectionExistsAsync("small_rag_text"))
                .thenReturn(Futures.immediateFailedFuture(
                        new IllegalStateException("connection refused")))
                .thenReturn(Futures.immediateFuture(true));
        when(client.getCollectionInfoAsync("small_rag_text"))
                .thenReturn(Futures.immediateFuture(collectionInfo(properties.getDimension())));
        when(client.createPayloadIndexAsync(anyString(), anyString(), any(PayloadSchemaType.class),
                any(), any(), any(), any()))
                .thenReturn(Futures.immediateFuture(Points.UpdateResult.getDefaultInstance()));

        QdrantCollectionManager manager =
                new QdrantCollectionManager(client, properties, scheduler);

        // 连接类失败不得抛到主线程（不阻断启动）
        assertThatCode(manager::ensureAtStartup).doesNotThrowAnyException();

        ArgumentCaptor<Runnable> retry = ArgumentCaptor.forClass(Runnable.class);
        verify(scheduler).schedule(retry.capture(),
                eq(QdrantCollectionManager.RETRY_INTERVAL_MS), eq(TimeUnit.MILLISECONDS));
        retry.getValue().run();

        verify(client, times(2)).collectionExistsAsync("small_rag_text");
        // 第二次成功后不再调度重试
        verify(scheduler, times(1)).schedule(any(Runnable.class), anyLong(), any(TimeUnit.class));
    }

    @Test
    void dimensionMismatchOnRetryStopsRetrying() {
        QdrantClient client = mock(QdrantClient.class);
        ScheduledExecutorService scheduler = mock(ScheduledExecutorService.class);
        QdrantProperties properties = new QdrantProperties();
        when(client.collectionExistsAsync("small_rag_text"))
                .thenReturn(Futures.immediateFailedFuture(
                        new IllegalStateException("connection refused")))
                .thenReturn(Futures.immediateFuture(true));
        when(client.getCollectionInfoAsync("small_rag_text"))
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
    void payloadIndexesCreatedOnceAcrossEnsureCalls() {
        QdrantClient client = mock(QdrantClient.class);
        QdrantProperties properties = new QdrantProperties();
        when(client.collectionExistsAsync("small_rag_text")).thenReturn(Futures.immediateFuture(true));
        when(client.getCollectionInfoAsync("small_rag_text"))
                .thenReturn(Futures.immediateFuture(collectionInfo(properties.getDimension())));
        when(client.createPayloadIndexAsync(anyString(), anyString(), any(PayloadSchemaType.class),
                any(), any(), any(), any()))
                .thenReturn(Futures.immediateFuture(Points.UpdateResult.getDefaultInstance()));
        QdrantCollectionManager manager = new QdrantCollectionManager(
                client, properties, mock(ScheduledExecutorService.class));

        manager.ensure();
        manager.ensure();

        // 两次 ensure 只建一次：过滤字段用 keyword 索引
        ArgumentCaptor<String> fields = ArgumentCaptor.forClass(String.class);
        ArgumentCaptor<PayloadSchemaType> types = ArgumentCaptor.forClass(PayloadSchemaType.class);
        verify(client, times(3)).createPayloadIndexAsync(eq("small_rag_text"), fields.capture(),
                types.capture(), any(), any(), any(), any());
        assertThat(fields.getAllValues()).containsExactly("doc_id", "parent_id", "heading_path");
        assertThat(types.getAllValues()).containsOnly(PayloadSchemaType.Keyword);
    }

    @Test
    void existingPayloadIndexIsTolerated() {
        QdrantClient client = mock(QdrantClient.class);
        QdrantProperties properties = new QdrantProperties();
        when(client.collectionExistsAsync("small_rag_text")).thenReturn(Futures.immediateFuture(true));
        when(client.getCollectionInfoAsync("small_rag_text"))
                .thenReturn(Futures.immediateFuture(collectionInfo(properties.getDimension())));
        when(client.createPayloadIndexAsync(anyString(), anyString(), any(PayloadSchemaType.class),
                any(), any(), any(), any()))
                .thenReturn(Futures.immediateFailedFuture(new StatusRuntimeException(
                        Status.ALREADY_EXISTS.withDescription("Index already exists"))));
        QdrantCollectionManager manager = new QdrantCollectionManager(
                client, properties, mock(ScheduledExecutorService.class));

        // 已存在的索引是幂等 no-op：不得让启动失败
        assertThatCode(manager::ensure).doesNotThrowAnyException();
        verify(client, times(3)).createPayloadIndexAsync(anyString(), anyString(),
                any(PayloadSchemaType.class), any(), any(), any(), any());
    }

    @Test
    void payloadIndexConnectionFailureSchedulesRetry() {
        QdrantClient client = mock(QdrantClient.class);
        ScheduledExecutorService scheduler = mock(ScheduledExecutorService.class);
        QdrantProperties properties = new QdrantProperties();
        when(client.collectionExistsAsync("small_rag_text")).thenReturn(Futures.immediateFuture(true));
        when(client.getCollectionInfoAsync("small_rag_text"))
                .thenReturn(Futures.immediateFuture(collectionInfo(properties.getDimension())));
        when(client.createPayloadIndexAsync(anyString(), anyString(), any(PayloadSchemaType.class),
                any(), any(), any(), any()))
                .thenReturn(Futures.immediateFailedFuture(new IllegalStateException("connection refused")));
        QdrantCollectionManager manager = new QdrantCollectionManager(client, properties, scheduler);

        // 连接类失败沿用既有重试语义：不阻断启动，30s 后重试
        assertThatCode(manager::ensureAtStartup).doesNotThrowAnyException();

        verify(scheduler).schedule(any(Runnable.class),
                eq(QdrantCollectionManager.RETRY_INTERVAL_MS), eq(TimeUnit.MILLISECONDS));
    }
}
