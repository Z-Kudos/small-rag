package com.smallrag.ragmcp.rag.reindex;

import com.smallrag.ragmcp.rag.IndexActivityGuard;
import com.smallrag.ragmcp.rag.RagService;

import com.smallrag.ragmcp.config.QdrantProperties;
import com.smallrag.ragmcp.config.RagProperties;
import com.smallrag.ragmcp.rag.archive.ArchivedDocument;
import com.smallrag.ragmcp.rag.archive.ArchivedDocumentSummary;
import com.smallrag.ragmcp.rag.archive.DocumentArchive;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Field;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * @author zjk
 */
class ReindexTaskServiceTest {

    private static final Set<String> TERMINAL = Set.of("completed", "aborted", "cancelled", "failed");

    private final RagService ragService = mock(RagService.class);
    private final DocumentArchive archive = mock(DocumentArchive.class);
    private final RagProperties properties = new RagProperties();
    private final QdrantProperties qdrantProperties = new QdrantProperties();
    private final InMemoryReindexStateBackend stateBackend = new InMemoryReindexStateBackend();
    private final IndexActivityGuard guard = new IndexActivityGuard();
    private ReindexTaskService service;

    private ReindexTaskService newService() {
        return new ReindexTaskService(ragService, archive, properties, qdrantProperties,
                new ReindexStateStore(stateBackend), guard);
    }

    @AfterEach
    void tearDown() {
        if (service != null) {
            service.shutdown();
        }
    }

    @Test
    void rejectsWhenArchiveUnavailable() {
        when(archive.isEnabled()).thenReturn(false);
        service = newService();

        assertThatThrownBy(() -> service.submit("reindex", false))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("归档不可用");
    }

    @Test
    void rebuildRejectsEmptyArchive() {
        when(archive.isEnabled()).thenReturn(true);
        when(archive.listSummaries()).thenReturn(List.of());
        service = newService();

        assertThatThrownBy(() -> service.submit("rebuild", true))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("拒绝清空");
    }

    @Test
    void rejectsWhenDirectoryImportIsRunning() {
        when(archive.isEnabled()).thenReturn(true);
        when(archive.listSummaries()).thenReturn(List.of(ArchivedDocumentSummary.of(document("doc-1"))));
        IndexActivityGuard guard = new IndexActivityGuard();
        IndexActivityGuard.Lease lease = guard.tryAcquire(IndexActivityGuard.SOURCES).orElseThrow();
        service = new ReindexTaskService(ragService, archive, properties, qdrantProperties,
                new ReindexStateStore(stateBackend), guard);
        try {
            assertThatThrownBy(() -> service.submit("reindex", false))
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining("目录导入");
        } finally {
            guard.release(lease);
        }
    }

    @Test
    void terminalTaskReleasesCompletedIdsAndWorkerRefs() throws Exception {
        when(archive.isEnabled()).thenReturn(true);
        when(archive.listSummaries()).thenReturn(List.of(ArchivedDocumentSummary.of(document("doc-1"))));
        when(ragService.reindexArchived(anyBoolean(), any(), any())).thenAnswer(invocation -> {
            ReindexListener listener = invocation.getArgument(1);
            for (int i = 0; i < 5; i++) {
                listener.onDocumentFinished("doc-" + i, true);
            }
            listener.onProgress(new ReindexProgress(
                    ReindexProgress.Stage.COMPLETED, 5, 5, 5, 0, null, false));
            return new RagService.RebuildResult(5, 5, 0, false);
        });

        service = newService();
        String taskId = service.submit("reindex", false).taskId();
        ReindexTaskService.ReindexTaskView completed = awaitTerminal(taskId, 5);

        // 终态后内部集合与 worker/scope 引用被释放，公开视图保持不变
        awaitTerminalMemoryReleased(taskId, 5);
        assertThat(service.status(taskId).orElseThrow()).isEqualTo(completed);
        assertThat(service.retainedCompletedDocumentIds(taskId)).isEmpty();
        assertThat(service.retainsWorkerReferences(taskId)).isFalse();
    }

    @Test
    void reportsProgressAndRejectsConcurrentTask() throws Exception {
        when(archive.isEnabled()).thenReturn(true);
        when(archive.listSummaries()).thenReturn(List.of(ArchivedDocumentSummary.of(document("doc-1"))));

        CountDownLatch started = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        when(ragService.reindexArchived(eq(true), any(), any())).thenAnswer(invocation -> {
            ReindexListener listener = invocation.getArgument(1);
            listener.onProgress(new ReindexProgress(
                    ReindexProgress.Stage.CLEARING, 0, 0, 0, 0, null, false));
            listener.onProgress(new ReindexProgress(
                    ReindexProgress.Stage.REINDEXING, 1, 0, 0, 0, "doc-1", false));
            started.countDown();
            assertThat(release.await(5, TimeUnit.SECONDS)).isTrue();
            listener.onProgress(new ReindexProgress(
                    ReindexProgress.Stage.REINDEXING, 1, 1, 1, 0, "doc-1", false));
            listener.onProgress(new ReindexProgress(
                    ReindexProgress.Stage.COMPLETED, 1, 1, 1, 0, null, false));
            return new RagService.RebuildResult(1, 1, 0, false);
        });

        service = newService();
        ReindexTaskService.ReindexTaskView initial = service.submit("rebuild", true);

        assertThat(initial.taskId()).isNotBlank();
        assertThat(initial.total()).isEqualTo(1);
        assertThat(started.await(5, TimeUnit.SECONDS)).isTrue();

        ReindexTaskService.ReindexTaskView running = service.status(initial.taskId()).orElseThrow();
        assertThat(running.status()).isEqualTo("reindexing");
        assertThat(running.percent()).isZero();
        assertThat(running.currentDocumentId()).isEqualTo("doc-1");
        assertThat(running.lastProgressAt()).isNotBlank();
        assertThat(running.stalled()).isFalse();

        assertThatThrownBy(() -> service.submit("reindex", false))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("已有重建任务");

        release.countDown();
        ReindexTaskService.ReindexTaskView completed = awaitTerminal(initial.taskId(), 5);
        assertThat(completed.status()).isEqualTo("completed");
        assertThat(completed.processed()).isEqualTo(1);
        assertThat(completed.succeeded()).isEqualTo(1);
        assertThat(completed.failed()).isZero();
        assertThat(completed.percent()).isEqualTo(100);
        assertThat(completed.finishedAt()).isNotNull();

        // 不传 taskId 时返回最近一次任务
        assertThat(service.status(null).orElseThrow().taskId()).isEqualTo(initial.taskId());
        assertThatThrownBy(() -> service.cancel(initial.taskId()))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("已结束");
    }

    @Test
    void submitUnbindsCallerThreadLeaseAfterHandingOffToWorker() throws Exception {
        when(archive.isEnabled()).thenReturn(true);
        when(archive.listSummaries()).thenReturn(
                List.of(ArchivedDocumentSummary.of(document("doc-1"))));
        List<String> clearedBy = java.util.Collections.synchronizedList(new java.util.ArrayList<>());
        IndexActivityGuard recording = new IndexActivityGuard() {
            @Override
            public void clearCurrentThreadLease() {
                clearedBy.add(Thread.currentThread().getName());
                super.clearCurrentThreadLease();
            }
        };
        service = new ReindexTaskService(ragService, archive, properties, qdrantProperties,
                new ReindexStateStore(stateBackend), recording);

        String taskId = service.submit("reindex", false).taskId();
        assertThat(awaitTerminal(taskId, 5).status()).isEqualTo("completed");

        // 区分度：不清理调用线程登记时，只有 worker 会调用 clear，测试线程名不会出现
        assertThat(clearedBy).contains(Thread.currentThread().getName());
    }

    @Test
    void resumeRejectedWhileSuspendedWorkerStillAlive() throws Exception {
        ReindexTask task = new ReindexTask("task-suspended", "reindex", 0, guard,
                new ReindexStateStore(stateBackend), ignored -> {
                });
        CountDownLatch workerRunning = new CountDownLatch(1);
        CountDownLatch stop = new CountDownLatch(1);
        Thread worker = new Thread(() -> {
            workerRunning.countDown();
            // 故意忽略中断：模拟关停时卡在 IO、暂时无法退出的 worker
            while (stop.getCount() > 0) {
                try {
                    stop.await();
                } catch (InterruptedException e) {
                    // 忽略，继续存活
                }
            }
        });
        worker.start();
        try {
            assertThat(workerRunning.await(5, TimeUnit.SECONDS)).isTrue();
            task.bindWorker(worker);
            task.suspendForRestart();

            // shutdown 挂起后 worker 仍存活：不得为同一任务再启动第二个 worker
            assertThat(task.beginResume()).isNull();
        } finally {
            stop.countDown();
            worker.join(5_000);
        }
    }

