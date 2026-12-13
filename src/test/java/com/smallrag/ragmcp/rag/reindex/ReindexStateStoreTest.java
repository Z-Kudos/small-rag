package com.smallrag.ragmcp.rag.reindex;

import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * @author zjk
 */
class ReindexStateStoreTest {

    private final InMemoryReindexStateBackend backend = new InMemoryReindexStateBackend();
    private final ReindexStateStore store = new ReindexStateStore(backend);

    @Test
    void savesLoadsAndDeletesTasks() {
        ReindexTaskService.ReindexTaskView view = view("task-1", "reindexing", 2, 1);
        ReindexStateStore.PersistedTask task =
                new ReindexStateStore.PersistedTask(view, true, Set.of("doc-1"));

        store.save(task);

        assertThat(store.loadAll()).containsExactly(task);
        store.delete("task-1");
        assertThat(store.loadAll()).isEmpty();
    }

    @Test
    void readFailuresDegradeToEmptyButStrictReadPropagates() {
        ReindexStateBackend broken = new InMemoryReindexStateBackend() {
            @Override
            public java.util.List<ReindexStateStore.PersistedTask> loadAll() {
                throw new IllegalStateException("qdrant down");
            }
        };
        ReindexStateStore degraded = new ReindexStateStore(broken);

        assertThat(degraded.loadAll()).isEmpty();
        // 恢复流程必须能区分“空”与“不可读”：严格读取向上抛出
        assertThatThrownBy(degraded::loadAllOrThrow)
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("qdrant down");
    }

    @Test
    void deleteReportsBackendFailure() {
        ReindexStateBackend brokenDelete = new InMemoryReindexStateBackend() {
            @Override
            public void delete(String taskId) {
                throw new IllegalStateException("qdrant down");
            }
        };
        ReindexStateStore storeWithBrokenDelete = new ReindexStateStore(brokenDelete);

        assertThat(storeWithBrokenDelete.delete("task-1")).isFalse();
    }

    @Test
    void deleteReportsSuccess() {
        assertThat(store.delete("task-1")).isTrue();
    }

    private static ReindexTaskService.ReindexTaskView view(String taskId, String status,
            int total, int processed) {
        String now = Instant.now().toString();
        int percent = total <= 0 ? 0 : (int) Math.round(processed * 100.0 / total);
        return new ReindexTaskService.ReindexTaskView(taskId, "reindex", status, total, processed,
                processed, 0, percent, "doc-1", now, false, false, now, null,
                false, null, false, null);
    }
}
