package com.smallrag.ragmcp.rag.retention;

import com.smallrag.ragmcp.config.QdrantProperties;
import com.smallrag.ragmcp.config.RagProperties;
import com.smallrag.ragmcp.rag.IndexActivityGuard;
import com.smallrag.ragmcp.rag.QueryCircuitBreaker;
import com.smallrag.ragmcp.rag.RagService;
import com.smallrag.ragmcp.rag.archive.ArchivedDocument;
import com.smallrag.ragmcp.rag.archive.ArchivedDocumentSummary;
import com.smallrag.ragmcp.rag.archive.DocumentArchive;
import com.smallrag.ragmcp.rag.chunking.ChunkingService;
import com.smallrag.ragmcp.rag.sources.SourceSyncService;
import com.smallrag.ragmcp.rag.vectorstore.DocumentPointsPort;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.ai.embedding.EmbeddingModel;
import org.springframework.ai.vectorstore.VectorStore;
import org.springframework.ai.vectorstore.filter.Filter;

import java.lang.reflect.Method;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class RetentionCleanupServiceTest {

    private RagProperties properties;
    private VectorStore vectorStore;
    private DocumentArchive archive;
    private RagService ragService;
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
        when(archive.delete(anyString())).thenReturn(true);
        // 默认归档可见：deleteArchive=true 的删除路径要求原文存在；卷消失场景由专门用例覆盖
        when(archive.find(anyString())).thenAnswer(invocation -> Optional.of(new ArchivedDocument(
                invocation.getArgument(0), "原文", Map.of(), "sig-current",
                Instant.now().toString())));
        ragService = mock(RagService.class);
        // 默认走真实 RagService.delete 的成功契约（归档已删）：计数口径用例只关心 FAILED 区分
        when(ragService.delete(anyString())).thenReturn(
                new RagService.DeleteResult(true, RagService.ArchiveStatus.DELETED));
        sourceSyncService = mock(SourceSyncService.class);
        activity = new IndexActivityGuard();
        service = new RetentionCleanupService(properties, vectorStore, archive, ragService,
                sourceSyncService, activity);
    }

    @AfterEach
    void tearDown() {
        // 调度器线程必须在每个用例后停掉：断言失败时也不能把定时清理泄漏到后续用例（F-10-10）
        if (service != null) {
            service.shutdown();
        }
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
        verify(ragService, never()).delete(anyString());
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

        // 删除本身（含删向量过滤范围、签名预复位顺序）由 RagService.delete 统一保证，
        // TTL 层只应委托给它，并按回执计入 deleted 后清理目录导入状态
        verify(ragService).delete("expired");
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
                        properties, vectorStore, archive, ragService, sourceSyncService, activity);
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
        verify(ragService).delete("first");
        verify(ragService, never()).delete("second");
        verify(ragService, times(1)).delete(anyString());
    }

    @Test
    void failingDocumentDoesNotConsumeThePerRunBudget() {
        properties.getRetention().setMaxDocumentsPerRun(1);
        when(archive.listSummaries()).thenReturn(List.of(
                summary("broken", Instant.now().minus(3, ChronoUnit.HOURS)),
                summary("second", Instant.now().minus(2, ChronoUnit.HOURS))));
        when(ragService.delete("broken")).thenReturn(
                new RagService.DeleteResult(true, RagService.ArchiveStatus.FAILED));

        RetentionCleanupService.CleanupReport report = service.cleanup(false, null);

        // 失败不占额度：第二篇过期文档仍必须被清理，而不是被永久失败的第一篇饿死
        assertThat(report.failed()).isEqualTo(1);
        assertThat(report.deleted()).isEqualTo(1);
        verify(ragService).delete("second");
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
        when(ragService.delete("expired")).thenReturn(
                new RagService.DeleteResult(true, RagService.ArchiveStatus.FAILED));

        RetentionCleanupService.CleanupReport report = service.cleanup(false, null);

        assertThat(report.deleted()).isZero();
        assertThat(report.failed()).isEqualTo(1);
        // 删除未完成时归档保留（签名已复位可自愈）：不得提前清掉目录导入状态/墓碑
        verify(sourceSyncService, never()).removeFromState(anyString());
    }

    @Test
    void missingArchiveFileCountsAsFailedWithoutDeletingVectorsOrState() {
        // 摘要已加载但归档卷运行中消失：find 为空时 RagService.delete 会把缺失文件当已删
        // （NOT_FOUND），TTL 会误计 deleted 并写墓碑；必须在删向量前要求原文可见
        when(archive.listSummaries())
                .thenReturn(List.of(summary("expired", Instant.now().minus(2, ChronoUnit.HOURS))));
        when(archive.find("expired")).thenReturn(Optional.empty());

        RetentionCleanupService.CleanupReport report = service.cleanup(false, null);

        assertThat(report.expired()).isEqualTo(1);
        assertThat(report.deleted()).isZero();
        assertThat(report.failed()).isEqualTo(1);
        verify(ragService, never()).delete(anyString());
        verify(vectorStore, never()).delete(any(Filter.Expression.class));
        verify(sourceSyncService, never()).removeFromState(anyString());
    }

    @Test
    void deleteArchiveFailureResetsSignatureAndDoesNotBlockOthers() {
        // 用真实 RagService.delete（归档/向量为 mock）：TTL 同线程已持 RETENTION 租约，
        // 嵌套服务写门控须复用租约不死锁；归档删除失败时签名必须已预复位为 null，
        // 否则启动自愈会按当前签名跳过、文档静默不可检索。
        String brokenId = UUID.randomUUID().toString();
        String goodId = UUID.randomUUID().toString();
        Instant expiredAt = Instant.now().minus(2, ChronoUnit.HOURS);
        when(archive.listSummaries()).thenReturn(List.of(
                summary(brokenId, expiredAt), summary(goodId, expiredAt)));
        when(archive.isEnabled()).thenReturn(true);
        when(archive.find(brokenId)).thenReturn(Optional.of(new ArchivedDocument(
                brokenId, "待恢复的原文", Map.of("source", "test"), "sig-current", expiredAt.toString())));
        when(archive.find(goodId)).thenReturn(Optional.of(new ArchivedDocument(
                goodId, "正常原文", Map.of("source", "test"), "sig-current", expiredAt.toString())));
        when(archive.delete(brokenId)).thenReturn(false);
        when(archive.delete(goodId)).thenReturn(true);
        Map<String, String> signatureAfterReset = new HashMap<>();
        doAnswer(invocation -> {
            signatureAfterReset.put(invocation.getArgument(0), invocation.getArgument(3));
            return null;
        }).when(archive).save(anyString(), any(), any(), isNull());

        RagService realRagService = new RagService(vectorStore, properties,
                new QueryCircuitBreaker(properties), new QdrantProperties(), () -> false,
                new ChunkingService(properties, mock(EmbeddingModel.class)), archive,
                mock(DocumentPointsPort.class), mock(EmbeddingModel.class), activity);
        RetentionCleanupService realService = new RetentionCleanupService(
                properties, vectorStore, archive, realRagService, sourceSyncService, activity);

        RetentionCleanupService.CleanupReport report = realService.cleanup(false, null);

        // 失败篇计 failed 且不阻塞其余文档：第二篇仍成功删除并清目录导入状态
        assertThat(report.expired()).isEqualTo(2);
        assertThat(report.failed()).isEqualTo(1);
        assertThat(report.deleted()).isEqualTo(1);
        verify(sourceSyncService, never()).removeFromState(brokenId);
        verify(sourceSyncService).removeFromState(goodId);
        // 关键崩溃安全断言：删除向量前已把归档签名复位为 null（此后摘要签名为 null，可被启动自愈重切）
        assertThat(signatureAfterReset).containsKey(brokenId);
        assertThat(signatureAfterReset.get(brokenId)).isNull();
        org.mockito.InOrder ordered = inOrder(archive, vectorStore);
        ordered.verify(archive).save(brokenId, "待恢复的原文", Map.of("source", "test"), null);
        ordered.verify(vectorStore).delete(any(Filter.Expression.class));
        assertThat(activity.owner()).isEmpty();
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
        verify(ragService).delete("marked");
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
        // 以闩锁确定性观测定时清理已实际启动（scheduler 不可注入，F-10-10），
        // 再等待报告写入这一状态条件，而不是靠固定轮询猜时机
        CountDownLatch cleanupStarted = new CountDownLatch(1);
        when(archive.listSummaries()).thenAnswer(invocation -> {
            cleanupStarted.countDown();
            return List.of();
        });

        try {
            service.onApplicationReady();

            assertThat(cleanupStarted.await(5, TimeUnit.SECONDS))
                    .as("延迟为 0 时定时清理必须立即启动").isTrue();
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
            while (System.nanoTime() < deadline && service.status().get("lastRun") == null) {
                Thread.sleep(10);
            }
            assertThat(service.status().get("lastRun")).isNotNull();
        } finally {
            service.shutdown();
        }
    }

    @Test
    void scheduledFailureKeepsTheDetailedReport() throws Exception {
        properties.getRetention().setStartupDelaySeconds(0);
        properties.getRetention().setScanIntervalSeconds(0);
        CountDownLatch cleanupStarted = new CountDownLatch(1);
        when(archive.listSummaries()).thenAnswer(invocation -> {
            cleanupStarted.countDown();
            throw new IllegalStateException("archive down");
        });

        try {
            service.onApplicationReady();

            assertThat(cleanupStarted.await(5, TimeUnit.SECONDS))
                    .as("延迟为 0 时定时清理必须立即启动").isTrue();
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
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
        } finally {
            service.shutdown();
        }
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

    @Test
    void failureReportRedactsSecretsInMessage() {
        // I-1：lastReport.message 经 rag_retention_status 返回，失败文案写入点即须脱敏
        when(archive.listSummaries()).thenThrow(new IllegalStateException(
                "archive down http://user:s3cr3t99@host/v1 auth sk-secretvalue1"));

        assertThatThrownBy(() -> service.cleanup(false, null))
                .isInstanceOf(IllegalStateException.class);

        assertThat(service.status().get("lastRun").toString())
                .contains("清理失败")
                .doesNotContain("s3cr3t99")
                .doesNotContain("sk-secretvalue1");
    }
}
