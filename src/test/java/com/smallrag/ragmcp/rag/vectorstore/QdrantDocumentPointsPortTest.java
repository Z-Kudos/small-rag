package com.smallrag.ragmcp.rag.vectorstore;

import com.smallrag.ragmcp.config.QdrantProperties;
import com.google.common.util.concurrent.Futures;
import com.google.common.util.concurrent.ListenableFuture;
import io.qdrant.client.PointIdFactory;
import io.qdrant.client.QdrantClient;
import io.qdrant.client.grpc.Common.Filter;
import io.qdrant.client.grpc.Common.PointId;
import io.qdrant.client.grpc.JsonWithInt.Value;
import io.qdrant.client.grpc.Points;
import io.qdrant.client.grpc.Points.RetrievedPoint;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/**
 * {@link QdrantDocumentPointsPort} 的单元测试：mock gRPC 客户端验证
 * 枚举、删除、取回父块与孤儿清理的行为。
 *
 * @author zjk
 */
class QdrantDocumentPointsPortTest {

    private static RetrievedPoint point(UUID id, String chunkType, String parentId) {
        RetrievedPoint.Builder point = RetrievedPoint.newBuilder()
                .setId(PointIdFactory.id(id))
                .putPayload("chunk_type", Value.newBuilder().setStringValue(chunkType).build());
        if (parentId != null) {
            point.putPayload("parent_id", Value.newBuilder().setStringValue(parentId).build());
        }
        return point.build();
    }

    @Test
    void cleanupDeletesOrphanParentsAndLegacyPoints() throws Exception {
        QdrantClient client = mock(QdrantClient.class);
        QdrantProperties properties = new QdrantProperties();
        when(client.deleteAsync(anyString(), any(Filter.class)))
                .thenReturn(Futures.immediateFuture(Points.UpdateResult.getDefaultInstance()));
        when(client.deleteAsync(anyString(), anyList()))
                .thenReturn(Futures.immediateFuture(Points.UpdateResult.getDefaultInstance()));
        // F-8-4：legacy 计数走 count RPC（exact=true），不得再全量 scroll 计数
        when(client.countAsync(anyString(), any(Filter.class), eq(true)))
                .thenReturn(Futures.immediateFuture(2L));
        UUID liveParent = UUID.randomUUID();
        UUID orphanParent = UUID.randomUUID();
        when(client.scrollAsync(any(Points.ScrollPoints.class))).thenAnswer(invocation -> {
            Points.ScrollPoints request = invocation.getArgument(0);
            boolean legacyQuery = request.hasFilter()
                    && !request.getFilter().getMustList().isEmpty()
                    && request.getFilter().getMust(0).hasIsEmpty();
            if (legacyQuery) {
                return Futures.immediateFuture(Points.ScrollResponse.newBuilder()
                        .addResult(point(UUID.randomUUID(), "", null))
                        .addResult(point(UUID.randomUUID(), "", null))
                        .build());
            }
            return Futures.immediateFuture(Points.ScrollResponse.newBuilder()
                    .addResult(point(liveParent, "parent", "doc-1#p0"))
                    .addResult(point(orphanParent, "parent", "doc-1#p1"))
                    // numeric point id：无法参与孤儿判定，必须跳过而不是以非契约异常中断清理
                    .addResult(RetrievedPoint.newBuilder()
                            .setId(PointId.newBuilder().setNum(5))
                            .putPayload("chunk_type", Value.newBuilder().setStringValue("parent").build())
                            .putPayload("parent_id", Value.newBuilder().setStringValue("doc-1#p2").build())
                            .build())
                    .addResult(point(UUID.randomUUID(), "child", "doc-1#p0"))
                    .addResult(point(UUID.randomUUID(), "chunk", null))
                    .build());
        });
        QdrantDocumentPointsPort port = new QdrantDocumentPointsPort(client, properties);

        CleanupResult result = port.cleanupOrphans();

        assertThat(result.parentPoints()).isEqualTo(2);
        assertThat(result.orphanParents()).isEqualTo(1);
        assertThat(result.legacyPoints()).isEqualTo(2);
        @SuppressWarnings({"unchecked", "rawtypes"})
        ArgumentCaptor<List<PointId>> deleted = ArgumentCaptor.forClass((Class) List.class);
        verify(client).deleteAsync(eq(properties.getCollectionName()), deleted.capture());
        assertThat(deleted.getValue())
                .extracting(PointId::getUuid)
                .containsExactly(orphanParent.toString());
        // legacy 过滤器方向：must IsEmpty(chunk_type) + mustNot IsEmpty(doc_id)，写反会误删
        ArgumentCaptor<Filter> legacy = ArgumentCaptor.forClass(Filter.class);
        verify(client).deleteAsync(eq(properties.getCollectionName()), legacy.capture());
        assertThat(legacy.getValue().getMustList()).singleElement()
                .satisfies(condition -> assertThat(condition.getIsEmpty().getKey())
                        .isEqualTo("chunk_type"));
        assertThat(legacy.getValue().getMustNotList()).singleElement()
                .satisfies(condition -> assertThat(condition.getIsEmpty().getKey())
                        .isEqualTo("doc_id"));
        // 计数 RPC 必须以同一 legacy 过滤器发出；scroll 只剩父块扫描一次
        verify(client).countAsync(eq(properties.getCollectionName()), eq(legacy.getValue()), eq(true));
        verify(client, times(1)).scrollAsync(any(Points.ScrollPoints.class));
    }

