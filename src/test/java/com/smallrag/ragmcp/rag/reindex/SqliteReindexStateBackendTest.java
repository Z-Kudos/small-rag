package com.smallrag.ragmcp.rag.reindex;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import tools.jackson.databind.ObjectMapper;

import java.nio.file.Path;
import java.util.List;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * {@link SqliteReindexStateBackend} 的持久化往返与排序测试。
 *
 * @author zjk
 */
class SqliteReindexStateBackendTest {

    @TempDir
    Path tempDir;

    private String dbPath;

    @BeforeEach
    void setUp() {
        dbPath = tempDir.resolve("smallrag.sqlite").toString();
    }

    @Test
    void roundTripsPersistedTasks() {
        ReindexTaskService.ReindexTaskView view = new ReindexTaskService.ReindexTaskView(
                "task-1", "rebuild", "RUNNING", 10, 3, 1, 0, 30,
                null, null, false, false, "2026-11-11T00:00:00Z", null, false, null, false, null);
        ReindexStateStore.PersistedTask task =
                new ReindexStateStore.PersistedTask(view, true, Set.of("doc-1"));
        SqliteReindexStateBackend backend = new SqliteReindexStateBackend(new ObjectMapper(), dbPath);

        backend.save(task);

        List<ReindexStateStore.PersistedTask> loaded = backend.loadAll();
        assertThat(loaded).hasSize(1);
        assertThat(loaded.get(0).view().taskId()).isEqualTo("task-1");
        assertThat(loaded.get(0).completedDocumentIds()).containsExactly("doc-1");

        backend.delete("task-1");
        assertThat(backend.loadAll()).isEmpty();
    }

    @Test
    void ordersByInstantNotString() {
        SqliteReindexStateBackend backend = new SqliteReindexStateBackend(new ObjectMapper(), dbPath);
        backend.save(persistedTask("early", "2026-01-01T00:00:00Z"));
        backend.save(persistedTask("later", "2026-01-01T00:00:00.500Z"));

        // 字典序会因 '.' < 'Z' 把 .500Z 排在 00Z 之前
        assertThat(backend.loadAll())
                .extracting(task -> task.view().taskId())
                .containsExactly("early", "later");
    }

    private static ReindexStateStore.PersistedTask persistedTask(String taskId, String startedAt) {
        ReindexTaskService.ReindexTaskView view = new ReindexTaskService.ReindexTaskView(
                taskId, "reindex", "interrupted", 1, 0, 0, 0, 0,
                null, startedAt, false, false, startedAt, null, false, null, false, null);
        return new ReindexStateStore.PersistedTask(view, false, Set.of());
    }
}
