package com.smallrag.ragmcp.rag.reindex;

import com.smallrag.ragmcp.rag.IndexActivityGuard;
import com.smallrag.ragmcp.rag.RagService;

import com.smallrag.ragmcp.rag.archive.ArchivedDocumentSummary;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * ReindexTaskService 的Recovery主题测试，共享基类见 {@link ReindexTaskServiceTestSupport}。
 *
 * @author zjk
 */
class ReindexTaskServiceRecoveryTest extends ReindexTaskServiceTestSupport {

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
    void beginResumeRefusesRevokedOrCancelledTask() {
        ReindexTask cancelled = new ReindexTask("task-cancel", "reindex", 0, guard,
                new ReindexStateStore(stateBackend), ignored -> {
                });
        cancelled.markInterrupted();
        cancelled.requestCancel();
        // 取消是单向意图：续接不得静默清除
        assertThat(cancelled.beginResume()).isNull();

        ReindexTask revoked = new ReindexTask("task-revoke", "reindex", 0, guard,
                new ReindexStateStore(stateBackend), ignored -> {
                });
        revoked.markInterrupted();
        assertThat(revoked.revoke("hard timeout")).isTrue();
        // 撤销写权限后不得借续接重新获得写资格
        assertThat(revoked.beginResume()).isNull();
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
    void unreadableStateRejectsOperationsUntilReloadSucceeds() {
        String taskId = UUID.randomUUID().toString();
        // 本用例只验证“不可读 → 拒绝操作 → 恢复可读”，自动续接由下一个用例覆盖
        properties.getReindex().setResumeOnStartup(false);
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
    void successfulReloadAfterUnreadableStateAutoResumesPendingTask() {
        String taskId = UUID.randomUUID().toString();
        FlakyLoadReindexStateBackend backend = new FlakyLoadReindexStateBackend();
        backend.save(new ReindexStateStore.PersistedTask(
                view(taskId, "reindex", "reindexing", 2, 1, 1, 0, "doc-1", null),
                false, Set.of("doc-1")));
        when(archive.isEnabled()).thenReturn(true);

        service = new ReindexTaskService(ragService, archive, properties, qdrantProperties,
                new ReindexStateStore(backend), guard);

        // 启动时状态不可读：ApplicationReady 的自动续接没有机会执行
        assertThat(service.hasRecoveredTask()).isTrue();

        backend.recover();
        service.reloadStateIfUnreadable();

        // 恢复可读后补一次自动续接（resumeOnStartup 默认 true），不再停在 interrupted
        assertThat(service.status(taskId).orElseThrow().status()).isNotEqualTo("interrupted");
    }
}