    @Test
    void findPointIdsShortCircuitsNullAndBlankDocId() {
        QdrantClient client = mock(QdrantClient.class);
        QdrantDocumentPointsPort port = new QdrantDocumentPointsPort(client, new QdrantProperties());

        // 端口契约：null / 空白 docId 返回空集且不查库
        assertThat(port.findPointIds(null)).contains(Set.of());
        assertThat(port.findPointIds("   ")).contains(Set.of());

        verifyNoInteractions(client);
    }

    @Test
    void findPointIdsReturnsEmptyOnScrollFailure() {
        QdrantClient client = mock(QdrantClient.class);
        QdrantProperties properties = new QdrantProperties();
        when(client.scrollAsync(any(Points.ScrollPoints.class)))
                .thenReturn(Futures.immediateFailedFuture(new IllegalStateException("scroll down")));
        QdrantDocumentPointsPort port = new QdrantDocumentPointsPort(client, properties);

        Optional<Set<String>> result = port.findPointIds("doc-1");

        assertThat(result).isEmpty();
    }

    @Test
    void findPointIdsCancelsScrollFutureOnTimeout() {
        QdrantClient client = mock(QdrantClient.class);
        QdrantProperties properties = new QdrantProperties();
        properties.setRequestTimeoutMs(1);
        com.google.common.util.concurrent.SettableFuture<Points.ScrollResponse> pending =
                com.google.common.util.concurrent.SettableFuture.create();
        when(client.scrollAsync(any(Points.ScrollPoints.class))).thenReturn(pending);
        QdrantDocumentPointsPort port = new QdrantDocumentPointsPort(client, properties);

        assertThat(port.findPointIds("doc-1")).isEmpty();
        // Future.get 超时不会取消底层 gRPC 调用：必须显式取消，避免在途请求与重试重叠
        assertThat(pending).isCancelled();
    }

    @Test
    void findPointIdsExtractsPointIds() throws Exception {
        QdrantClient client = mock(QdrantClient.class);
        QdrantProperties properties = new QdrantProperties();
        UUID pointId = UUID.randomUUID();
        when(client.scrollAsync(any(Points.ScrollPoints.class)))
                .thenReturn(Futures.immediateFuture(Points.ScrollResponse.newBuilder()
                        .addResult(RetrievedPoint.newBuilder()
                                .setId(PointIdFactory.id(pointId))
                                .build())
                        .build()));
        QdrantDocumentPointsPort port = new QdrantDocumentPointsPort(client, properties);

        Optional<Set<String>> result = port.findPointIds("doc-1");

        assertThat(result).contains(Set.of(pointId.toString()));
    }

