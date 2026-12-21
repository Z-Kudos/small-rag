package com.smallrag.ragmcp.rag.reindex;

import com.smallrag.ragmcp.rag.IndexActivityGuard;
import com.smallrag.ragmcp.rag.RagService;

import com.smallrag.ragmcp.rag.archive.ArchivedDocumentSummary;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.when;

/**
 * ReindexTaskService 的Watchdog主题测试，共享基类见 {@link ReindexTaskServiceTestSupport}。
 *
 * @author zjk
 */
class ReindexTaskServiceWatchdogTest extends ReindexTaskServiceTestSupport {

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
        // 注：不在终态视图上断言 lockReleaseAt——慢 CI 下 worker 可能晚于 join 超时退出，
        // 宽限期调度会先写入该时间戳，与立即读取竞争（F-9-7）；改为锁释放完成后的
        // 状态回读（最终必须为 null），见下方第二任务完成后的断言。

        // 锁已释放：仍可在同一实例上提交新任务
        doReturn(new RagService.RebuildResult(0, 0, 0, false))
                .when(ragService).reindexArchived(anyBoolean(), any(), any());
        ReindexTaskService.ReindexTaskView second = submitEventually(10);
        assertThat(awaitTerminal(second.taskId(), 5).status()).isEqualTo("completed");
        // 状态式断言：锁已交接（submitEventually 成功）后，旧任务的宽限期时间戳必须已清零
        assertThat(service.status(submitted.taskId()).orElseThrow().lockReleaseAt()).isNull();
    }

    @Test
    void hardTimeoutKeepsLockUntilCapturedWorkerExitsEvenAfterTerminalMemoryRelease()
            throws Exception {
        properties.getReindex().setStallTimeoutSeconds(1);
        properties.getReindex().setHardTimeoutSeconds(2);
        properties.getReindex().setCheckIntervalSeconds(1);
        properties.getReindex().setJoinTimeoutSeconds(2);
        // 宽限期取大值：join 超时后 lockReleaseAt 会一直保留，便于断言“没有提前释放”
        properties.getReindex().setRecoveryGraceSeconds(30);
        when(archive.isEnabled()).thenReturn(true);
        when(archive.listSummaries()).thenReturn(List.of(ArchivedDocumentSummary.of(document("doc-1"))));

        CountDownLatch started = new CountDownLatch(1);
        CountDownLatch finishWorker = new CountDownLatch(1);
        when(ragService.reindexArchived(anyBoolean(), any(), any())).thenAnswer(invocation -> {
            ReindexListener listener = invocation.getArgument(1);
            listener.onProgress(new ReindexProgress(
                    ReindexProgress.Stage.REINDEXING, 1, 0, 0, 0, "doc-1", false));
            started.countDown();
            try {
                Thread.sleep(60_000);
            } catch (InterruptedException e) {
                // 看门狗撤销并中断：先 markTerminal（落盘后会清空 worker 引用），
                // 再模拟收尾工作在真正退出前继续存活
                listener.onProgress(new ReindexProgress(
                        ReindexProgress.Stage.COMPLETED, 1, 1, 1, 0, null, false));
                while (finishWorker.getCount() > 0) {
                    try {
                        finishWorker.await(1, TimeUnit.SECONDS);
                    } catch (InterruptedException ignored) {
                        // 收尾阶段忽略中断，保持线程存活
                    }
                }
            }
            return new RagService.RebuildResult(1, 1, 0, false);
        });

        service = newService();
        ReindexTaskService.ReindexTaskView submitted = service.submit("reindex", false);
        assertThat(started.await(5, TimeUnit.SECONDS)).isTrue();
        try {
            // 终态已落盘、worker 引用已被释放，但线程仍存活：join 超时后必须进入宽限期，
            // 而不是把“引用为 null”当成线程已退出并提前释放任务锁
            ReindexTaskService.ReindexTaskView revoked = awaitRevoked(submitted.taskId(), 8);
            assertThat(revoked.status()).isEqualTo("failed");
            assertThat(guard.owner()).isPresent();
        } finally {
            finishWorker.countDown();
        }
        awaitLeaseReleased(10);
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

        try {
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
            // 宽限期时间戳在强制释放后必须被清零（与上邻用例共同锁定 markLockReleased）
            assertThat(service.status(first.taskId()).orElseThrow().lockReleaseAt()).isNull();
        } finally {
            // worker 循环刻意忽略中断：断言失败时也必须放行，否则线程永远空转
            releaseFirst.set(true);
        }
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
                AtomicReference<Throwable> threadFailure = new AtomicReference<>();
                for (int i = 0; i < 16; i++) {
                    Thread t = new Thread(() -> {
                        try {
                            barrier.await(5, TimeUnit.SECONDS);
                            concurrent.resume(taskId);
                            successes.incrementAndGet();
                        } catch (IllegalStateException e) {
                            rejected.incrementAndGet();
                        } catch (Throwable e) {
                            threadFailure.compareAndSet(null, e);
                        }
                    });
                    threads.add(t);
                    t.start();
                }
                for (Thread t : threads) {
                    t.join(10_000);
                }
                assertThat(threadFailure.get()).as("并发线程不得静默失败").isNull();
                assertThat(workerEntered.await(5, TimeUnit.SECONDS)).isTrue();
                assertThat(successes.get()).isEqualTo(1);
                assertThat(executions.get()).isEqualTo(1);
                // 胜者执行期间活动锁必须仍由该任务持有（并发失败者不得释放）
                assertThat(sharedGuard.isHeldBy(IndexActivityGuard.reindex(taskId))).isTrue();
                // 看门狗不得被并发失败者致盲：停滞标记须能出现（runningTaskId 未被清除）。
                // 阈值放宽到 10 秒只降低 CI 抖动导致的假失败：看门狗若失效永远不会标记，不靠时限区分。
                long stalledDeadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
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
}
