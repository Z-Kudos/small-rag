package com.smallrag.ragmcp.rag.reindex;

import com.google.common.util.concurrent.Futures;
import com.smallrag.ragmcp.config.QdrantProperties;
import io.qdrant.client.QdrantClient;
import io.qdrant.client.grpc.Collections.CollectionOperationResponse;
import io.qdrant.client.grpc.Collections.VectorParams;
import io.qdrant.client.grpc.Common.PointId;
import io.qdrant.client.grpc.Points.PointStruct;
import io.qdrant.client.grpc.Points.RetrievedPoint;
import io.qdrant.client.grpc.Points.ScrollPoints;
import io.qdrant.client.grpc.Points.ScrollResponse;
import io.qdrant.client.grpc.Points.UpdateResult;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.json.JsonMapper;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * @author zjk
 */
class QdrantReindexStateBackendTest {

    private static final String COLLECTION = "small_rag_text_reindex_state";

    private final Map<String, PointStruct> points = new ConcurrentHashMap<>();
    private QdrantClient client;
    private QdrantReindexStateBackend backend;

    @BeforeEach
    void setUp() throws Exception {
        client = mock(QdrantClient.class);
        when(client.collectionExistsAsync(COLLECTION)).thenReturn(Futures.immediateFuture(false));
        when(client.createCollectionAsync(eq(COLLECTION), any(VectorParams.class)))
                .thenReturn(Futures.immediateFuture(CollectionOperationResponse.getDefaultInstance()));
        when(client.upsertAsync(eq(COLLECTION), anyList())).thenAnswer(invocation -> {
            List<PointStruct> batch = invocation.getArgument(1);
            batch.forEach(point -> points.put(point.getId().getUuid(), point));
            return Futures.immediateFuture(UpdateResult.getDefaultInstance());
        });
        when(client.deleteAsync(eq(COLLECTION), anyList())).thenAnswer(invocation -> {
            List<PointId> ids = invocation.getArgument(1);
            ids.forEach(id -> points.remove(id.getUuid()));
            return Futures.immediateFuture(UpdateResult.getDefaultInstance());
        });
        when(client.scrollAsync(any(ScrollPoints.class))).thenAnswer(invocation -> {
            List<RetrievedPoint> results = points.values().stream()
                    .filter(point -> "task".equals(
                            point.getPayloadMap().get("kind").getStringValue()))
                    .map(this::toRetrieved)
                    .toList();
            return Futures.immediateFuture(
                    ScrollResponse.newBuilder().addAllResult(results).build());
        });

        QdrantProperties properties = new QdrantProperties();
        properties.setCollectionName("small_rag_text");
        properties.setInitTimeoutMs(2_000);
        backend = new QdrantReindexStateBackend(JsonMapper.builder().build(), properties, client);
    }

    @Test
    void usesDedicatedStateCollection() {
        assertThat(backend.collection()).isEqualTo(COLLECTION);
        assertThat(backend.location()).isEqualTo("qdrant:" + COLLECTION);
    }

    @Test
    void roundTripsTaskThroughQdrant() {
        ReindexStateStore.PersistedTask task = new ReindexStateStore.PersistedTask(
                view("task-1"), true, Set.of("doc-1", "doc-2"));

        backend.save(task);
        assertThat(backend.loadAll()).containsExactly(task);

        backend.delete("task-1");
        assertThat(backend.loadAll()).isEmpty();
    }

    @Test
    void loadAllConsumesAllPagesAndPassesOffset() throws Exception {
        backend.save(new ReindexStateStore.PersistedTask(view("task-1"), false, Set.of()));
        backend.save(new ReindexStateStore.PersistedTask(view("task-2"), false, Set.of()));
        List<RetrievedPoint> all = points.values().stream().map(this::toRetrieved).toList();
        assertThat(all).hasSize(2);
        PointId pageOffset = PointId.newBuilder()
                .setUuid(java.util.UUID.randomUUID().toString()).build();
        when(client.scrollAsync(any(ScrollPoints.class))).thenAnswer(invocation -> {
            ScrollPoints request = invocation.getArgument(0);
            if (request.hasOffset() && request.getOffset().equals(pageOffset)) {
                return Futures.immediateFuture(
                        ScrollResponse.newBuilder().addResult(all.get(1)).build());
            }
            return Futures.immediateFuture(ScrollResponse.newBuilder()
                    .addResult(all.get(0))
                    .setNextPageOffset(pageOffset)
                    .build());
        });

        // 两页必须恰好覆盖两条任务：重复页或丢任务都会失败
        assertThat(backend.loadAll())
                .extracting(task -> task.view().taskId())
                .containsExactlyInAnyOrder("task-1", "task-2");
        org.mockito.ArgumentCaptor<ScrollPoints> requests =
                org.mockito.ArgumentCaptor.forClass(ScrollPoints.class);
        org.mockito.Mockito.verify(client, org.mockito.Mockito.times(2))
                .scrollAsync(requests.capture());
        assertThat(requests.getAllValues().get(1).getOffset()).isEqualTo(pageOffset);
    }