    @Test
    void findPointIdsFallsBackWhenPointIdIsNumeric() {
        QdrantClient client = mock(QdrantClient.class);
        QdrantProperties properties = new QdrantProperties();
        when(client.scrollAsync(any(Points.ScrollPoints.class)))
                .thenReturn(Futures.immediateFuture(Points.ScrollResponse.newBuilder()
                        .addResult(RetrievedPoint.newBuilder()
                                .setId(PointId.newBuilder().setNum(42))
                                .build())
                        .build()));
        QdrantDocumentPointsPort port = new QdrantDocumentPointsPort(client, properties);

        Optional<Set<String>> result = port.findPointIds("doc-1");

        // numeric point id 的 getUuid() 是空串：返回截断集会驱动 deletePoints 抛 IllegalArgumentException，
        // 必须整体回退为先删后写（按 doc_id 过滤器能删掉 numeric 点）
        assertThat(result).isEmpty();
    }

    @Test
    void fetchParentsSkipsNumericPointIds() {
        QdrantClient client = mock(QdrantClient.class);
        QdrantProperties properties = new QdrantProperties();
        UUID parentPointId = PointIds.parentPointUuid("doc-1#p0");
        when(client.retrieveAsync(anyString(), anyList(), eq(true), eq(true), isNull()))
                .thenReturn(Futures.immediateFuture(List.of(
                        RetrievedPoint.newBuilder()
                                .setId(PointId.newBuilder().setNum(7))
                                .putPayload("content", Value.newBuilder().setStringValue("数值 id 父块").build())
                                .build(),
                        RetrievedPoint.newBuilder()
                                .setId(PointIdFactory.id(parentPointId))
                                .putPayload("content", Value.newBuilder().setStringValue("正常父块").build())
                                .build())));
        QdrantDocumentPointsPort port = new QdrantDocumentPointsPort(client, properties);

        Map<String, ParentPoint> result = port.fetchParents(Set.of("doc-1#p0"));

        // numeric id 无法映射回 parent_id，跳过而不是产生 null key / 空 pointId
        assertThat(result).containsOnlyKeys("doc-1#p0");
        assertThat(result.get("doc-1#p0").pointId()).isEqualTo(parentPointId.toString());
        assertThat(result.get("doc-1#p0").vector()).isNull();
    }

    @Test
    void fetchParentsExtractsDenseVectorForMmr() {
        QdrantClient client = mock(QdrantClient.class);
        QdrantProperties properties = new QdrantProperties();
        UUID parentPointId = PointIds.parentPointUuid("doc-1#p0");
        when(client.retrieveAsync(anyString(), anyList(), eq(true), eq(true), isNull()))
                .thenReturn(Futures.immediateFuture(List.of(RetrievedPoint.newBuilder()
                        .setId(PointIdFactory.id(parentPointId))
                        .putPayload("content", Value.newBuilder().setStringValue("父块").build())
                        .setVectors(Points.VectorsOutput.newBuilder()
                                .setVector(Points.VectorOutput.newBuilder()
                                        .setDense(Points.DenseVector.newBuilder()
                                                .addData(0.25f).addData(-1.5f))))
                        .build())));
        QdrantDocumentPointsPort port = new QdrantDocumentPointsPort(client, properties);

        Map<String, ParentPoint> result = port.fetchParents(Set.of("doc-1#p0"));

        assertThat(result.get("doc-1#p0").vector()).containsExactly(0.25f, -1.5f);
    }

    @Test
    void fetchParentsFallsBackToLegacyVectorDataAndRejectsEmpty() {
        QdrantClient client = mock(QdrantClient.class);
        QdrantProperties properties = new QdrantProperties();
        UUID withLegacy = PointIds.parentPointUuid("doc-1#p0");
        UUID empty = PointIds.parentPointUuid("doc-1#p1");
        when(client.retrieveAsync(anyString(), anyList(), eq(true), eq(true), isNull()))
                .thenReturn(Futures.immediateFuture(List.of(
                        RetrievedPoint.newBuilder()
                                .setId(PointIdFactory.id(withLegacy))
                                .putPayload("content", Value.newBuilder().setStringValue("旧向量格式").build())
                                .setVectors(Points.VectorsOutput.newBuilder()
                                        .setVector(Points.VectorOutput.newBuilder()
                                                .addData(1f).addData(2f)))
                                .build(),
                        RetrievedPoint.newBuilder()
                                .setId(PointIdFactory.id(empty))
                                .putPayload("content", Value.newBuilder().setStringValue("空向量").build())
                                .setVectors(Points.VectorsOutput.newBuilder()
                                        .setVector(Points.VectorOutput.newBuilder()))
                                .build())));
        QdrantDocumentPointsPort port = new QdrantDocumentPointsPort(client, properties);

        Map<String, ParentPoint> result = port.fetchParents(Set.of("doc-1#p0", "doc-1#p1"));

        // 非 dense（旧 unnamed vector）走 getDataList；空数据返回 null 让 MMR 退化而不是空数组
        assertThat(result.get("doc-1#p0").vector()).containsExactly(1f, 2f);
        assertThat(result.get("doc-1#p1").vector()).isNull();
    }

