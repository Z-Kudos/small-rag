package com.smallrag.ragmcp.rag.reindex;

import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * {@link ReindexTask} 状态机、时钟来源与终态落盘重试的单测。
 *
 * @author zjk
 */
class ReindexTaskTest {

    private final com.smallrag.ragmcp.rag.IndexActivityGuard guard =
            new com.smallrag.ragmcp.rag.IndexActivityGuard();
    private final InMemoryReindexStateBackend stateBackend = new InMemoryReindexStateBackend();

    private ReindexTask task() {
        return new ReindexTask("task-1", "reindex", 10, guard,
                new ReindexStateStore(stateBackend), ignored -> {
                });
    }

    @Test
    void failRedactsSecretsInErrorField() {
        // I-1：error 经任务快照进入 rag_task_status 等成功回执，写入点（fail）即须脱敏
        ReindexTask task = task();

        task.fail(new RuntimeException("outer", new IllegalStateException(
                "connect http://user:s3cr3t99@host/v1 failed auth sk-secretvalue1")));

        assertThat(task.snapshot().error())
                .contains("***@host")
                .doesNotContain("s3cr3t99")
                .doesNotContain("sk-secretvalue1");
    }

    @Test
    void restoredTaskRedactsSecretsInErrorField() {
        // N-1：脱敏修复前落盘的 error 恢复时须脱敏，否则经 rag_task_status 原样出界
        String now = Instant.now().toString();
        ReindexTaskService.ReindexTaskView view = new ReindexTaskService.ReindexTaskView(
                "task-restored", "reindex", "failed", 1, 1, 0, 1, 100, null, now,
                false, false, now, now, false,
                "connect http://user:s3cr3t99@host/v1 failed auth sk-secretvalue1",
                false, null);
        ReindexTask restored = new ReindexTask(
                new ReindexStateStore.PersistedTask(view, false, Set.of()), guard,
                new ReindexStateStore(stateBackend), ignored -> {
                });

        assertThat(restored.snapshot().error())
                .contains("***@host")
                .doesNotContain("s3cr3t99")
                .doesNotContain("sk-secretvalue1");
    }

    @Test
    void abortedAfterHardTimeoutIsFailed() {
        ReindexTask task = task();
        task.revoke("看门狗：硬超时");

        task.onProgress(new ReindexProgress(
                ReindexProgress.Stage.ABORTED, 10, 1, 0, 1, null, true));

        // 撤销后的 aborted 是硬超时的结果：与 COMPLETED/CANCELLED 分支一致报 failed
        assertThat(task.snapshot().status()).isEqualTo("failed");
    }

    @Test
    void abortedWithoutHardTimeoutStaysAborted() {
        ReindexTask task = task();

        task.onProgress(new ReindexProgress(
                ReindexProgress.Stage.ABORTED, 10, 1, 0, 1, null, true));

        assertThat(task.snapshot().status()).isEqualTo("aborted");
    }

    @Test
    void idleSecondsUsesMonotonicClock() {
        AtomicLong nanos = new AtomicLong();
        ReindexTask task = new ReindexTask("task-clock", "reindex", 10, guard,
                new ReindexStateStore(stateBackend), ignored -> {
                }, nanos::get);

        nanos.set(TimeUnit.SECONDS.toNanos(30));
        assertThat(task.idleSeconds()).isEqualTo(30);
        task.onProgress(new ReindexProgress(
                ReindexProgress.Stage.REINDEXING, 10, 1, 1, 0, "doc-1", false));
        assertThat(task.idleSeconds()).isZero();
        // 单调时钟只前进 1 秒：即使墙钟回拨/跳变，空闲时间也只按单调差计算
        nanos.set(TimeUnit.SECONDS.toNanos(31));
        assertThat(task.idleSeconds()).isEqualTo(1);
    }

    @Test
    void checkpointThrottleUsesMonotonicClock() {
        AtomicLong nanos = new AtomicLong();
        ReindexTaskServiceTestSupport.CountingReindexStateBackend counting =
                new ReindexTaskServiceTestSupport.CountingReindexStateBackend();
        ReindexTask task = new ReindexTask("task-checkpoint", "reindex", 100, guard,
                new ReindexStateStore(counting), ignored -> {
                }, nanos::get);

        task.onDocumentFinished("doc-1", true);
        assertThat(counting.saves.get()).isZero();
        // 单调时钟前进 5 秒（墙钟没变）：只有按单调时钟节流才会落检查点
        nanos.set(TimeUnit.SECONDS.toNanos(5));
        task.onDocumentFinished("doc-2", true);

        assertThat(counting.saves.get()).isEqualTo(1);
    }

    @Test
    void terminalSnapshotRetriesAfterTransientFailure() {
        AtomicInteger remainingFailures = new AtomicInteger(1);
        InMemoryReindexStateBackend flaky = new InMemoryReindexStateBackend() {
            @Override
            public synchronized void save(ReindexStateStore.PersistedTask task) {
                if (remainingFailures.getAndUpdate(n -> Math.max(0, n - 1)) > 0) {
                    throw new IllegalStateException("transient");
                }
                super.save(task);
            }
        };
        ReindexTask task = new ReindexTask("task-retry", "reindex", 1, guard,
                new ReindexStateStore(flaky), ignored -> {
                });

        task.finish();

        // 终态之后没有后续进度事件：必须在落盘处重试，否则最终状态只能靠重启后的旧检查点
        assertThat(flaky.loadAll()).singleElement()
                .extracting(saved -> saved.view().status())
                .isEqualTo("completed");
    }
}
