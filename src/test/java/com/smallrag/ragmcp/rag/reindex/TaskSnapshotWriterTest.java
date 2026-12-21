package com.smallrag.ragmcp.rag.reindex;

import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * {@link TaskSnapshotWriter} 的序号保护、摘除协调与失败语义。
 *
 * @author zjk
 */
class TaskSnapshotWriterTest {

    private final InMemoryReindexStateBackend backend = new InMemoryReindexStateBackend();
    private final ReindexStateStore store = new ReindexStateStore(backend);
    private final TaskSnapshotWriter writer = new TaskSnapshotWriter("task-1", store);

    @Test
    void olderLateSnapshotIsDiscarded() {
        assertThat(writer.save(snapshot(2, "reindexing"))).isTrue();

        // 区分度：把序号比较删掉（或改成 <= 反向）时旧快照会覆盖新快照
        assertThat(writer.save(snapshot(1, "queued"))).isFalse();

        assertThat(store.loadAll()).extracting(task -> task.view().status())
                .containsExactly("reindexing");
    }

    @Test
    void failedSaveDoesNotAdvanceSequence() {
        ReindexStateStore failingOnce = new ReindexStateStore(new FailingOnceBackend());
        TaskSnapshotWriter failingWriter = new TaskSnapshotWriter("task-1", failingOnce);

        // 序号 5 保存失败：lastSavedSequence 不得推进
        assertThat(failingWriter.save(snapshot(5, "reindexing"))).isFalse();
        // 区分度：失败也推进序号时，这个更旧的快照会被误丢弃
        assertThat(failingWriter.save(snapshot(1, "queued"))).isTrue();

        assertThat(failingOnce.loadAll()).extracting(task -> task.view().status())
                .containsExactly("queued");
    }

    @Test
    void trimmedWriterRefusesSnapshotsUntilUnmarked() {
        writer.markTrimmed();

        assertThat(writer.save(snapshot(1, "completed"))).isFalse();
        assertThat(store.loadAll()).isEmpty();

        // 后端删除失败时撤销标记，任务保留到下轮重试
        writer.unmarkTrimmed();
        assertThat(writer.save(snapshot(1, "completed"))).isTrue();
        assertThat(store.loadAll()).hasSize(1);
    }

    @Test
    void deletePersistedRemovesSavedSnapshot() {
        assertThat(writer.save(snapshot(1, "completed"))).isTrue();

        assertThat(writer.deletePersisted()).isTrue();

        assertThat(store.loadAll()).isEmpty();
    }

    private static ReindexTask.SequencedSnapshot snapshot(long sequence, String status) {
        ReindexTaskService.ReindexTaskView view = new ReindexTaskService.ReindexTaskView(
                "task-1", "reindex", status,
                0, 0, 0, 0, 0, null,
                "2026-12-15T00:00:00Z", false, false,
                "2026-12-15T00:00:00Z", null, false, null, false, null);
        return new ReindexTask.SequencedSnapshot(sequence,
                new ReindexStateStore.PersistedTask(view, false, Set.of()));
    }

    /** 第一次保存失败、之后正常的内存后端：锁定“只有成功才推进序号”。 */
    private static final class FailingOnceBackend implements ReindexStateBackend {

        private final InMemoryReindexStateBackend delegate = new InMemoryReindexStateBackend();
        private boolean failed;

        @Override
        public List<ReindexStateStore.PersistedTask> loadAll() {
            return delegate.loadAll();
        }

        @Override
        public void save(ReindexStateStore.PersistedTask task) {
            if (!failed) {
                failed = true;
                throw new IllegalStateException("状态后端瞬时失败");
            }
            delegate.save(task);
        }

        @Override
        public void delete(String taskId) {
            delegate.delete(taskId);
        }

        @Override
        public String location() {
            return "failing-once";
        }
    }
}