    @Test
    void fetchParentsReturnsEmptyMapOnFailure() {
        QdrantClient client = mock(QdrantClient.class);
        QdrantProperties properties = new QdrantProperties();
        when(client.retrieveAsync(anyString(), anyList(), eq(true), eq(true), isNull()))
                .thenReturn(Futures.immediateFailedFuture(new IllegalStateException("qdrant down")));
        QdrantDocumentPointsPort port = new QdrantDocumentPointsPort(client, properties);

        assertThat(port.fetchParents(Set.of("doc-1#p0"))).isEmpty();
    }

    @Test
    void fetchParentsBuildsMapByParentId() {
        QdrantClient client = mock(QdrantClient.class);
        QdrantProperties properties = new QdrantProperties();
        UUID parentPointId = PointIds.parentPointUuid("doc-1#p0");
        RetrievedPoint retrieved = RetrievedPoint.newBuilder()
                .setId(PointIdFactory.id(parentPointId))
                .putPayload("content", Value.newBuilder().setStringValue("父块正文").build())
                .build();
        when(client.retrieveAsync(anyString(), anyList(), eq(true), eq(true), isNull()))
                .thenReturn(Futures.immediateFuture(List.of(retrieved)));
        QdrantDocumentPointsPort port = new QdrantDocumentPointsPort(client, properties);

        Map<String, ParentPoint> result = port.fetchParents(Set.of("doc-1#p0"));

        assertThat(result).containsKey("doc-1#p0");
        assertThat(result.get("doc-1#p0").text()).isEqualTo("父块正文");
    }

    @Test
    void fetchParentsBatchesRequestsAtPortBatchSize() throws Exception {
        QdrantClient client = mock(QdrantClient.class);
        QdrantProperties properties = new QdrantProperties();
        when(client.retrieveAsync(anyString(), anyList(), eq(true), eq(true), isNull()))
                .thenReturn(Futures.immediateFuture(List.of()));
        QdrantDocumentPointsPort port = new QdrantDocumentPointsPort(client, properties);
        Set<String> parentIds = new java.util.LinkedHashSet<>();
        for (int i = 0; i < 501; i++) {
            parentIds.add("doc-1#p" + i);
        }

        assertThat(port.fetchParents(parentIds)).isEmpty();

        @SuppressWarnings({"unchecked", "rawtypes"})
        ArgumentCaptor<List<PointId>> batches = ArgumentCaptor.forClass((Class) List.class);
        verify(client, times(2)).retrieveAsync(
                eq(properties.getCollectionName()), batches.capture(), eq(true), eq(true), isNull());
        // 501 个父块按端口批量上限 500 分两批，不得一次请求全部
        assertThat(batches.getAllValues()).extracting(List::size).containsExactly(500, 1);
    }

