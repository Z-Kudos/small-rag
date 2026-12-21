package com.smallrag.ragmcp.rag.reindex;

import com.smallrag.ragmcp.rag.IndexActivityGuard;
import com.smallrag.ragmcp.rag.RagService;

import com.smallrag.ragmcp.rag.archive.ArchivedDocumentSummary;
import com.smallrag.ragmcp.rag.vectorstore.CleanupResult;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * ReindexTaskService 的Lifecycle主题测试，共享基类见 {@link ReindexTaskServiceTestSupport}。
 *
 * @author zjk
 */
class ReindexTaskServiceLifecycleTest extends ReindexTaskServiceTestSupport {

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
    void submitAndCancelAfterShutdownAreRejected() {
        when(archive.isEnabled()).thenReturn(true);
        when(archive.listSummaries()).thenReturn(List.of(ArchivedDocumentSummary.of(document("doc-1"))));
        service = newService();
        service.shutdown();

        // 与 resume() 同一拒绝语义：关停后不得再启动无人看门狗的任务或改写快照
        assertThatThrownBy(() -> service.submit("reindex", false))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("关闭");
        assertThatThrownBy(() -> service.cancel(null))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("关闭");
        service = null;
    }

    @Test
    void submitCannotStartWorkerAfterShutdownBegan() throws Exception {
        when(archive.isEnabled()).thenReturn(true);
        when(archive.listSummaries()).thenReturn(
                List.of(ArchivedDocumentSummary.of(document("doc-1"))));
        AtomicBoolean shutdownReturned = new AtomicBoolean();
        AtomicBoolean workerRanAfterShutdown = new AtomicBoolean();
        CountDownLatch workerRan = new CountDownLatch(1);
        when(ragService.reindexArchived(anyBoolean(), any(), any())).thenAnswer(invocation -> {
            if (shutdownReturned.get()) {
                workerRanAfterShutdown.set(true);
            }
            workerRan.countDown();
            return new RagService.RebuildResult(1, 1, 0, false);
        });
        CountDownLatch acquireEntered = new CountDownLatch(1);
        CountDownLatch releaseAcquire = new CountDownLatch(1);
        IndexActivityGuard blocking = new IndexActivityGuard() {
            @Override
            public java.util.Optional<IndexActivityGuard.Lease> tryAcquire(String label) {
                acquireEntered.countDown();
                try {
                    releaseAcquire.await(5, TimeUnit.SECONDS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
                return super.tryAcquire(label);
            }
        };
        service = new ReindexTaskService(ragService, archive, properties, qdrantProperties,
                new ReindexStateStore(stateBackend), blocking);

        AtomicReference<Throwable> submitFailure = new AtomicReference<>();
        Thread submit = new Thread(() -> {
            try {
                service.submit("reindex", false);
            } catch (Throwable t) {
                submitFailure.set(t);
            }
        });
        submit.start();
        assertThat(acquireEntered.await(5, TimeUnit.SECONDS)).isTrue();

        Thread shutdown = new Thread(() -> {
            service.shutdown();
            shutdownReturned.set(true);
        });
        shutdown.start();
        // 修复后 shutdown 与 submit 的登记/启动互斥，只能等 worker 启动后继续；
        // 旧实现会在检查与启动之间完成整个关停。
        shutdown.join(500);

        releaseAcquire.countDown();
        submit.join(5_000);
        shutdown.join(5_000);

        assertThat(workerRan.await(5, TimeUnit.SECONDS)).isTrue();
        assertThat(submitFailure.get()).isNull();
        // 区分度：旧实现里 shutdown 先返回，worker 随后才启动（没有看门狗/宽限期管理）
        assertThat(workerRanAfterShutdown).isFalse();
        service = null;
    }

    @Test
    void busyMessageForTerminalRevokedOwnerSaysFinished() {
        String taskId = UUID.randomUUID().toString();
        String now = java.time.Instant.now().toString();
        stateBackend.save(new ReindexStateStore.PersistedTask(
                new ReindexTaskService.ReindexTaskView(taskId, "reindex", "failed", 1, 1, 0, 1,
                        100, null, now, false, true, now, now, false, "看门狗：硬超时", true, null),
                false, Set.of()));
        when(archive.isEnabled()).thenReturn(true);
        when(archive.listSummaries()).thenReturn(List.of(ArchivedDocumentSummary.of(document("doc-1"))));
        IndexActivityGuard.Lease lease =
                guard.tryAcquire(IndexActivityGuard.reindex(taskId)).orElseThrow();
        try {
            service = newService();

            // 终态 + revoked 的 owner 不能再提示“正在执行”（用户会等一个已结束的任务）
            assertThatThrownBy(() -> service.submit("reindex", false))
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining("已结束")
                    .hasMessageContaining("failed");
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
    void shutdownDoesNotWaitForInterruptedTaskWithoutWorker() throws Exception {
        String taskId = UUID.randomUUID().toString();
        stateBackend.save(new ReindexStateStore.PersistedTask(
                view(taskId, "reindex", "reindexing", 2, 1, 1, 0, "doc-1", null),
                false, Set.of("doc-1")));
        when(archive.isEnabled()).thenReturn(true);
        service = newService();
        assertThat(service.hasRecoveredTask()).isTrue();

        // 以完成闩锁观测关停返回、代替墙钟elapsed 比较（F-9-7）：无 worker 的 interrupted
        // 任务不应空等 awaitTerminal——若误等，闩锁只能在 SHUTDOWN_WAIT_MS 后触发；
        // 界限仍绑定该常量（awaitTerminal 内部用 System.nanoTime，无注入时钟点，
        // 彻底去时间化需改生产代码，不在测试侧范围）。返回后另以落盘状态锁定真实不变式。
        // T5 复核 M1：等待界取常量的一半留余量——正确路径毫秒级返回；回归为无条件
        // awaitTerminal 时即使调度抖动也必然越过半个界，避免在期满边缘假绿。
        CountDownLatch shutdownDone = new CountDownLatch(1);
        Thread shutdownThread = new Thread(() -> {
            service.shutdown();
            shutdownDone.countDown();
        }, "test-shutdown-no-worker");
        shutdownThread.start();
        assertThat(shutdownDone.await(ReindexTaskService.SHUTDOWN_WAIT_MS / 2, TimeUnit.MILLISECONDS))
                .as("无 worker 任务的关停不得等待 SHUTDOWN_WAIT_MS")
                .isTrue();
        shutdownThread.join(5_000);
        assertThat(shutdownThread.isAlive()).isFalse();

        // 真实不变式：关停落盘 interrupted 快照且保留检查点（不是等到终态）
        ReindexStateStore.PersistedTask persisted = persistedTask(stateBackend, taskId);
        assertThat(persisted.view().status()).isEqualTo("interrupted");
        assertThat(persisted.completedDocumentIds()).containsExactly("doc-1");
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
        // 初始 1 次 + 每 20 篇检查点 2 次 + 终态 1 次；下界保证检查点真的发生，
        // 上界远小于逐篇落盘（52），不因一次时间节流或 CI 抖动而越界
        assertThat(countingBackend.saves.get()).isBetween(3, 10);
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
            // 放行后以撤销异常收尾（F-9-8）：旧 worker 的 fail() 在挂起视图下仍写
            // interrupted；若改为正常返回，finish() 的 completed 会覆盖已落盘的
            // interrupted，把“重启后状态”变成执行顺序相关的断言
            throw new ReindexRevokedException("关停后写权限已撤销");
        });

        service = newService();
        String taskId = service.submit("reindex", false).taskId();
        assertThat(started.await(5, TimeUnit.SECONDS)).isTrue();

        try {
            service.shutdown();

            // worker 仍被阻塞（stopWorker 未放行）：关停不得释放活动租约，须保留至 worker 退出
            assertThat(guard.owner()).contains(IndexActivityGuard.reindex(taskId));

            // 关停时仍未终态：落盘 interrupted 快照，且检查点里的已完成 id 不得被清空
            ReindexStateStore.PersistedTask persisted = persistedTask(stateBackend, taskId);
            assertThat(persisted.view().status()).isEqualTo("interrupted");
            assertThat(persisted.completedDocumentIds())
                    .containsExactlyInAnyOrder("doc-0", "doc-1", "doc-2", "doc-3", "doc-4");

            // 模拟真实重启（F-9-8）：先让旧 worker 退出并释放租约（其 finally 是关停保留
            // 租约的最终释放者），再在同一后端上构造新实例——旧进程在真实重启中已不存在，
            // 不允许旧 worker 在新实例断言之后把终态迟到写回共享后端
            stopWorker.countDown();
            awaitLeaseReleased(5);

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
            // 放行后以撤销异常收尾（F-9-8，同 shutdownPersistsInterruptedSnapshotWithCompletedIds）：
            // 挂起视图下 fail() 仍写 interrupted 快照，保留 cancelRequested 语义
            throw new ReindexRevokedException("关停后写权限已撤销");
        });

        service = newService();
        String taskId = service.submit("reindex", false).taskId();
        assertThat(started.await(5, TimeUnit.SECONDS)).isTrue();
        try {
            service.cancel(taskId);
            service.shutdown();

            // 模拟真实重启（F-9-8）：旧 worker 退出并释放租约后再构造新实例，
            // 避免其迟到终态写回共享后端干扰恢复断言
            stopWorker.countDown();
            awaitLeaseReleased(5);

            service = newService();
            // 关停时已请求取消的意图不得丢失：恢复后应直接 cancelled 而非可续接的 interrupted
            assertThat(service.status(taskId).orElseThrow().status()).isEqualTo("cancelled");
        } finally {
            stopWorker.countDown();
        }
    }

    @Test
    void shutdownKeepsLeaseWhileWorkerBlockedInCleanupOrphans() throws Exception {
        when(archive.isEnabled()).thenReturn(true);
        when(archive.listSummaries()).thenReturn(List.of(ArchivedDocumentSummary.of(document("doc-1"))));

        CountDownLatch cleanupEntered = new CountDownLatch(1);
        CountDownLatch releaseCleanup = new CountDownLatch(1);
        when(ragService.reindexArchived(eq(true), any(), any())).thenAnswer(invocation -> {
            ReindexListener listener = invocation.getArgument(1);
            // 真实重建在返回前已发出 COMPLETED：任务终态先于 cleanupOrphans 置位
            listener.onProgress(new ReindexProgress(
                    ReindexProgress.Stage.COMPLETED, 1, 1, 1, 0, null, false));
            return new RagService.RebuildResult(1, 1, 0, false);
        });
        when(ragService.cleanupOrphans()).thenAnswer(invocation -> {
            cleanupEntered.countDown();
            assertThat(releaseCleanup.await(10, TimeUnit.SECONDS)).isTrue();
            return new CleanupResult(1, 0, 0);
        });

        service = newService();
        String taskId = service.submit("rebuild", true).taskId();
        try {
            assertThat(cleanupEntered.await(5, TimeUnit.SECONDS)).isTrue();
            // 终态已置位，但 worker 仍在 cleanupOrphans 内：关停不得提前释放活动租约，
            // 否则孤儿清理会在无锁状态下与并发写入交错（可能误删刚写入的父块）
            assertThat(service.status(taskId).orElseThrow().status()).isEqualTo("completed");
            service.shutdown();

            assertThat(guard.owner()).contains(IndexActivityGuard.reindex(taskId));
            assertThat(guard.tryAcquire("shutdown-probe")).isEmpty();
        } finally {
            releaseCleanup.countDown();
        }

        // 放行 worker：其 finally（在 cleanupOrphans 之后）释放租约
        awaitLeaseReleased(5);
        service = null;
    }
}
