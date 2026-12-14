package com.smallrag.ragmcp.rag.reindex;

import com.smallrag.ragmcp.rag.RagService;

import org.junit.jupiter.api.Test;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.Mockito.when;

/**
 * ReindexTaskService 的Registry主题测试，共享基类见 {@link ReindexTaskServiceTestSupport}。
 *
 * @author zjk
 */
class ReindexTaskServiceRegistryTest extends ReindexTaskServiceTestSupport {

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
    void releaseRunningDoesNotClearNewlyClaimedTask() {
        ReindexTaskRegistry registry = new ReindexTaskRegistry(new ReindexStateStore(stateBackend));
        assertThat(registry.claimRunning("old")).isTrue();
        assertThat(registry.clearClaimedRunning("old")).isTrue();
        assertThat(registry.claimRunning("new")).isTrue();

        // 旧任务的迟到释放：CAS 不匹配，必须返回 false 且保留新标记
        assertThat(registry.releaseRunning("old")).isFalse();
        assertThat(registry.runningTaskId()).isEqualTo("new");

        // 只有真正持有者的释放才成功
        assertThat(registry.releaseRunning("new")).isTrue();
        assertThat(registry.runningTaskId()).isNull();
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
}
