package com.smallrag.ragmcp.rag.reindex;

import com.smallrag.ragmcp.rag.vectorstore.SqliteSupport;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import tools.jackson.databind.ObjectMapper;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.Statement;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.ReentrantLock;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * {@link SqliteReindexStateBackend} 的持久化往返、损坏数据与失败路径测试。
 *
 * <p>排序是 {@link ReindexStateStore} 的契约（见 ReindexStateStoreTest），后端不承诺顺序。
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

    private static ReindexStateStore.PersistedTask task(String taskId) {
        ReindexTaskService.ReindexTaskView view = new ReindexTaskService.ReindexTaskView(
                taskId, "rebuild", "RUNNING", 10, 3, 1, 0, 30,
                null, null, false, false, "2026-11-11T00:00:00Z", null, false, null, false, null);
        return new ReindexStateStore.PersistedTask(view, true, Set.of("doc-1"));
    }

    @Test
    void roundTripsPersistedTasks() {
        ReindexStateStore.PersistedTask task = task("task-1");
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
    void skipsCorruptedPayloadRows() throws Exception {
        SqliteReindexStateBackend backend = new SqliteReindexStateBackend(new ObjectMapper(), dbPath);
        backend.save(task("task-1"));
        try (Connection connection = SqliteSupport.open(dbPath);
             Statement statement = connection.createStatement()) {
            statement.execute("INSERT INTO reindex_state(task_id, payload, updated_at)"
                    + " VALUES ('broken', '{not-json', '2026-12-14T00:00:00Z')");
        }

        // 单条坏记录只跳过并告警，不得让整个状态后端不可读（否则所有任务都恢复不了）
        assertThat(backend.loadAll())
                .extracting(saved -> saved.view().taskId())
                .containsExactly("task-1");
    }

    @Test
    void saveFailureIsWrapped() throws Exception {
        SqliteReindexStateBackend backend = new SqliteReindexStateBackend(new ObjectMapper(), dbPath);
        try (Connection connection = SqliteSupport.open(dbPath);
             Statement statement = connection.createStatement()) {
            statement.execute("CREATE TRIGGER fail_state_insert BEFORE INSERT ON reindex_state"
                    + " BEGIN SELECT RAISE(ABORT, 'boom'); END");
        }

        assertThatThrownBy(() -> backend.save(task("task-1")))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("写入重建任务状态失败");
    }

    @Test
    void deleteFailureIsWrapped() throws Exception {
        SqliteReindexStateBackend backend = new SqliteReindexStateBackend(new ObjectMapper(), dbPath);
        backend.save(task("task-1"));
        try (Connection connection = SqliteSupport.open(dbPath);
             Statement statement = connection.createStatement()) {
            statement.execute("CREATE TRIGGER fail_state_delete BEFORE DELETE ON reindex_state"
                    + " BEGIN SELECT RAISE(ABORT, 'boom'); END");
        }

        assertThatThrownBy(() -> backend.delete("task-1"))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("删除重建任务状态失败");
    }

    @Test
    void loadFailureIsWrapped() throws Exception {
        Path garbage = tempDir.resolve("garbage.sqlite");
        Files.writeString(garbage, "not a database");
        SqliteReindexStateBackend backend =
                new SqliteReindexStateBackend(new ObjectMapper(), garbage.toString());

        assertThatThrownBy(backend::loadAll)
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("读取重建任务状态失败");
    }

    @Test
    void saveAndDeleteSerializeOnSharedWriteLock() throws Exception {
        SignalingLock shared = new SignalingLock();
        SqliteReindexStateBackend backend =
                new SqliteReindexStateBackend(new ObjectMapper(), dbPath, shared);
        ExecutorService executor = Executors.newFixedThreadPool(2);
        try {
            shared.lock();
            Future<?> save;
            Future<?> delete;
            try {
                shared.expectAttempts(2);
                save = executor.submit(() -> backend.save(task("task-1")));
                delete = executor.submit(() -> backend.delete("task-1"));
                // 两条写路径都已在同一把 lock() 上阻塞：绕过共享锁会立即完成、等不到第二次尝试
                assertThat(shared.awaitAttempts()).isTrue();
                assertThat(save.isDone()).isFalse();
                assertThat(delete.isDone()).isFalse();
            } finally {
                shared.unlock();
            }
            save.get(5, TimeUnit.SECONDS);
            delete.get(5, TimeUnit.SECONDS);
        } finally {
            executor.shutdownNow();
        }
    }

    /**
     * 在真正加锁前计数的锁：让测试观察到“两个写线程都已尝试加锁”。
     */
    private static final class SignalingLock extends ReentrantLock {

        private volatile CountDownLatch attempted = new CountDownLatch(0);

        void expectAttempts(int attempts) {
            attempted = new CountDownLatch(attempts);
        }

        @Override
        public void lock() {
            if (!isHeldByCurrentThread()) {
                attempted.countDown();
            }
            super.lock();
        }

        boolean awaitAttempts() throws InterruptedException {
            return attempted.await(5, TimeUnit.SECONDS);
        }
    }
}
