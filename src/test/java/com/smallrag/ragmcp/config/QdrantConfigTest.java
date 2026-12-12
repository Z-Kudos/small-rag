package com.smallrag.ragmcp.config;

import com.google.common.util.concurrent.Futures;
import io.qdrant.client.QdrantClient;
import io.qdrant.client.grpc.Collections.CollectionConfig;
import io.qdrant.client.grpc.Collections.CollectionInfo;
import io.qdrant.client.grpc.Collections.CollectionParams;
import io.qdrant.client.grpc.Collections.Distance;
import io.qdrant.client.grpc.Collections.VectorParams;
import io.qdrant.client.grpc.Collections.VectorsConfig;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.beans.factory.SmartInitializingSingleton;

import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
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
}