    @Test
    void loadAllStopsOnCyclicScrollOffsets() {
        PointId offsetA = PointId.newBuilder().setUuid(java.util.UUID.randomUUID().toString()).build();
        PointId offsetB = PointId.newBuilder().setUuid(java.util.UUID.randomUUID().toString()).build();
        when(client.scrollAsync(any(ScrollPoints.class))).thenAnswer(invocation -> {
            ScrollPoints request = invocation.getArgument(0);
            PointId offset = request.hasOffset() ? request.getOffset() : null;
            if (offset == null) {
                return Futures.immediateFuture(
                        ScrollResponse.newBuilder().setNextPageOffset(offsetA).build());
            }
            if (offset.equals(offsetA)) {
                return Futures.immediateFuture(
                        ScrollResponse.newBuilder().setNextPageOffset(offsetB).build());
            }
            // A → B → A：分页 helper 按已见 offset 中止，loadAll 不得永久循环
            return Futures.immediateFuture(
                    ScrollResponse.newBuilder().setNextPageOffset(offsetA).build());
        });

        org.junit.jupiter.api.Assertions.assertTimeoutPreemptively(java.time.Duration.ofSeconds(2),
                () -> assertThatThrownBy(backend::loadAll)
                        .isInstanceOf(IllegalStateException.class)
                        .hasMessageContaining("读取重建任务状态失败"));
    }

    @Test
    void reEnsuresCollectionAfterUpsertFailure() throws Exception {
        ReindexStateStore.PersistedTask task = new ReindexStateStore.PersistedTask(
                view("task-retry"), false, Set.of());
        when(client.upsertAsync(eq(COLLECTION), anyList()))
                .thenReturn(Futures.immediateFailedFuture(new IllegalStateException("upsert down")))
                .thenReturn(Futures.immediateFuture(UpdateResult.getDefaultInstance()));

        assertThatThrownBy(() -> backend.save(task)).isInstanceOf(IllegalStateException.class);
        // 失败使 collectionReady 失效：下一次调用必须重新 ensureCollection 再写
        backend.save(task);

        verify(client, times(2)).createCollectionAsync(eq(COLLECTION), any(VectorParams.class));
    }

    @Test
    void skipsCorruptedTaskPayload() {
        points.put("broken", PointStruct.newBuilder()
                .setId(io.qdrant.client.PointIdFactory.id(java.util.UUID.randomUUID()))
                .putPayload("kind", io.qdrant.client.grpc.JsonWithInt.Value.newBuilder()
                        .setStringValue("task").build())
                .putPayload("payload", io.qdrant.client.grpc.JsonWithInt.Value.newBuilder()
                        .setStringValue("{not-json").build())
                .build());

        assertThat(backend.loadAll()).isEmpty();
    }

    @Test
    void awaitCancelsTimedOutFuture() throws Exception {
        ReindexStateStore.PersistedTask task = new ReindexStateStore.PersistedTask(
                view("task-timeout"), false, Set.of());
        @SuppressWarnings("unchecked")
        com.google.common.util.concurrent.ListenableFuture<UpdateResult> inFlight =
                mock(com.google.common.util.concurrent.ListenableFuture.class);
        when(inFlight.get(anyLong(), any(java.util.concurrent.TimeUnit.class)))
                .thenThrow(new java.util.concurrent.TimeoutException("deadline"));
        when(client.upsertAsync(eq(COLLECTION), anyList())).thenReturn(inFlight);

        assertThatThrownBy(() -> backend.save(task))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("写入重建任务状态失败");

        // 超时后底层 gRPC future 必须被取消：否则旧快照可能在更新的快照之后落盘
        verify(inFlight).cancel(true);
    }

