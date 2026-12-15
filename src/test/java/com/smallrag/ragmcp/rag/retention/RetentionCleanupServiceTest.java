package com.smallrag.ragmcp.rag.retention;

import com.smallrag.ragmcp.config.RagProperties;
import com.smallrag.ragmcp.rag.IndexActivityGuard;
import com.smallrag.ragmcp.rag.archive.ArchivedDocumentSummary;
import com.smallrag.ragmcp.rag.archive.DocumentArchive;
import com.smallrag.ragmcp.rag.sources.SourceSyncService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.ai.vectorstore.VectorStore;
import org.springframework.ai.vectorstore.filter.Filter;

import java.lang.reflect.Method;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class RetentionCleanupServiceTest {

    private RagProperties properties;
    private VectorStore vectorStore;
    private DocumentArchive archive;
    private SourceSyncService sourceSyncService;
    private IndexActivityGuard activity;
    private RetentionCleanupService service;

    @BeforeEach
    void setUp() {
        properties = new RagProperties();
        properties.getRetention().setEnabled(true);
        properties.getRetention().setTtlSeconds(3600);
        properties.getRetention().setMaxDocumentsPerRun(0);
        vectorStore = mock(VectorStore.class);
        archive = mock(DocumentArchive.class);
        when(archive.delete(org.mockito.ArgumentMatchers.anyString())).thenReturn(true);
        sourceSyncService = mock(SourceSyncService.class);
        activity = new IndexActivityGuard();
        service = new RetentionCleanupService(properties, vectorStore, archive, sourceSyncService, activity);
    }

    private ArchivedDocumentSummary summary(String id, Instant updatedAt) {
        return new ArchivedDocumentSummary(id, Map.of(), null, updatedAt.toString(), 10);
    }

    private ArchivedDocumentSummary markedSummary(String id, Instant updatedAt, Instant markedAt) {
        return new ArchivedDocumentSummary(id,
                Map.of(RetentionCleanupService.VECTORS_DELETED_MARKER, markedAt.toString()),
                null, updatedAt.toString(), 10);
    }

    @Test
    void dryRunOnlyCountsExpiredDocuments() {
        when(archive.listSummaries()).thenReturn(List.of(
                summary("expired", Instant.now().minus(2, ChronoUnit.HOURS)),
                summary("fresh", Instant.now())));

        RetentionCleanupService.CleanupReport report = service.cleanup(true, null);

        assertThat(report.scanned()).isEqualTo(2);
        assertThat(report.expired()).isEqualTo(1);
        assertThat(report.deleted()).isZero();
        assertThat(report.dryRun()).isTrue();
        verify(vectorStore, never()).delete(any(Filter.Expression.class));
        verify(archive, never()).delete(any());
    }

    @Test
    void dryRunDoesNotOverwriteLastRealCleanupReport() {
        when(archive.listSummaries())
                .thenReturn(List.of(summary("expired", Instant.now().minus(2, ChronoUnit.HOURS))));
        service.cleanup(false, null);

        // 预演不持锁、可与真实清理并发：状态里的 lastRun 必须仍是真实结果
        service.cleanup(true, null);

        RetentionCleanupService.CleanupReport last =
                (RetentionCleanupService.CleanupReport) service.status().get("lastRun");
        assertThat(last.dryRun()).isFalse();
        assertThat(last.deleted()).isEqualTo(1);
    }

    @Test
    void actualCleanupDeletesVectorsArchiveAndSourceState() {
        when(archive.listSummaries())
                .thenReturn(List.of(summary("expired", Instant.now().minus(2, ChronoUnit.HOURS))));

        RetentionCleanupService.CleanupReport report = service.cleanup(false, null);

        assertThat(report.expired()).isEqualTo(1);
        assertThat(report.deleted()).isEqualTo(1);
        assertThat(report.failed()).isZero();

        ArgumentCaptor<Filter.Expression> filter = ArgumentCaptor.forClass(Filter.Expression.class);
        verify(vectorStore).delete(filter.capture());
        // 删除范围必须精确到该文档：误用其它 key / 值会删错数据
        assertThat(filter.getValue().type()).isEqualTo(Filter.ExpressionType.EQ);
        assertThat(((Filter.Key) filter.getValue().left()).key()).isEqualTo("doc_id");
        assertThat(((Filter.Value) filter.getValue().right()).value()).isEqualTo("expired");
        verify(archive).delete("expired");
        verify(sourceSyncService).removeFromState("expired");
        assertThat(activity.owner()).isEmpty();
    }

    @Test
    void dryRunReportNeverOverwritesRealReportWhenRacing() throws Exception {
        Method recordReport = RetentionCleanupService.class.getDeclaredMethod(
                "recordReport", RetentionCleanupService.CleanupReport.class);
        recordReport.setAccessible(true);
        RetentionCleanupService.CleanupReport real =
                new RetentionCleanupService.CleanupReport(null, 0, 0, 3, 0, false, false, "real");
        RetentionCleanupService.CleanupReport dry =
                new RetentionCleanupService.CleanupReport(null, 0, 0, 0, 0, true, false, "dry");
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            for (int round = 0; round < 300; round++) {
                // 每轮新建实例，让两个报告都从空状态开始竞争（否则第一轮之后预演总被拒绝，竞态不再出现）
                RetentionCleanupService racing = new RetentionCleanupService(
                        properties, vectorStore, archive, sourceSyncService, activity);
                CyclicBarrier barrier = new CyclicBarrier(2);
                Future<?> realTask = pool.submit(() -> {
                    awaitBarrier(barrier);
                    invokeRecord(recordReport, racing, real);
                    return null;
                });
                Future<?> dryTask = pool.submit(() -> {
                    awaitBarrier(barrier);
                    invokeRecord(recordReport, racing, dry);
                    return null;
                });
                realTask.get(5, TimeUnit.SECONDS);
                dryTask.get(5, TimeUnit.SECONDS);

                RetentionCleanupService.CleanupReport last =
                        (RetentionCleanupService.CleanupReport) racing.status().get("lastRun");
                assertThat(last.dryRun()).as("round %d", round).isFalse();
            }
        } finally {
            pool.shutdownNow();
        }
    }

    private static void awaitBarrier(CyclicBarrier barrier) {
        try {
            barrier.await(5, TimeUnit.SECONDS);
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    private static void invokeRecord(Method method, RetentionCleanupService target,
            RetentionCleanupService.CleanupReport report) {
        try {
            method.invoke(target, report);
        } catch (ReflectiveOperationException e) {
            throw new IllegalStateException(e);
        }
    }

    @Test
    void maxDocumentsPerRunCapsExpiredDocumentsPerRound() {
        properties.getRetention().setMaxDocumentsPerRun(1);
        when(archive.listSummaries()).thenReturn(List.of(
                summary("first", Instant.now().minus(3, ChronoUnit.HOURS)),
                summary("second", Instant.now().minus(2, ChronoUnit.HOURS))));

        RetentionCleanupService.CleanupReport report = service.cleanup(false, null);

        // 额度按“过期文档”计：达到上限即停止，剩余留到下一轮
        assertThat(report.scanned()).isEqualTo(2);
        assertThat(report.expired()).isEqualTo(1);
        assertThat(report.deleted()).isEqualTo(1);
        verify(archive).delete("first");
        verify(archive, never()).delete("second");
        verify(vectorStore, times(1)).delete(any(Filter.Expression.class));
    }

    @Test
    void failingDocumentDoesNotConsumeThePerRunBudget() {
        properties.getRetention().setMaxDocumentsPerRun(1);
        when(archive.listSummaries()).thenReturn(List.of(
                summary("broken", Instant.now().minus(3, ChronoUnit.HOURS)),
                summary("second", Instant.now().minus(2, ChronoUnit.HOURS))));
        when(archive.delete("broken")).thenReturn(false);

        RetentionCleanupService.CleanupReport report = service.cleanup(false, null);

        // 失败不占额度：第二篇过期文档仍必须被清理，而不是被永久失败的第一篇饿死
        assertThat(report.failed()).isEqualTo(1);
        assertThat(report.deleted()).isEqualTo(1);
        verify(archive).delete("second");
    }

    @Test
    void unparseableUpdatedAtIsSkippedInsteadOfDeleted() {
        ArchivedDocumentSummary bad = new ArchivedDocumentSummary(
                "bad-time", Map.of(), null, "not-a-time", 10);
        when(archive.listSummaries()).thenReturn(List.of(bad));

        RetentionCleanupService.CleanupReport report = service.cleanup(false, null);

        // 无法判定是否过期时必须保守跳过，不能当作已过期删除
        assertThat(report.scanned()).isEqualTo(1);
        assertThat(report.expired()).isZero();
        assertThat(report.deleted()).isZero();
        verify(vectorStore, never()).delete(any(Filter.Expression.class));
        verify(archive, never()).delete(any());
    }

    @Test
    void ttlOverrideCanForceNewerDocumentsToExpire() {
        when(archive.listSummaries()).thenReturn(List.of(summary("recent", Instant.now().minusSeconds(10))));

        assertThat(service.cleanup(true, null).expired()).isZero();
        assertThat(service.cleanup(true, 5L).expired()).isEqualTo(1);
    }

    @Test
    void skipsWhenAnotherIndexActivityHoldsTheLock() {
        assertThat(activity.tryAcquire(IndexActivityGuard.SOURCES)).isPresent();

        RetentionCleanupService.CleanupReport report = service.cleanup(false, null);

        assertThat(report.skipped()).isTrue();
        assertThat(report.scanned()).isZero();
        verify(archive, never()).listSummaries();
    }

    @Test
    void dryRunDoesNotNeedTheIndexActivityLock() {
        assertThat(activity.tryAcquire(IndexActivityGuard.SOURCES)).isPresent();
        when(archive.listSummaries()).thenReturn(List.of(
                summary("expired", Instant.now().minus(2, ChronoUnit.HOURS))));

        RetentionCleanupService.CleanupReport report = service.cleanup(true, null);

        // 预演只读快照：不阻塞真实写入，也不因他线程持锁而误报 skipped
        assertThat(report.skipped()).isFalse();
        assertThat(report.expired()).isEqualTo(1);
    }

    @Test
    void zeroTtlDoesNothing() {
        properties.getRetention().setTtlSeconds(0);

        RetentionCleanupService.CleanupReport report = service.cleanup(false, null);

        assertThat(report.expired()).isZero();
        assertThat(report.message()).contains("TTL 未启用");
        verify(archive, never()).listSummaries();
    }

    @Test
    void archiveDeleteFailureCountsAsFailedNotDeleted() {
        when(archive.listSummaries())
                .thenReturn(List.of(summary("expired", Instant.now().minus(2, ChronoUnit.HOURS))));
        when(archive.delete("expired")).thenReturn(false);

        RetentionCleanupService.CleanupReport report = service.cleanup(false, null);

        assertThat(report.deleted()).isZero();
        assertThat(report.failed()).isEqualTo(1);
    }

    @Test
    void cleanupWithoutArchiveDeletionMarksVectorsDeleted() {
        properties.getRetention().setDeleteArchive(false);
        when(archive.listSummaries())
                .thenReturn(List.of(summary("expired", Instant.now().minus(2, ChronoUnit.HOURS))));
        when(archive.markMetadata(any(), any(), any())).thenReturn(true);

        RetentionCleanupService.CleanupReport report = service.cleanup(false, null);

        assertThat(report.deleted()).isEqualTo(1);
        ArgumentCaptor<String> marker = ArgumentCaptor.forClass(String.class);
        verify(archive).markMetadata(eq("expired"),
                eq(RetentionCleanupService.VECTORS_DELETED_MARKER), marker.capture());
        assertThat(Instant.parse(marker.getValue()))
                .isCloseTo(Instant.now(), org.assertj.core.api.Assertions.within(5, ChronoUnit.SECONDS));
        verify(archive, never()).delete(any());
    }

    @Test
    void markMetadataFailureStillCountsVectorsDeleted() {
        properties.getRetention().setDeleteArchive(false);
        when(archive.listSummaries())
                .thenReturn(List.of(summary("expired", Instant.now().minus(2, ChronoUnit.HOURS))));
        // 归档文件缺失 / 归档禁用：标记写不进去只告警，但向量确实已删，仍计 deleted
        when(archive.markMetadata(any(), any(), any())).thenReturn(false);

        RetentionCleanupService.CleanupReport report = service.cleanup(false, null);

        assertThat(report.deleted()).isEqualTo(1);
        assertThat(report.failed()).isZero();
    }

    @Test
    void markerIsIgnoredWhenArchiveDeletionIsEnabled() {
        Instant markedAt = Instant.now().minusSeconds(7200);
        when(archive.listSummaries()).thenReturn(List.of(
                markedSummary("marked", markedAt.minusSeconds(3600), markedAt)));

        RetentionCleanupService.CleanupReport report = service.cleanup(false, null);

        // deleteArchive=true：标记不参与判定，否则切换配置后已删向量的归档会被永久保留
        assertThat(report.expired()).isEqualTo(1);
        verify(archive).delete("marked");
    }

    @Test
    void unparseableMarkerIsTreatedAsAbsent() {
        properties.getRetention().setDeleteArchive(false);
        ArchivedDocumentSummary summary = new ArchivedDocumentSummary("bad-marker",
                Map.of(RetentionCleanupService.VECTORS_DELETED_MARKER, "not-a-time"),
                null, Instant.now().minus(2, ChronoUnit.HOURS).toString(), 10);
        when(archive.listSummaries()).thenReturn(List.of(summary));

        assertThat(service.cleanup(false, null).expired()).isEqualTo(1);
    }

    @Test
    void markerSkipsAlreadyDeletedVectorsUntilArchiveIsRefreshed() {
        properties.getRetention().setDeleteArchive(false);
        Instant markedAt = Instant.now().minusSeconds(7200);
        ArchivedDocumentSummary marked = markedSummary(
                "marked", markedAt.minusSeconds(3600), markedAt);
        when(archive.listSummaries()).thenReturn(List.of(marked));

        RetentionCleanupService.CleanupReport skipped = service.cleanup(false, null);

        // 扫描数照计，但不再占用每轮清理额度，也不重复删向量
        assertThat(skipped.scanned()).isEqualTo(1);
        assertThat(skipped.expired()).isZero();
        verify(vectorStore, never()).delete(any(Filter.Expression.class));

        // 重新入库 / reindex 刷新 updatedAt 后标记失效：仍早于 cutoff，重新计数
        when(archive.listSummaries()).thenReturn(List.of(markedSummary(
                "marked", markedAt.plusSeconds(1), markedAt)));
        assertThat(service.cleanup(false, null).expired()).isEqualTo(1);
    }

    @Test
    void statusIncludesStartupDelaySeconds() {
        // 显式配置值：断言 status() 的映射，而不是 RagProperties 的默认值
        properties.getRetention().setStartupDelaySeconds(7);

        assertThat(service.status()).containsEntry("startupDelaySeconds", 7L);
    }

    @Test
    void onApplicationReadySchedulesImmediateCleanupWhenDelayIsZero() throws Exception {
        properties.getRetention().setStartupDelaySeconds(0);
        properties.getRetention().setScanIntervalSeconds(0);
        when(archive.listSummaries()).thenReturn(List.of());

        service.onApplicationReady();

        long deadline = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(5);
        while (System.nanoTime() < deadline && service.status().get("lastRun") == null) {
            Thread.sleep(10);
        }
        assertThat(service.status().get("lastRun")).isNotNull();
        service.shutdown();
    }

    @Test
    void scheduledFailureKeepsTheDetailedReport() throws Exception {
        properties.getRetention().setStartupDelaySeconds(0);
        properties.getRetention().setScanIntervalSeconds(0);
        when(archive.listSummaries()).thenThrow(new IllegalStateException("archive down"));

        service.onApplicationReady();

        long deadline = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(5);
        Object lastRun = null;
        while (System.nanoTime() < deadline) {
            lastRun = service.status().get("lastRun");
            if (lastRun != null) {
                break;
            }
            Thread.sleep(10);
        }
        RetentionCleanupService.CleanupReport report =
                (RetentionCleanupService.CleanupReport) lastRun;
        // safeRun 不得用丢字段的兜底报告覆盖 cleanup 写入的详细失败报告
        assertThat(report).isNotNull();
        assertThat(report.cutoff()).isNotNull();
        assertThat(report.message()).contains("archive down");
        service.shutdown();
    }

    @Test
    void failureIsVisibleInLastReport() {
        when(archive.listSummaries()).thenThrow(new IllegalStateException("archive down"));

        assertThatThrownBy(() -> service.cleanup(false, null))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("archive down");

        // 不得继续显示上一轮成功报告（这里从未成功过，也必须是失败报告）
        assertThat(service.status().get("lastRun").toString())
                .contains("清理失败")
                .contains("archive down");
        // 异常路径必须释放活动锁
        assertThat(activity.owner()).isEmpty();
    }
}