    @Test
    void findPointIdsConsumesAllPagesAndPassesOffset() throws Exception {
        QdrantClient client = mock(QdrantClient.class);
        QdrantProperties properties = new QdrantProperties();
        UUID first = UUID.randomUUID();
        UUID second = UUID.randomUUID();
        PointId pageOffset = PointIdFactory.id(first);
        when(client.scrollAsync(any(Points.ScrollPoints.class))).thenAnswer(invocation -> {
            Points.ScrollPoints request = invocation.getArgument(0);
            if (request.hasOffset() && request.getOffset().equals(pageOffset)) {
                return Futures.immediateFuture(Points.ScrollResponse.newBuilder()
                        .addResult(RetrievedPoint.newBuilder().setId(PointIdFactory.id(second)).build())
                        .build());
            }
            return Futures.immediateFuture(Points.ScrollResponse.newBuilder()
                    .addResult(RetrievedPoint.newBuilder().setId(PointIdFactory.id(first)).build())
                    .setNextPageOffset(pageOffset)
                    .build());
        });
        QdrantDocumentPointsPort port = new QdrantDocumentPointsPort(client, properties);

        Optional<Set<String>> result = port.findPointIds("doc-1");

        assertThat(result).contains(Set.of(first.toString(), second.toString()));
        ArgumentCaptor<Points.ScrollPoints> requests =
                ArgumentCaptor.forClass(Points.ScrollPoints.class);
        verify(client, times(2)).scrollAsync(requests.capture());
        assertThat(requests.getAllValues().get(1).getOffset()).isEqualTo(pageOffset);
    }