    @Test
    void shutdownDoesNotWaitForInterruptedTaskWithoutWorker() {
        String taskId = UUID.randomUUID().toString();
        stateBackend.save(new ReindexStateStore.PersistedTask(
                view(taskId, "reindex", "reindexing", 2, 1, 1, 0, "doc-1", null),
                false, Set.of("doc-1")));
        when(archive.isEnabled()).thenReturn(true);
        service = newService();
        assertThat(service.hasRecoveredTask()).isTrue();

        long started = System.nanoTime();
        service.shutdown();
        long elapsedMillis = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started);

        // 无 worker 的 interrupted 任务不应空等 awaitTerminal 的 2 秒（阈值高于 2s 就失去区分度）
        assertThat(elapsedMillis).isLessThan(1_500);
        service = null;
    }

    @Test
    void workerThreadHoldsTransferredLeaseWhileExecuting() throws Exception {
        when(archive.isEnabled()).thenReturn(true);
        when(archive.listSummaries()).thenReturn(List.of(ArchivedDocumentSummary.of(document("doc-1"))));

        AtomicBoolean workerHeldLease = new AtomicBoolean();
        when(ragService.reindexArchived(anyBoolean(), any(), any())).thenAnswer(invocation -> {
            workerHeldLease.set(guard.isHeldByCurrentThread());
            return new RagService.RebuildResult(1, 1, 0, false);
        });

        service = newService();
        String taskId = service.submit("reindex", false).taskId();
        assertThat(awaitTerminal(taskId, 5).status()).isEqualTo("completed");

        // 租约在 worker 内转交：worker 判定持有；提交线程不再持有；任务结束后锁已释放
        assertThat(workerHeldLease).isTrue();
        assertThat(guard.isHeldByCurrentThread()).isFalse();
        // 终态在 markTerminal 后即可见，而 releaseLock 在其后的 worker finally 中执行：有界轮询等待释放
        awaitLeaseReleased(5);
    }

    @Test
    void cancelStopsAtDocumentBoundary() throws Exception {
        when(archive.isEnabled()).thenReturn(true);
        when(archive.listSummaries()).thenReturn(List.of(ArchivedDocumentSummary.of(document("doc-1")), ArchivedDocumentSummary.of(document("doc-2"))));

        CountDownLatch started = new CountDownLatch(1);
        when(ragService.reindexArchived(anyBoolean(), any(), any())).thenAnswer(invocation -> {
            ReindexListener listener = invocation.getArgument(1);
            listener.onProgress(new ReindexProgress(
                    ReindexProgress.Stage.REINDEXING, 2, 0, 0, 0, "doc-1", false));
            started.countDown();
            while (!listener.isCancelled()) {
                Thread.sleep(10);
            }
            listener.onProgress(new ReindexProgress(
                    ReindexProgress.Stage.CANCELLED, 2, 1, 1, 0, null, false));
            return new RagService.RebuildResult(2, 1, 0, false);
        });

        service = newService();
        ReindexTaskService.ReindexTaskView submitted = service.submit("reindex", false);
        assertThat(started.await(5, TimeUnit.SECONDS)).isTrue();

        ReindexTaskService.ReindexTaskView cancelling = service.cancel(submitted.taskId());
        assertThat(cancelling.cancelRequested()).isTrue();

        ReindexTaskService.ReindexTaskView cancelled = awaitTerminal(submitted.taskId(), 5);
        assertThat(cancelled.status()).isEqualTo("cancelled");
        assertThat(cancelled.processed()).isEqualTo(1);
    }

    @Test
    void stalledTaskIsMarkedButKeepsLock() throws Exception {
        properties.getReindex().setStallTimeoutSeconds(1);
        properties.getReindex().setCheckIntervalSeconds(1);
        when(archive.isEnabled()).thenReturn(true);
        when(archive.listSummaries()).thenReturn(List.of(ArchivedDocumentSummary.of(document("doc-1"))));

        CountDownLatch started = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        when(ragService.reindexArchived(anyBoolean(), any(), any())).thenAnswer(invocation -> {
            ReindexListener listener = invocation.getArgument(1);
            listener.onProgress(new ReindexProgress(
                    ReindexProgress.Stage.REINDEXING, 1, 0, 0, 0, "doc-1", false));
            started.countDown();
            assertThat(release.await(10, TimeUnit.SECONDS)).isTrue();
            listener.onProgress(new ReindexProgress(
                    ReindexProgress.Stage.COMPLETED, 1, 1, 1, 0, null, false));
            return new RagService.RebuildResult(1, 1, 0, false);
        });

        service = newService();
        ReindexTaskService.ReindexTaskView submitted = service.submit("reindex", false);
        assertThat(started.await(5, TimeUnit.SECONDS)).isTrue();

        ReindexTaskService.ReindexTaskView stalled = awaitStalled(submitted.taskId(), 5);
        assertThat(stalled.status()).isEqualTo("reindexing");
        assertThat(stalled.stalled()).isTrue();

        // 停滞只告警，不释放锁
        assertThatThrownBy(() -> service.submit("reindex", false))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("已有重建任务");

        release.countDown();
        assertThat(awaitTerminal(submitted.taskId(), 5).status()).isEqualTo("completed");
    }

    @Test
    void hardTimeoutInterruptsWorkerAndReleasesLock() throws Exception {
        properties.getReindex().setStallTimeoutSeconds(1);
        properties.getReindex().setHardTimeoutSeconds(2);
        properties.getReindex().setCheckIntervalSeconds(1);
        properties.getReindex().setJoinTimeoutSeconds(2);
        when(archive.isEnabled()).thenReturn(true);
        when(archive.listSummaries()).thenReturn(List.of(ArchivedDocumentSummary.of(document("doc-1"))));

        CountDownLatch started = new CountDownLatch(1);
        when(ragService.reindexArchived(anyBoolean(), any(), any())).thenAnswer(invocation -> {
            ReindexListener listener = invocation.getArgument(1);
            listener.onProgress(new ReindexProgress(
                    ReindexProgress.Stage.REINDEXING, 1, 0, 0, 0, "doc-1", false));
            started.countDown();
            Thread.sleep(30_000);
            return new RagService.RebuildResult(1, 1, 0, false);
        });

        service = newService();
        ReindexTaskService.ReindexTaskView submitted = service.submit("reindex", false);
        assertThat(started.await(5, TimeUnit.SECONDS)).isTrue();

        ReindexTaskService.ReindexTaskView failed = awaitTerminal(submitted.taskId(), 10);
        assertThat(failed.status()).isEqualTo("failed");
        assertThat(failed.error()).contains("看门狗");
        assertThat(failed.revoked()).isTrue();
        assertThat(failed.lockReleaseAt()).isNull();

        // 锁已释放：仍可在同一实例上提交新任务
        doReturn(new RagService.RebuildResult(0, 0, 0, false))
                .when(ragService).reindexArchived(anyBoolean(), any(), any());
        ReindexTaskService.ReindexTaskView second = submitEventually(10);
        assertThat(awaitTerminal(second.taskId(), 5).status()).isEqualTo("completed");
    }

    @Test
    void revokeReleasesLockAfterGraceEvenIfWorkerIgnoresInterrupt() throws Exception {
        properties.getReindex().setStallTimeoutSeconds(1);
        properties.getReindex().setHardTimeoutSeconds(2);
        properties.getReindex().setCheckIntervalSeconds(1);
        properties.getReindex().setJoinTimeoutSeconds(1);
        properties.getReindex().setRecoveryGraceSeconds(5);
        // Qdrant deadline 500ms → 宽限期下限 1s；5s 宽限期给“宽限期内仍 busy”的断言留足余量
        qdrantProperties.setRequestTimeoutMs(500);
        when(archive.isEnabled()).thenReturn(true);
        when(archive.listSummaries()).thenReturn(List.of(ArchivedDocumentSummary.of(document("doc-1"))));

        AtomicBoolean releaseFirst = new AtomicBoolean(false);
        AtomicInteger invocations = new AtomicInteger();
        when(ragService.reindexArchived(anyBoolean(), any(), any())).thenAnswer(invocation -> {
            ReindexListener listener = invocation.getArgument(1);
            if (invocations.getAndIncrement() == 0) {
                listener.onProgress(new ReindexProgress(
                        ReindexProgress.Stage.REINDEXING, 1, 0, 0, 0, "doc-1", false));
                while (!releaseFirst.get()) {
                    try {
                        Thread.sleep(50);
                    } catch (InterruptedException ignored) {
                        // 模拟不响应中断的阻塞调用
                    }
                }
            }
            return new RagService.RebuildResult(1, 1, 0, false);
        });

        service = newService();
        ReindexTaskService.ReindexTaskView first = service.submit("reindex", false);

        // 硬超时后进入宽限期：任务已撤销，但锁暂未释放
        ReindexTaskService.ReindexTaskView revoked = awaitRevoked(first.taskId(), 10);
        assertThat(revoked.status()).isEqualTo("reindexing");
        assertThat(revoked.revoked()).isTrue();
        assertThat(revoked.error()).contains("看门狗");
        assertThat(revoked.lockReleaseAt()).isNotBlank();
        assertThatThrownBy(() -> service.submit("reindex", false))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("撤销");

        // 宽限期到期后强制释放锁：无需重启即可提交新任务
        ReindexTaskService.ReindexTaskView second = submitEventually(20);
        assertThat(awaitTerminal(first.taskId(), 20).status()).isEqualTo("failed");
        assertThat(awaitTerminal(second.taskId(), 10).status()).isEqualTo("completed");
        releaseFirst.set(true);
    }

    @Test
    void shutdownAbortsRevokedTaskAndClearsRunningMarker() throws Exception {
        properties.getReindex().setStallTimeoutSeconds(1);
        properties.getReindex().setHardTimeoutSeconds(2);
        properties.getReindex().setCheckIntervalSeconds(1);
        properties.getReindex().setJoinTimeoutSeconds(1);
        properties.getReindex().setRecoveryGraceSeconds(30);
        when(archive.isEnabled()).thenReturn(true);
        when(archive.listSummaries()).thenReturn(List.of(ArchivedDocumentSummary.of(document("doc-1"))));

        CountDownLatch started = new CountDownLatch(1);
        AtomicBoolean releaseWorker = new AtomicBoolean(false);
        when(ragService.reindexArchived(anyBoolean(), any(), any())).thenAnswer(invocation -> {
            ReindexListener listener = invocation.getArgument(1);
            listener.onProgress(new ReindexProgress(
                    ReindexProgress.Stage.REINDEXING, 1, 0, 0, 0, "doc-1", false));
            started.countDown();
            while (!releaseWorker.get()) {
                try {
                    Thread.sleep(50);
                } catch (InterruptedException ignored) {
                    // 模拟不响应中断的阻塞调用
                }
            }
            return new RagService.RebuildResult(1, 1, 0, false);
        });

        service = newService();
        String taskId = service.submit("reindex", false).taskId();
        assertThat(started.await(5, TimeUnit.SECONDS)).isTrue();
        assertThat(awaitRevoked(taskId, 10).revoked()).isTrue();
        try {
            service.shutdown();

            // 关停不得留下 revoked 非终态与陈旧的 runningTaskId
            assertThat(service.status(taskId).orElseThrow().status()).isEqualTo("failed");
            assertThat(guard.owner()).isEmpty();
        } finally {
            releaseWorker.set(true);
        }
        service = null;
    }

    @Test
    void restoresRevokedTaskAsFailed() {
        String taskId = UUID.randomUUID().toString();
        stateBackend.save(new ReindexStateStore.PersistedTask(
                revokedView(taskId), false, Set.of()));
        when(archive.isEnabled()).thenReturn(true);

        service = newService();

        // 撤销是单向失败：重启后直接落 failed 终态，不提供续接
        assertThat(service.status(taskId).orElseThrow().status()).isEqualTo("failed");
        assertThat(service.hasRecoveredTask()).isFalse();
    }

    @Test
    void checkpointPersistenceIsThrottled() throws Exception {
        CountingReindexStateBackend countingBackend = new CountingReindexStateBackend();
        when(archive.isEnabled()).thenReturn(true);
        when(archive.listSummaries()).thenReturn(List.of(ArchivedDocumentSummary.of(document("doc-1"))));
        when(ragService.reindexArchived(anyBoolean(), any(), any())).thenAnswer(invocation -> {
            ReindexListener listener = invocation.getArgument(1);
            for (int i = 0; i < 50; i++) {
                listener.onDocumentFinished("doc-" + i, true);
            }
            listener.onProgress(new ReindexProgress(
                    ReindexProgress.Stage.COMPLETED, 50, 50, 50, 0, null, false));
            return new RagService.RebuildResult(50, 50, 0, false);
        });

        service = new ReindexTaskService(ragService, archive, properties, qdrantProperties,
                new ReindexStateStore(countingBackend), new IndexActivityGuard());
        ReindexTaskService.ReindexTaskView submitted = service.submit("reindex", false);
        ReindexTaskService.ReindexTaskView completed = awaitTerminal(submitted.taskId(), 5);

        assertThat(completed.status()).isEqualTo("completed");
        // 初始 1 次 + 每 20 篇检查点 2 次 + 终态 1 次；下界保证检查点真的发生
        assertThat(countingBackend.saves.get()).isBetween(3, 5);
    }

    @Test
    void checkpointIntervalGrowsWithCompletedCount() throws Exception {
        CountingReindexStateBackend countingBackend = new CountingReindexStateBackend();
        when(archive.isEnabled()).thenReturn(true);
        when(archive.listSummaries()).thenReturn(List.of(ArchivedDocumentSummary.of(document("doc-1"))));
        when(ragService.reindexArchived(anyBoolean(), any(), any())).thenAnswer(invocation -> {
            ReindexListener listener = invocation.getArgument(1);
            for (int i = 0; i < 2000; i++) {
                listener.onDocumentFinished("doc-" + i, true);
            }
            listener.onProgress(new ReindexProgress(
                    ReindexProgress.Stage.COMPLETED, 2000, 2000, 2000, 0, null, false));
            return new RagService.RebuildResult(2000, 2000, 0, false);
        });

        service = new ReindexTaskService(ragService, archive, properties, qdrantProperties,
                new ReindexStateStore(countingBackend), new IndexActivityGuard());
        String taskId = service.submit("reindex", false).taskId();
        assertThat(awaitTerminal(taskId, 5).status()).isEqualTo("completed");

        // 固定 20 篇间隔约 100 次检查点；间隔按 max(20, 已完成/10) 放大后约 32 次，
        // 外加初始与终态各 1 次。下界确保检查点确实发生（避免“从不落盘”也满足上界）。
        assertThat(countingBackend.saves.get()).isBetween(3, 60);
    }

    @Test
    void checkpointSaveDoesNotHoldTaskMonitor() throws Exception {
        BlockingReindexStateBackend blockingBackend = new BlockingReindexStateBackend();
        when(archive.isEnabled()).thenReturn(true);
        when(archive.listSummaries()).thenReturn(List.of(ArchivedDocumentSummary.of(document("doc-1"))));

        CountDownLatch workerStarted = new CountDownLatch(1);
        CountDownLatch triggerCheckpoint = new CountDownLatch(1);
        when(ragService.reindexArchived(anyBoolean(), any(), any())).thenAnswer(invocation -> {
            ReindexListener listener = invocation.getArgument(1);
            listener.onProgress(new ReindexProgress(
                    ReindexProgress.Stage.REINDEXING, 1, 0, 0, 0, "doc-1", false));
            workerStarted.countDown();
            assertThat(triggerCheckpoint.await(5, TimeUnit.SECONDS)).isTrue();
            for (int i = 0; i < 20; i++) {
                listener.onDocumentFinished("doc-" + i, true);
            }
            listener.onProgress(new ReindexProgress(
                    ReindexProgress.Stage.COMPLETED, 1, 20, 20, 0, null, false));
            return new RagService.RebuildResult(20, 20, 0, false);
        });

        service = new ReindexTaskService(ragService, archive, properties, qdrantProperties,
                new ReindexStateStore(blockingBackend), guard);
        String taskId = service.submit("reindex", false).taskId();
        assertThat(workerStarted.await(5, TimeUnit.SECONDS)).isTrue();

        blockingBackend.blockNextSave();
        triggerCheckpoint.countDown();
        assertThat(blockingBackend.saveEntered.await(5, TimeUnit.SECONDS)).isTrue();

        // 检查点落盘阻塞期间，任务监视器必须仍可获取（旧实现把 save 放在同步块内）
        ExecutorService probe = Executors.newSingleThreadExecutor();
        try {
            Future<ReindexTaskService.ReindexTaskView> future =
                    probe.submit(() -> service.status(taskId).orElseThrow());
            ReindexTaskService.ReindexTaskView view = future.get(2, TimeUnit.SECONDS);
            assertThat(view.status()).isEqualTo("reindexing");
        } finally {
            blockingBackend.releaseSave();
            probe.shutdownNow();
        }

        assertThat(awaitTerminal(taskId, 5).status()).isEqualTo("completed");
        // 终态快照最终落盘：旧检查点快照不得覆盖新快照
        ReindexStateStore.PersistedTask persisted = awaitPersistedStatus(blockingBackend, taskId, "completed", 5);
        assertThat(persisted.view().status()).isEqualTo("completed");
    }

    @Test
    void requestCancelAfterTerminalDoesNotRewriteSnapshot() {
        ReindexTask task = new ReindexTask("task-terminal", "reindex", 1, guard,
                new ReindexStateStore(stateBackend), ignored -> {
                });
        task.finish();
        ReindexTaskService.ReindexTaskView terminal = task.snapshot();

        task.requestCancel();

        // 终态不可改写：不得在 completed 快照上再写 cancelRequested=true
        assertThat(task.snapshot()).isEqualTo(terminal);
        assertThat(task.snapshot().cancelRequested()).isFalse();
    }

    @Test
    void failedTerminalSaveKeepsCompletedIdsForRetry() {
        java.util.concurrent.atomic.AtomicBoolean failing =
                new java.util.concurrent.atomic.AtomicBoolean(true);
        ReindexStateBackend flaky = new InMemoryReindexStateBackend() {
            @Override
            public void save(ReindexStateStore.PersistedTask task) {
                if (failing.get()) {
                    throw new IllegalStateException("state backend down");
                }
                super.save(task);
            }
        };
        ReindexTask task = new ReindexTask("task-save-failure", "reindex", 1, guard,
                new ReindexStateStore(flaky), ignored -> {
                });
        task.onDocumentFinished("doc-1", true);

        task.finish();

        // 终态快照落盘失败：检查点必须保留，后续落盘/关停不得写成空集合
        assertThat(task.completedDocumentIds()).containsExactly("doc-1");
    }

    @Test
    void inFlightWriteTimeoutOnlyAppliesToQdrantBackend() {
        qdrantProperties.setRequestTimeoutMs(60_000);
        properties.getVectorStore().setType("sqlite");
        service = newService();

        // SQLite 的在途写受 busy_timeout 约束，与 Qdrant RPC deadline 无关
        assertThat(service.inFlightWriteTimeoutMs()).isZero();

        properties.getVectorStore().setType("qdrant");
        assertThat(service.inFlightWriteTimeoutMs()).isEqualTo(60_000);
    }

    @Test
    void restoredTerminalTaskDoesNotRetainCompletedIds() {
        String taskId = UUID.randomUUID().toString();
        stateBackend.save(new ReindexStateStore.PersistedTask(
                view(taskId, "reindex", "completed", 2, 2, 2, 0, null, Instant.now().toString()),
                false, Set.of("doc-1", "doc-2")));
        when(archive.isEnabled()).thenReturn(true);

        service = newService();

        assertThat(service.status(taskId).orElseThrow().status()).isEqualTo("completed");
        assertThat(service.retainedCompletedDocumentIds(taskId)).isEmpty();
    }

    @Test
    void restoresInterruptedTaskKeepsLockAndResumesSkippingCompletedDocuments() throws Exception {
        String taskId = UUID.randomUUID().toString();
        ReindexStateStore stateStore = new ReindexStateStore(stateBackend);
        stateStore.save(new ReindexStateStore.PersistedTask(
                view(taskId, "reindex", "reindexing", 2, 1, 1, 0, "doc-1", null),
                false, Set.of("doc-1")));

        when(archive.isEnabled()).thenReturn(true);
        when(ragService.reindexArchived(anyBoolean(), any(), any()))
                .thenReturn(new RagService.RebuildResult(2, 2, 0, false));

        service = newService();

        ReindexTaskService.ReindexTaskView restored = service.status(taskId).orElseThrow();
        assertThat(restored.status()).isEqualTo("interrupted");
        assertThat(restored.processed()).isEqualTo(1);
        assertThat(restored.lockReleaseAt()).isNull();
        assertThatThrownBy(() -> service.submit("reindex", false))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("rag_task_resume");

        assertThat(service.resume(taskId).status()).isIn("queued", "reindexing", "completed");
        assertThat(awaitTerminal(taskId, 5).status()).isEqualTo("completed");
        verify(ragService).reindexArchived(eq(false), any(), eq(Set.of("doc-1")));
    }

    @Test
    void restoresLatestUnfinishedTaskWhenNoOtherCandidate() {
        String taskId = UUID.randomUUID().toString();
        stateBackend.save(new ReindexStateStore.PersistedTask(
                view(taskId, "reindex", "reindexing", 2, 1, 1, 0, "doc-1", null),
                false, Set.of("doc-1")));
        when(archive.isEnabled()).thenReturn(true);

        service = newService();

        assertThat(service.status(taskId).orElseThrow().status()).isEqualTo("interrupted");
        assertThatThrownBy(() -> service.submit("reindex", false))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("rag_task_resume");

        service.cancel(taskId);
    }

    @Test
    void autoResumesInterruptedTaskOnApplicationReady() throws Exception {
        String taskId = UUID.randomUUID().toString();
        ReindexStateStore stateStore = new ReindexStateStore(stateBackend);
        stateStore.save(new ReindexStateStore.PersistedTask(
                view(taskId, "rebuild", "reindexing", 3, 1, 1, 0, "doc-1", null),
                true, Set.of("doc-1")));

        when(archive.isEnabled()).thenReturn(true);
        when(ragService.reindexArchived(anyBoolean(), any(), any()))
                .thenReturn(new RagService.RebuildResult(3, 3, 0, false));

        service = newService();
        service.onApplicationReady();

        assertThat(awaitTerminal(taskId, 5).status()).isEqualTo("completed");
        // rebuild 已完成清空，续接时不再清空
        verify(ragService).reindexArchived(eq(false), any(), eq(Set.of("doc-1")));
    }

    @Test
    void cancelAbandonsInterruptedTaskAndReleasesLock() throws Exception {
        String taskId = UUID.randomUUID().toString();
        ReindexStateStore stateStore = new ReindexStateStore(stateBackend);
        stateStore.save(new ReindexStateStore.PersistedTask(
                view(taskId, "rebuild", "clearing", 3, 0, 0, 0, null, null),
                false, Set.of()));

        when(archive.isEnabled()).thenReturn(true);
        when(archive.listSummaries()).thenReturn(List.of(ArchivedDocumentSummary.of(document("doc-1"))));
        when(ragService.reindexArchived(anyBoolean(), any(), any()))
                .thenReturn(new RagService.RebuildResult(1, 1, 0, false));

        service = newService();

        ReindexTaskService.ReindexTaskView cancelled = service.cancel(taskId);
        assertThat(cancelled.status()).isEqualTo("cancelled");
        assertThat(service.status(taskId).orElseThrow().status()).isEqualTo("cancelled");

        ReindexTaskService.ReindexTaskView next = service.submit("reindex", false);
        assertThat(awaitTerminal(next.taskId(), 5).status()).isEqualTo("completed");
    }

    @Test
    void shutdownPersistsInterruptedSnapshotWithCompletedIds() throws Exception {
        when(archive.isEnabled()).thenReturn(true);
        when(archive.listSummaries()).thenReturn(List.of(ArchivedDocumentSummary.of(document("doc-1"))));

        CountDownLatch started = new CountDownLatch(1);
        CountDownLatch stopWorker = new CountDownLatch(1);
        when(ragService.reindexArchived(anyBoolean(), any(), any())).thenAnswer(invocation -> {
            ReindexListener listener = invocation.getArgument(1);
            listener.onProgress(new ReindexProgress(
                    ReindexProgress.Stage.REINDEXING, 1, 0, 0, 0, "doc-1", false));
            for (int i = 0; i < 5; i++) {
                listener.onDocumentFinished("doc-" + i, true);
            }
            started.countDown();
            // 故意忽略中断：模拟关停时卡在 IO、2 秒等待内无法退出的 worker
            while (stopWorker.getCount() > 0) {
                try {
                    stopWorker.await();
                } catch (InterruptedException e) {
                    // 忽略，继续存活
                }
            }
            return new RagService.RebuildResult(1, 1, 0, false);
        });

        service = newService();
        String taskId = service.submit("reindex", false).taskId();
        assertThat(started.await(5, TimeUnit.SECONDS)).isTrue();

        try {
            service.shutdown();

            // 关停时仍未终态：落盘 interrupted 快照，且检查点里的已完成 id 不得被清空
            ReindexStateStore.PersistedTask persisted = persistedTask(stateBackend, taskId);
            assertThat(persisted.view().status()).isEqualTo("interrupted");
            assertThat(persisted.completedDocumentIds())
                    .containsExactlyInAnyOrder("doc-0", "doc-1", "doc-2", "doc-3", "doc-4");

            // 模拟重启：同一状态后端上的新实例
            service = newService();
            ReindexTaskService.ReindexTaskView restored = service.status(taskId).orElseThrow();
            assertThat(restored.status()).isEqualTo("interrupted");
            assertThatThrownBy(() -> service.submit("reindex", false))
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining("rag_task_resume");

            service.cancel(taskId);
        } finally {
            stopWorker.countDown();
        }
    }

    @Test
    void shutdownKeepsTerminalSnapshotWhenWorkerFinishesDuringWait() throws Exception {
        when(archive.isEnabled()).thenReturn(true);
        when(archive.listSummaries()).thenReturn(List.of(ArchivedDocumentSummary.of(document("doc-1"))));

        CountDownLatch started = new CountDownLatch(1);
        when(ragService.reindexArchived(anyBoolean(), any(), any())).thenAnswer(invocation -> {
            ReindexListener listener = invocation.getArgument(1);
            listener.onProgress(new ReindexProgress(
                    ReindexProgress.Stage.REINDEXING, 1, 0, 0, 0, "doc-1", false));
            for (int i = 0; i < 3; i++) {
                listener.onDocumentFinished("doc-" + i, true);
            }
            started.countDown();
            try {
                Thread.sleep(30_000);
            } catch (InterruptedException e) {
                // 关停中断：worker 在 2 秒等待内完成
                listener.onProgress(new ReindexProgress(
                        ReindexProgress.Stage.COMPLETED, 3, 3, 3, 0, null, false));
            }
            return new RagService.RebuildResult(3, 3, 0, false);
        });

        service = newService();
        String taskId = service.submit("reindex", false).taskId();
        assertThat(started.await(5, TimeUnit.SECONDS)).isTrue();

        service.shutdown();

        // 等待期间任务已终态：不得再用 interrupted 覆盖，重启后也不提供续接
        ReindexStateStore.PersistedTask persisted = persistedTask(stateBackend, taskId);
        assertThat(persisted.view().status()).isEqualTo("completed");
        assertThat(persisted.completedDocumentIds())
                .containsExactlyInAnyOrder("doc-0", "doc-1", "doc-2");

        service = newService();
        assertThat(service.status(taskId).orElseThrow().status()).isEqualTo("completed");
        assertThat(service.hasRecoveredTask()).isFalse();
    }

    @Test
    void shutdownKeepsInterruptedSnapshotWhenWorkerFailsAfterInterrupt() throws Exception {
        when(archive.isEnabled()).thenReturn(true);
        when(archive.listSummaries()).thenReturn(List.of(ArchivedDocumentSummary.of(document("doc-1"))));

        CountDownLatch started = new CountDownLatch(1);
        when(ragService.reindexArchived(anyBoolean(), any(), any())).thenAnswer(invocation -> {
            ReindexListener listener = invocation.getArgument(1);
            listener.onProgress(new ReindexProgress(
                    ReindexProgress.Stage.REINDEXING, 1, 0, 0, 0, "doc-1", false));
            for (int i = 0; i < 5; i++) {
                listener.onDocumentFinished("doc-" + i, true);
            }
            started.countDown();
            try {
                Thread.sleep(30_000);
            } catch (InterruptedException e) {
                // 关停中断：worker 以异常响应（真实链路为挂起后写权限校验失败的 ReindexRevokedException）
                throw new ReindexRevokedException("写权限已撤销");
            }
            return new RagService.RebuildResult(5, 5, 0, false);
        });

        service = newService();
        String taskId = service.submit("reindex", false).taskId();
        assertThat(started.await(5, TimeUnit.SECONDS)).isTrue();

        service.shutdown();

        // 关停挂起后 worker 的 failed 终态不得覆盖 interrupted：检查点必须保持可续接
        ReindexStateStore.PersistedTask persisted = persistedTask(stateBackend, taskId);
        assertThat(persisted.view().status()).isEqualTo("interrupted");
        assertThat(persisted.completedDocumentIds())
                .containsExactlyInAnyOrder("doc-0", "doc-1", "doc-2", "doc-3", "doc-4");

        service = newService();
        assertThat(service.status(taskId).orElseThrow().status()).isEqualTo("interrupted");
        assertThat(service.hasRecoveredTask()).isTrue();
        service.cancel(taskId);
    }

    @Test
    void shutdownKeepsInterruptedSnapshotWhenWorkerAbortsAfterInterrupt() throws Exception {
        when(archive.isEnabled()).thenReturn(true);
        when(archive.listSummaries()).thenReturn(List.of(ArchivedDocumentSummary.of(document("doc-1"))));

        CountDownLatch started = new CountDownLatch(1);
        when(ragService.reindexArchived(anyBoolean(), any(), any())).thenAnswer(invocation -> {
            ReindexListener listener = invocation.getArgument(1);
            listener.onProgress(new ReindexProgress(
                    ReindexProgress.Stage.REINDEXING, 1, 0, 0, 0, "doc-1", false));
            for (int i = 0; i < 3; i++) {
                listener.onDocumentFinished("doc-" + i, true);
            }
            started.countDown();
            try {
                Thread.sleep(30_000);
            } catch (InterruptedException e) {
                // 关停中断：worker 以 aborted 阶段响应
                listener.onProgress(new ReindexProgress(
                        ReindexProgress.Stage.ABORTED, 3, 3, 2, 1, null, true));
            }
            return new RagService.RebuildResult(3, 2, 1, true);
        });

        service = newService();
        String taskId = service.submit("reindex", false).taskId();
        assertThat(started.await(5, TimeUnit.SECONDS)).isTrue();

        service.shutdown();

        // aborted 同 failed：关停中断导致的终态不得覆盖可续接的 interrupted 快照
        ReindexStateStore.PersistedTask persisted = persistedTask(stateBackend, taskId);
        assertThat(persisted.view().status()).isEqualTo("interrupted");
        assertThat(persisted.completedDocumentIds())
                .containsExactlyInAnyOrder("doc-0", "doc-1", "doc-2");

        service = newService();
        assertThat(service.status(taskId).orElseThrow().status()).isEqualTo("interrupted");
        service.cancel(taskId);
    }

    @Test
    void resumeAfterShutdownSuspendIsRejectedWithoutOrphanWorker() throws Exception {
        String taskId = UUID.randomUUID().toString();
        BlockingReindexStateBackend backend = new BlockingReindexStateBackend();
        new ReindexStateStore(backend).save(new ReindexStateStore.PersistedTask(
                view(taskId, "reindex", "reindexing", 2, 1, 1, 0, "doc-1", null),
                false, Set.of("doc-1")));
        when(archive.isEnabled()).thenReturn(true);
        when(ragService.reindexArchived(anyBoolean(), any(), any()))
                .thenReturn(new RagService.RebuildResult(2, 2, 0, false));

        service = new ReindexTaskService(ragService, archive, properties, qdrantProperties,
                new ReindexStateStore(backend), guard);

        // 关停线程先挂起任务并卡在落盘上：此时任务已被标记 suspendedForRestart
        backend.blockNextSave();
        Thread shutdown = new Thread(service::shutdown);
        shutdown.start();
        assertThat(backend.saveEntered.await(5, TimeUnit.SECONDS)).isTrue();

        AtomicReference<Throwable> resumeFailure = new AtomicReference<>();
        Thread resume = new Thread(() -> {
            try {
                service.resume(taskId);
            } catch (Throwable t) {
                resumeFailure.set(t);
            }
        });
        resume.start();

        backend.releaseSave();
        shutdown.join(5_000);
        resume.join(5_000);

        // 关停抢先后 resume 必须明确失败，不得在关停后启动无锁的孤儿 worker
        assertThat(resumeFailure.get())
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("关闭");
        verify(ragService, never()).reindexArchived(anyBoolean(), any(), any());
        assertThat(backend.find(taskId).view().status()).isEqualTo("interrupted");
    }

    @Test
    void recordsFailureWhenRebuildThrows() throws Exception {
        when(archive.isEnabled()).thenReturn(true);
        when(archive.listSummaries()).thenReturn(List.of(ArchivedDocumentSummary.of(document("doc-1"))));
        when(ragService.reindexArchived(anyBoolean(), any(), any()))
                .thenThrow(new IllegalStateException("embedding down"));

        service = newService();
        ReindexTaskService.ReindexTaskView submitted = service.submit("reindex", false);
        ReindexTaskService.ReindexTaskView failed = awaitTerminal(submitted.taskId(), 5);

        assertThat(failed.status()).isEqualTo("failed");
        assertThat(failed.error()).isEqualTo("embedding down");
        assertThat(failed.finishedAt()).isNotNull();
    }

    @Test
    void restoreExposesRecoveredTaskEvenWhenActivityLockHeldByOthers() throws Exception {
        String taskId = UUID.randomUUID().toString();
        stateBackend.save(new ReindexStateStore.PersistedTask(
                view(taskId, "reindex", "reindexing", 2, 1, 1, 0, "doc-1", null),
                false, Set.of("doc-1")));
        when(archive.isEnabled()).thenReturn(true);
        when(ragService.reindexArchived(anyBoolean(), any(), any()))
                .thenReturn(new RagService.RebuildResult(2, 2, 0, false));

        IndexActivityGuard guard = new IndexActivityGuard();
        IndexActivityGuard.Lease lease = guard.tryAcquire(IndexActivityGuard.SOURCES).orElseThrow();
        try {
            service = new ReindexTaskService(ragService, archive, properties, qdrantProperties,
                    new ReindexStateStore(stateBackend), guard);

            // 锁被目录导入占用：不占 runningTaskId / 不自称持锁，但任务必须对启动流程可见
            // （否则启动自动重切不会跳过，自动续接也没有重试入口）
            assertThat(service.hasRecoveredTask()).isTrue();
            assertThat(service.status(taskId).orElseThrow().status()).isEqualTo("interrupted");
            // 活动锁被占用时 resume 明确拒绝，而不是静默并发
            assertThatThrownBy(() -> service.resume(taskId))
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining("其他索引活动");
        } finally {
            guard.release(lease);
        }

        assertThat(service.resume(taskId).status()).isIn("queued", "reindexing", "completed");
        assertThat(awaitTerminal(taskId, 5).status()).isEqualTo("completed");
        verify(ragService).reindexArchived(eq(false), any(), eq(Set.of("doc-1")));
    }

    @Test
    void recoveredTaskFlagClearedAfterCancel() {
        String taskId = UUID.randomUUID().toString();
        stateBackend.save(new ReindexStateStore.PersistedTask(
                view(taskId, "reindex", "reindexing", 2, 1, 1, 0, "doc-1", null),
                false, Set.of("doc-1")));
        when(archive.isEnabled()).thenReturn(true);

        service = newService();
        assertThat(service.hasRecoveredTask()).isTrue();

        service.cancel(taskId);

        assertThat(service.hasRecoveredTask()).isFalse();
    }

    @Test
    void concurrentDuplicateResumeDoesNotReleaseWinnerLock() throws Exception {
        properties.getReindex().setStallTimeoutSeconds(1);
        properties.getReindex().setCheckIntervalSeconds(1);
        for (int round = 0; round < 3; round++) {
            String taskId = UUID.randomUUID().toString();
            InMemoryReindexStateBackend freshBackend = new InMemoryReindexStateBackend();
            freshBackend.save(new ReindexStateStore.PersistedTask(
                    view(taskId, "reindex", "reindexing", 1, 0, 0, 0, "doc-1", null),
                    false, Set.of()));
            IndexActivityGuard sharedGuard = new IndexActivityGuard();
            CountDownLatch workerEntered = new CountDownLatch(1);
            CountDownLatch releaseWorker = new CountDownLatch(1);
            AtomicInteger executions = new AtomicInteger();
            when(archive.isEnabled()).thenReturn(true);
            when(ragService.reindexArchived(anyBoolean(), any(), any())).thenAnswer(invocation -> {
                executions.incrementAndGet();
                workerEntered.countDown();
                releaseWorker.await(10, TimeUnit.SECONDS);
                return new RagService.RebuildResult(1, 1, 0, false);
            });
            ReindexTaskService concurrent = new ReindexTaskService(ragService, archive, properties,
                    qdrantProperties, new ReindexStateStore(freshBackend), sharedGuard);
            try {
                java.util.concurrent.CyclicBarrier barrier = new java.util.concurrent.CyclicBarrier(16);
                java.util.concurrent.atomic.AtomicInteger successes = new java.util.concurrent.atomic.AtomicInteger();
                java.util.concurrent.atomic.AtomicInteger rejected = new java.util.concurrent.atomic.AtomicInteger();
                List<Thread> threads = new java.util.ArrayList<>();
                for (int i = 0; i < 16; i++) {
                    Thread t = new Thread(() -> {
                        try {
                            barrier.await(5, TimeUnit.SECONDS);
                            concurrent.resume(taskId);
                            successes.incrementAndGet();
                        } catch (IllegalStateException e) {
                            rejected.incrementAndGet();
                        } catch (Exception e) {
                            throw new RuntimeException(e);
                        }
                    });
                    threads.add(t);
                    t.start();
                }
                for (Thread t : threads) {
                    t.join(10_000);
                }
                assertThat(workerEntered.await(5, TimeUnit.SECONDS)).isTrue();
                assertThat(successes.get()).isEqualTo(1);
                assertThat(executions.get()).isEqualTo(1);
                // 胜者执行期间活动锁必须仍由该任务持有（并发失败者不得释放）
                assertThat(sharedGuard.isHeldBy(IndexActivityGuard.reindex(taskId))).isTrue();
                // 看门狗不得被并发失败者致盲：停滞标记须能出现（runningTaskId 未被清除）
                long stalledDeadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(6);
                boolean stalledSeen = false;
                while (System.nanoTime() < stalledDeadline && !stalledSeen) {
                    stalledSeen = concurrent.status(taskId).orElseThrow().stalled();
                    if (!stalledSeen) {
                        Thread.sleep(100);
                    }
                }
                assertThat(stalledSeen).as("重复 resume 后看门狗仍应标记停滞").isTrue();
                releaseWorker.countDown();
                long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
                while (System.nanoTime() < deadline
                        && !"completed".equals(concurrent.status(taskId).orElseThrow().status())) {
                    Thread.sleep(50);
                }
                assertThat(concurrent.status(taskId).orElseThrow().status()).isEqualTo("completed");
            } finally {
                releaseWorker.countDown();
                concurrent.shutdown();
            }
        }
    }

    @Test
    void shutdownPreservesPendingCancelRequest() throws Exception {
        when(archive.isEnabled()).thenReturn(true);
        when(archive.listSummaries()).thenReturn(List.of(ArchivedDocumentSummary.of(document("doc-1"))));

        CountDownLatch started = new CountDownLatch(1);
        CountDownLatch stopWorker = new CountDownLatch(1);
        when(ragService.reindexArchived(anyBoolean(), any(), any())).thenAnswer(invocation -> {
            ReindexListener listener = invocation.getArgument(1);
            listener.onProgress(new ReindexProgress(
                    ReindexProgress.Stage.REINDEXING, 1, 0, 0, 0, "doc-1", false));
            started.countDown();
            while (stopWorker.getCount() > 0) {
                try {
                    stopWorker.await();
                } catch (InterruptedException e) {
                    // 忽略中断：让关停落盘 interrupted（携带 cancelRequested）
                }
            }
            return new RagService.RebuildResult(1, 1, 0, false);
        });

        service = newService();
        String taskId = service.submit("reindex", false).taskId();
        assertThat(started.await(5, TimeUnit.SECONDS)).isTrue();
        try {
            service.cancel(taskId);
            service.shutdown();

            service = newService();
            // 关停时已请求取消的意图不得丢失：恢复后应直接 cancelled 而非可续接的 interrupted
            assertThat(service.status(taskId).orElseThrow().status()).isEqualTo("cancelled");
        } finally {
            stopWorker.countDown();
        }
    }

    @Test
    void trimSkipsNonTerminalTaskAndKeepsCollectingLaterTerminalOnes() throws Exception {
        InMemoryReindexStateBackend backend = new InMemoryReindexStateBackend();
        backend.save(persisted("task-1", "completed"));
        backend.save(persisted("task-2", "completed"));
        backend.save(persisted("task-3", "interrupted"));
        for (int i = 4; i <= 23; i++) {
            backend.save(persisted("task-" + i, "completed"));
        }
        when(archive.isEnabled()).thenReturn(true);
        when(ragService.reindexArchived(anyBoolean(), any(), any()))
                .thenReturn(new RagService.RebuildResult(0, 0, 0, false));
        service = new ReindexTaskService(ragService, archive, properties, qdrantProperties,
                new ReindexStateStore(backend), guard);

        // excess=3：跳过非终态 task-3，继续删除其后的终态 task-4；保留窗口回到上限
        assertThat(backend.loadAll())
                .extracting(task -> task.view().taskId())
                .doesNotContain("task-1", "task-2", "task-4")
                .contains("task-3", "task-5");
        assertThat(service.status("task-3")).isPresent();
        assertThat(service.status("task-4")).isEmpty();

        // 窗口已满：取消 task-3 的这一轮不再删除；新任务触发下一轮 trim 时清理
        service.cancel("task-3");
        assertThat(service.status("task-3")).isPresent();

        ReindexTaskService.ReindexTaskView next = service.submit("reindex", false);
        assertThat(awaitTerminal(next.taskId(), 5).status()).isEqualTo("completed");
        assertThat(backend.loadAll())
                .extracting(task -> task.view().taskId())
                .doesNotContain("task-3");
    }

    @Test
    void trimProtectsRunningAndLatestUnfinishedTasks() {
        InMemoryReindexStateBackend backend = new InMemoryReindexStateBackend();
        ReindexStateStore store = new ReindexStateStore(backend);
        ReindexTaskRegistry registry = new ReindexTaskRegistry(store);

        ReindexTask running = new ReindexTask("running", "reindex", 1, guard, store, ignored -> {
        });
        registry.add(running);
        assertThat(registry.claimRunning("running")).isTrue();
        for (int i = 0; i < 20; i++) {
            registry.add(new ReindexTask(persisted("terminal-" + i, "completed"), guard, store,
                    ignored -> {
                    }));
        }
        ReindexTask latest = new ReindexTask("latest", "reindex", 1, guard, store, ignored -> {
        });
        registry.add(latest);

        registry.trim();

        // 22 → 20：跳过队首运行任务并继续删除其后的终态任务，窗口仍有界
        assertThat(registry.all()).hasSize(ReindexTaskRegistry.MAX_RETAINED_TASKS);
        assertThat(registry.get("running")).isSameAs(running);
        assertThat(registry.get("latest")).isSameAs(latest);
        assertThat(registry.get("terminal-0")).isNull();
        assertThat(registry.get("terminal-1")).isNull();
        assertThat(registry.get("terminal-2")).isNotNull();
    }

    @Test
    void releaseRunningDoesNotClearNewlyClaimedTask() throws Exception {
        ReindexTaskRegistry registry = new ReindexTaskRegistry(new ReindexStateStore(stateBackend));
        AtomicReference<String> markerState = new AtomicReference<>("old");
        CountDownLatch checked = new CountDownLatch(1);
        CountDownLatch proceed = new CountDownLatch(1);
        @SuppressWarnings("unchecked")
        AtomicReference<String> marker = mock(AtomicReference.class);
        when(marker.get()).thenAnswer(invocation -> {
            // 旧实现：先读取判断，再置空；读取后暂停，模拟被抢占
            String seen = markerState.get();
            checked.countDown();
            assertThat(proceed.await(5, TimeUnit.SECONDS)).isTrue();
            return seen;
        });
        when(marker.compareAndSet(any(), any())).thenAnswer(invocation ->
                markerState.compareAndSet(invocation.getArgument(0), invocation.getArgument(1)));
        doAnswer(invocation -> {
            markerState.set(invocation.getArgument(0));
            return null;
        }).when(marker).set(any());
        Field field = ReindexTaskRegistry.class.getDeclaredField("runningTaskId");
        field.setAccessible(true);
        field.set(registry, marker);

        CountDownLatch finished = new CountDownLatch(1);
        Thread releaser = new Thread(() -> {
            registry.releaseRunning("old");
            finished.countDown();
        });
        releaser.start();
        while (checked.getCount() > 0 && finished.getCount() > 0) {
            Thread.sleep(5);
        }
        if (checked.getCount() == 0) {
            // 旧实现已通过检查但尚未置空：另一线程先置空，随后新任务认领
            markerState.set(null);
        }
        assertThat(registry.claimRunning("new")).isTrue();
        proceed.countDown();
        releaser.join(5_000);

        assertThat(markerState.get())
                .as("旧任务的释放不得清掉新任务的运行标记")
                .isEqualTo("new");
    }

    @Test
    void abandonDoesNotCancelTaskClaimedByResume() throws Exception {
        ReindexTask task = new ReindexTask("task-race", "reindex", 0, guard,
                new ReindexStateStore(stateBackend), ignored -> {
                });
        task.markInterrupted();

        CountDownLatch resumeClaimed = new CountDownLatch(1);
        CountDownLatch releaseResume = new CountDownLatch(1);
        Thread resume = new Thread(() -> {
            synchronized (task) {
                assertThat(task.beginResume()).isNotNull();
                resumeClaimed.countDown();
                try {
                    releaseResume.await(5, TimeUnit.SECONDS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }
        });
        AtomicReference<Boolean> abandoned = new AtomicReference<>();
        Thread cancel = new Thread(() -> abandoned.set(task.abandon()));
        try {
            resume.start();
            assertThat(resumeClaimed.await(5, TimeUnit.SECONDS)).isTrue();
            cancel.start();
            awaitThreadState(cancel, Thread.State.BLOCKED, 5);
            releaseResume.countDown();
            cancel.join(5_000);

            // resume 已把任务认领为 queued：abandon 不得把它置为 cancelled
            assertThat(abandoned.get()).isFalse();
            assertThat(task.isTerminal()).isFalse();
            assertThat(task.snapshot().status()).isEqualTo("queued");
        } finally {
            releaseResume.countDown();
            resume.join(5_000);
            cancel.join(5_000);
        }
    }

    @Test
    void unreadableStateRejectsOperationsUntilReloadSucceeds() {
        String taskId = UUID.randomUUID().toString();
        FlakyLoadReindexStateBackend backend = new FlakyLoadReindexStateBackend();
        backend.save(new ReindexStateStore.PersistedTask(
                view(taskId, "reindex", "reindexing", 2, 1, 1, 0, "doc-1", null),
                false, Set.of("doc-1")));
        when(archive.isEnabled()).thenReturn(true);

        service = new ReindexTaskService(ragService, archive, properties, qdrantProperties,
                new ReindexStateStore(backend), guard);

        // 状态不可读：保守认为有任务待恢复，任务操作一律明确拒绝
        assertThat(service.hasRecoveredTask()).isTrue();
        assertThatThrownBy(() -> service.status(taskId))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("不可读");
        assertThatThrownBy(() -> service.submit("reindex", false))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("不可读");
        assertThatThrownBy(() -> service.resume(taskId))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("不可读");
        assertThatThrownBy(() -> service.cancel(taskId))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("不可读");

        // 后台重试成功：恢复任务并清除标志，无需重启
        backend.recover();
        service.reloadStateIfUnreadable();

        assertThat(service.status(taskId).orElseThrow().status()).isEqualTo("interrupted");
        assertThat(service.hasRecoveredTask()).isTrue();
        service.cancel(taskId);
        assertThat(service.status(taskId).orElseThrow().status()).isEqualTo("cancelled");
    }

    @Test
    void trimRetriesFailedDeleteOnNextRoundAndRemovesEntryOnlyAfterSuccess() {
        when(archive.isEnabled()).thenReturn(true);
        FlakyDeleteReindexStateBackend backend = new FlakyDeleteReindexStateBackend();
        backend.save(persisted("task-1", "completed"));
        for (int i = 2; i <= 20; i++) {
            backend.save(persisted("task-" + i, "completed"));
        }
        backend.save(persisted("task-21", "interrupted"));
        service = new ReindexTaskService(ragService, archive, properties, qdrantProperties,
                new ReindexStateStore(backend), guard);

        // 构造时 trim 删除 task-1 失败：后端仍有记录，内存条目保留待下轮重试
        assertThat(backend.contains("task-1")).isTrue();
        assertThat(service.status("task-1")).isPresent();

        // 取消 interrupted 任务触发下一轮 trim：重试成功后才摘除内存条目
        service.cancel("task-21");

        assertThat(backend.contains("task-1")).isFalse();
        assertThat(service.status("task-1")).isEmpty();
    }

    private void awaitTerminalMemoryReleased(String taskId, int seconds) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(seconds);
        while (System.nanoTime() < deadline) {
            if (service.retainedCompletedDocumentIds(taskId).isEmpty()
                    && !service.retainsWorkerReferences(taskId)) {
                return;
            }
            Thread.sleep(10);
        }
        throw new AssertionError("终态任务未释放已完成集合/worker 引用: " + taskId);
    }

    private void awaitLeaseReleased(int seconds) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(seconds);
        while (guard.owner().isPresent() && System.nanoTime() < deadline) {
            Thread.sleep(10);
        }
        assertThat(guard.owner()).isEmpty();
    }

    private ReindexTaskService.ReindexTaskView awaitTerminal(String taskId, int seconds)
            throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(seconds);
        while (System.nanoTime() < deadline) {
            ReindexTaskService.ReindexTaskView view = service.status(taskId).orElseThrow();
            if (TERMINAL.contains(view.status())) {
                return view;
            }
            Thread.sleep(10);
        }
        throw new AssertionError("重建任务未在 " + seconds + " 秒内结束: " + taskId);
    }

    private ReindexTaskService.ReindexTaskView awaitRevoked(String taskId, int seconds)
            throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(seconds);
        while (System.nanoTime() < deadline) {
            ReindexTaskService.ReindexTaskView view = service.status(taskId).orElseThrow();
            if (view.revoked() && view.lockReleaseAt() != null) {
                return view;
            }
            Thread.sleep(10);
        }
        throw new AssertionError("重建任务未在 " + seconds + " 秒内进入撤销宽限期: " + taskId);
    }

    private ReindexTaskService.ReindexTaskView submitEventually(int seconds) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(seconds);
        while (System.nanoTime() < deadline) {
            try {
                return service.submit("reindex", false);
            } catch (IllegalStateException e) {
                Thread.sleep(20);
            }
        }
        throw new AssertionError("重建任务锁未在 " + seconds + " 秒内释放");
    }

    private static void awaitThreadState(Thread thread, Thread.State state, int seconds)
            throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(seconds);
        while (System.nanoTime() < deadline) {
            if (thread.getState() == state) {
                return;
            }
            Thread.sleep(5);
        }
        throw new AssertionError(
                "线程未在 " + seconds + " 秒内进入 " + state + ": " + thread.getName());
    }

    private static ReindexStateStore.PersistedTask persistedTask(
            InMemoryReindexStateBackend backend, String taskId) {
        return backend.loadAll().stream()
                .filter(task -> task.view().taskId().equals(taskId))
                .findFirst()
                .orElseThrow();
    }

    private ReindexTaskService.ReindexTaskView awaitStalled(String taskId, int seconds)
            throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(seconds);
        while (System.nanoTime() < deadline) {
            ReindexTaskService.ReindexTaskView view = service.status(taskId).orElseThrow();
            if (view.stalled()) {
                return view;
            }
            Thread.sleep(10);
        }
        throw new AssertionError("重建任务未在 " + seconds + " 秒内标记为 stalled: " + taskId);
    }

    private static ReindexStateStore.PersistedTask awaitPersistedStatus(
            BlockingReindexStateBackend backend, String taskId, String status, int seconds)
            throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(seconds);
        while (System.nanoTime() < deadline) {
            ReindexStateStore.PersistedTask task = backend.find(taskId);
            if (task != null && status.equals(task.view().status())) {
                return task;
            }
            Thread.sleep(10);
        }
        throw new AssertionError("落盘状态未在 " + seconds + " 秒内变为 " + status + ": " + taskId);
    }

    private static ArchivedDocument document(String documentId) {
        return new ArchivedDocument(documentId, "正文", Map.of("source", "test"), "sig", "t");
    }

    private static ReindexStateStore.PersistedTask persisted(String taskId, String status) {
        boolean terminal = TERMINAL.contains(status);
        String now = Instant.now().toString();
        return new ReindexStateStore.PersistedTask(
                view(taskId, "reindex", status, 1, terminal ? 1 : 0, terminal ? 1 : 0, 0,
                        null, terminal ? now : null),
                false, Set.of());
    }

    /**
     * 计数版内存后端：统计 {@link #save} 调用次数，用于验证检查点节流。
     */
    private static final class CountingReindexStateBackend implements ReindexStateBackend {

        private final InMemoryReindexStateBackend delegate = new InMemoryReindexStateBackend();
        private final AtomicInteger saves = new AtomicInteger();

        @Override
        public List<ReindexStateStore.PersistedTask> loadAll() {
            return delegate.loadAll();
        }

        @Override
        public void save(ReindexStateStore.PersistedTask task) {
            saves.incrementAndGet();
            delegate.save(task);
        }

        @Override
        public void delete(String taskId) {
            delegate.delete(taskId);
        }

        @Override
        public String location() {
            return "memory-counting";
        }
    }

    /**
     * 首次 delete 失败的内存后端：用于验证 trim 失败保留条目、下轮重试成功后摘除。
     */
    private static final class FlakyDeleteReindexStateBackend implements ReindexStateBackend {

        private final InMemoryReindexStateBackend delegate = new InMemoryReindexStateBackend();
        private final AtomicInteger remainingFailures = new AtomicInteger(1);

        @Override
        public List<ReindexStateStore.PersistedTask> loadAll() {
            return delegate.loadAll();
        }

        @Override
        public void save(ReindexStateStore.PersistedTask task) {
            delegate.save(task);
        }

        @Override
        public void delete(String taskId) {
            if (remainingFailures.getAndUpdate(n -> Math.max(0, n - 1)) > 0) {
                throw new IllegalStateException("transient delete failure");
            }
            delegate.delete(taskId);
        }

        @Override
        public String location() {
            return "memory-flaky-delete";
        }

        boolean contains(String taskId) {
            return delegate.loadAll().stream()
                    .anyMatch(task -> task.view().taskId().equals(taskId));
        }
    }

    /**
     * loadAll 可控失败的内存后端：验证“状态不可读”标志、操作拒绝与后台重载恢复。
     */
    private static final class FlakyLoadReindexStateBackend implements ReindexStateBackend {

        private final InMemoryReindexStateBackend delegate = new InMemoryReindexStateBackend();
        private final AtomicBoolean failing = new AtomicBoolean(true);

        void recover() {
            failing.set(false);
        }

        @Override
        public List<ReindexStateStore.PersistedTask> loadAll() {
            if (failing.get()) {
                throw new IllegalStateException("状态后端不可用");
            }
            return delegate.loadAll();
        }

        @Override
        public void save(ReindexStateStore.PersistedTask task) {
            delegate.save(task);
        }

        @Override
        public void delete(String taskId) {
            delegate.delete(taskId);
        }

        @Override
        public String location() {
            return "memory-flaky-load";
        }
    }

    /**
     * 可阻塞的内存后端：{@link #blockNextSave()} 后下一次 save 停在闩锁上，
     * 用于验证落盘期间不占用任务监视器。
     */
    private static final class BlockingReindexStateBackend implements ReindexStateBackend {

        private final InMemoryReindexStateBackend delegate = new InMemoryReindexStateBackend();
        private final CountDownLatch saveEntered = new CountDownLatch(1);
        private final CountDownLatch releaseSave = new CountDownLatch(1);
        private final AtomicBoolean blockNextSave = new AtomicBoolean();

        void blockNextSave() {
            blockNextSave.set(true);
        }

        void releaseSave() {
            releaseSave.countDown();
        }

        @Override
        public List<ReindexStateStore.PersistedTask> loadAll() {
            return delegate.loadAll();
        }

        @Override
        public void save(ReindexStateStore.PersistedTask task) {
            if (blockNextSave.compareAndSet(true, false)) {
                saveEntered.countDown();
                try {
                    assertThat(releaseSave.await(10, TimeUnit.SECONDS)).isTrue();
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }
            delegate.save(task);
        }

        @Override
        public void delete(String taskId) {
            delegate.delete(taskId);
        }

        @Override
        public String location() {
            return "memory-blocking";
        }

        ReindexStateStore.PersistedTask find(String taskId) {
            return delegate.loadAll().stream()
                    .filter(task -> task.view().taskId().equals(taskId))
                    .findFirst()
                    .orElse(null);
        }
    }

    private static ReindexTaskService.ReindexTaskView revokedView(String taskId) {
        String now = Instant.now().toString();
        return new ReindexTaskService.ReindexTaskView(taskId, "reindex", "reindexing", 1, 0,
                0, 0, 0, null, now, false, false, now, null, false, null, true, null);
    }

    private static ReindexTaskService.ReindexTaskView view(String taskId, String mode, String status,
            int total, int processed, int succeeded, int failed, String currentDocumentId,
            String finishedAt) {
        String now = Instant.now().toString();
        int percent = total <= 0 ? 0 : (int) Math.round(processed * 100.0 / total);
        return new ReindexTaskService.ReindexTaskView(taskId, mode, status, total, processed,
                succeeded, failed, percent, currentDocumentId, now, false, false, now, finishedAt,
                false, null, false, null);
    }
}