    @Test
    void loadAllRestoresInterruptFlag() throws Exception {
        QdrantClient client = mock(QdrantClient.class);
        when(client.collectionExistsAsync("small_rag_text_reindex_state"))
                .thenReturn(Futures.immediateFuture(true));
        var okInfo = io.qdrant.client.grpc.Collections.CollectionInfo.newBuilder()
                .setConfig(io.qdrant.client.grpc.Collections.CollectionConfig.newBuilder()
                        .setParams(io.qdrant.client.grpc.Collections.CollectionParams.newBuilder()
                                .setVectorsConfig(io.qdrant.client.grpc.Collections.VectorsConfig.newBuilder()
                                        .setParams(io.qdrant.client.grpc.Collections.VectorParams.newBuilder()
                                                .setSize(1)
                                                .setDistance(io.qdrant.client.grpc.Collections.Distance.Dot)
                                                .build())
                                        .build())
                                .build())
                        .build())
                .build();
        when(client.getCollectionInfoAsync("small_rag_text_reindex_state"))
                .thenReturn(Futures.immediateFuture(okInfo));
        com.google.common.util.concurrent.SettableFuture<ScrollResponse> inFlight =
                com.google.common.util.concurrent.SettableFuture.create();
        CountDownLatch scrollEntered = new CountDownLatch(1);
        when(client.scrollAsync(any(ScrollPoints.class))).thenAnswer(invocation -> {
            scrollEntered.countDown();
            return inFlight;
        });
        QdrantProperties properties = new QdrantProperties();
        properties.setCollectionName("small_rag_text");
        properties.setInitTimeoutMs(60_000);
        properties.setRequestTimeoutMs(60_000);
        QdrantReindexStateBackend slowBackend =
                new QdrantReindexStateBackend(JsonMapper.builder().build(), properties, client);

        java.util.concurrent.atomic.AtomicBoolean interruptedAfter = new java.util.concurrent.atomic.AtomicBoolean();
        Thread thread = new Thread(() -> {
            try {
                slowBackend.loadAll();
            } catch (RuntimeException expected) {
                interruptedAfter.set(Thread.currentThread().isInterrupted());
            }
        });
        thread.start();
        // 等请求真正进入在途状态再中断，而不是靠 300ms 墙钟猜测线程已启动
        assertThat(scrollEntered.await(5, TimeUnit.SECONDS)).isTrue();
        thread.interrupt();
        thread.join(5_000);

        assertThat(interruptedAfter.get()).isTrue();
        // 中断同样要取消在途请求，避免旧快照晚到覆盖
        assertThat(inFlight.isCancelled()).isTrue();
    }

    @Test
    void saveRejectsPreExistingStateCollectionWithWrongDimension() {
        QdrantClient client = mock(QdrantClient.class);
        when(client.collectionExistsAsync("small_rag_text_reindex_state"))
                .thenReturn(Futures.immediateFuture(true));
        var wrongParams = io.qdrant.client.grpc.Collections.CollectionInfo.newBuilder()
                .setConfig(io.qdrant.client.grpc.Collections.CollectionConfig.newBuilder()
                        .setParams(io.qdrant.client.grpc.Collections.CollectionParams.newBuilder()
                                .setVectorsConfig(io.qdrant.client.grpc.Collections.VectorsConfig.newBuilder()
                                        .setParams(io.qdrant.client.grpc.Collections.VectorParams.newBuilder()
                                                .setSize(8)
                                                .setDistance(io.qdrant.client.grpc.Collections.Distance.Dot)
                                                .build())
                                        .build())
                                .build())
                        .build())
                .build();
        when(client.getCollectionInfoAsync("small_rag_text_reindex_state"))
                .thenReturn(Futures.immediateFuture(wrongParams));
        QdrantProperties properties = new QdrantProperties();
        properties.setCollectionName("small_rag_text");
        QdrantReindexStateBackend strictBackend =
                new QdrantReindexStateBackend(JsonMapper.builder().build(), properties, client);

        org.assertj.core.api.Assertions.assertThatThrownBy(
                () -> strictBackend.save(new ReindexStateStore.PersistedTask(
                        view("task-1"), true, Set.of())))
                .isInstanceOf(IllegalStateException.class)
                .hasRootCauseInstanceOf(IllegalStateException.class)
                .hasStackTraceContaining("维度");
    }

    private RetrievedPoint toRetrieved(PointStruct point) {
        return RetrievedPoint.newBuilder()
                .setId(point.getId())
                .putAllPayload(point.getPayloadMap())
                .build();
    }

    private static ReindexTaskService.ReindexTaskView view(String taskId) {
        String now = Instant.now().toString();
        return new ReindexTaskService.ReindexTaskView(taskId, "reindex", "reindexing", 2, 1,
                1, 0, 50, "doc-1", now, false, false, now, null,
                false, null, false, null);
    }
}