    @Test
    void deletePointsGuardsNullEmptyAndInvalidIds() {
        QdrantClient client = mock(QdrantClient.class);
        QdrantDocumentPointsPort port = new QdrantDocumentPointsPort(client, new QdrantProperties());

        assertThatCode(() -> port.deletePoints(null))
                .doesNotThrowAnyException();
        assertThatCode(() -> port.deletePoints(Set.of()))
                .doesNotThrowAnyException();
        // 契约：非法元素是调用方错误（IllegalArgumentException），与 SQLite 实现一致
        assertThatThrownBy(() -> port.deletePoints(Set.of("not-a-uuid")))
                .isInstanceOf(IllegalArgumentException.class);
        // JDK 宽松解析会接受 "1-1-1-1-1"：非规范形式同样必须拒绝
        assertThatThrownBy(() -> port.deletePoints(Set.of("1-1-1-1-1")))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void findPointIdsStopsOnRepeatedScrollOffset() {
        QdrantClient client = mock(QdrantClient.class);
        QdrantProperties properties = new QdrantProperties();
        UUID pointId = UUID.randomUUID();
        when(client.scrollAsync(any(Points.ScrollPoints.class)))
                .thenReturn(Futures.immediateFuture(Points.ScrollResponse.newBuilder()
                        .addResult(RetrievedPoint.newBuilder()
                                .setId(PointIdFactory.id(pointId))
                                .build())
                        .setNextPageOffset(PointIdFactory.id(pointId))
                        .build()));
        QdrantDocumentPointsPort port = new QdrantDocumentPointsPort(client, properties);

        Optional<Set<String>> result = assertTimeoutPreemptively(
                java.time.Duration.ofSeconds(5), () -> port.findPointIds("doc-1"));

        // 重复 offset 中止枚举并回退空集（先删后写），不得在截断集上继续
        assertThat(result).isEmpty();
    }

    @Test
    void interruptIsRestored() throws Exception {
        QdrantClient client = mock(QdrantClient.class);
        QdrantProperties properties = new QdrantProperties();
        @SuppressWarnings("unchecked")
        ListenableFuture<Points.UpdateResult> future = mock(ListenableFuture.class);
        when(future.get(anyLong(), any(TimeUnit.class)))
                .thenThrow(new InterruptedException("cancelled"));
        when(client.deleteAsync(anyString(), anyList())).thenReturn(future);
        QdrantDocumentPointsPort port = new QdrantDocumentPointsPort(client, properties);

        try {
            // 中断必须恢复标志并包装抛出，不能被当作普通删除失败吞掉
            assertThatThrownBy(
                            () -> port.deletePoints(Set.of(UUID.randomUUID().toString())))
                    .isInstanceOf(IllegalStateException.class);
            assertThat(Thread.currentThread().isInterrupted()).isTrue();
        } finally {
            Thread.interrupted();
        }
    }

    @Test
    void findPointIdsStopsOnCyclicScrollOffsets() {
        QdrantClient client = mock(QdrantClient.class);
        QdrantProperties properties = new QdrantProperties();
        PointId offsetA = PointIdFactory.id(UUID.randomUUID());
        PointId offsetB = PointIdFactory.id(UUID.randomUUID());
        when(client.scrollAsync(any(Points.ScrollPoints.class))).thenAnswer(invocation -> {
            Points.ScrollPoints request = invocation.getArgument(0);
            PointId offset = request.hasOffset() ? request.getOffset() : null;
            if (offset == null) {
                return Futures.immediateFuture(Points.ScrollResponse.newBuilder()
                        .setNextPageOffset(offsetA).build());
            }
            if (offset.equals(offsetA)) {
                return Futures.immediateFuture(Points.ScrollResponse.newBuilder()
                        .setNextPageOffset(offsetB).build());
            }
            // A → B → A：每页都成功，只比较“下一页 == 本页”时永远不会终止
            return Futures.immediateFuture(Points.ScrollResponse.newBuilder()
                    .setNextPageOffset(offsetA).build());
        });
        QdrantDocumentPointsPort port = new QdrantDocumentPointsPort(client, properties);

        Optional<Set<String>> result = assertTimeoutPreemptively(
                java.time.Duration.ofSeconds(5), () -> port.findPointIds("doc-1"));

        assertThat(result).isEmpty();
    }

    @Test
    void cleanupDeletesOrphanParentsInBatches() throws Exception {
        QdrantClient client = mock(QdrantClient.class);
        QdrantProperties properties = new QdrantProperties();
        when(client.deleteAsync(anyString(), any(Filter.class)))
                .thenReturn(Futures.immediateFuture(Points.UpdateResult.getDefaultInstance()));
        when(client.deleteAsync(anyString(), anyList()))
                .thenReturn(Futures.immediateFuture(Points.UpdateResult.getDefaultInstance()));
        when(client.countAsync(anyString(), any(Filter.class), eq(true)))
                .thenReturn(Futures.immediateFuture(0L));
        when(client.scrollAsync(any(Points.ScrollPoints.class))).thenAnswer(invocation -> {
            Points.ScrollPoints request = invocation.getArgument(0);
            boolean legacyQuery = request.hasFilter()
                    && !request.getFilter().getMustList().isEmpty()
                    && request.getFilter().getMust(0).hasIsEmpty();
            Points.ScrollResponse.Builder response = Points.ScrollResponse.newBuilder();
            if (!legacyQuery) {
                for (int i = 0; i < 501; i++) {
                    response.addResult(point(UUID.randomUUID(), "parent", "doc-1#p" + i));
                }
            }
            return Futures.immediateFuture(response.build());
        });
        QdrantDocumentPointsPort port = new QdrantDocumentPointsPort(client, properties);

        CleanupResult result = port.cleanupOrphans();

        assertThat(result.orphanParents()).isEqualTo(501);
        @SuppressWarnings({"unchecked", "rawtypes"})
        ArgumentCaptor<List<PointId>> batches = ArgumentCaptor.forClass((Class) List.class);
        // 与 deletePoints / fetchParents 相同：单条 gRPC 消息最多 500 个 id
        verify(client, times(2))
                .deleteAsync(eq(properties.getCollectionName()), batches.capture());
        assertThat(batches.getAllValues()).extracting(List::size).containsExactly(500, 1);
    }

    @Test
    void cleanupOrphansAbortsOnRepeatedScrollOffset() {
        QdrantClient client = mock(QdrantClient.class);
        QdrantProperties properties = new QdrantProperties();
        when(client.deleteAsync(anyString(), any(Filter.class)))
                .thenReturn(Futures.immediateFuture(Points.UpdateResult.getDefaultInstance()));
        when(client.countAsync(anyString(), any(Filter.class), eq(true)))
                .thenReturn(Futures.immediateFuture(0L));
        UUID pointId = UUID.randomUUID();
        when(client.scrollAsync(any(Points.ScrollPoints.class)))
                .thenReturn(Futures.immediateFuture(Points.ScrollResponse.newBuilder()
                        .addResult(point(pointId, "parent", "doc-1#p0"))
                        .setNextPageOffset(PointIdFactory.id(pointId))
                        .build()));
        QdrantDocumentPointsPort port = new QdrantDocumentPointsPort(client, properties);

        // 截断扫描不得驱动删除判定（防误删存活父块）：重复 offset 直接中止清理
        assertThatThrownBy(port::cleanupOrphans)
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("中止孤儿清理");
    }
}
