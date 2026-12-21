package com.smallrag.ragmcp.rag.reindex;

import com.smallrag.ragmcp.rag.IndexActivityGuard;
import com.smallrag.ragmcp.rag.RagService;

import com.smallrag.ragmcp.config.QdrantProperties;
import com.smallrag.ragmcp.config.RagProperties;
import com.smallrag.ragmcp.rag.archive.ArchivedDocument;
import com.smallrag.ragmcp.rag.archive.DocumentArchive;
import org.junit.jupiter.api.AfterEach;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;

/**
 * {@link ReindexTaskService} 各主题测试共享的字段、轮询 helper 与内存状态后端。
 *
 * @author zjk
 */
abstract class ReindexTaskServiceTestSupport {

    static final Set<String> TERMINAL = Set.of("completed", "aborted", "cancelled", "failed");

    final RagService ragService = mock(RagService.class);
    final DocumentArchive archive = mock(DocumentArchive.class);
    final RagProperties properties = new RagProperties();
    final QdrantProperties qdrantProperties = new QdrantProperties();
    final InMemoryReindexStateBackend stateBackend = new InMemoryReindexStateBackend();
    final IndexActivityGuard guard = new IndexActivityGuard();
    ReindexTaskService service;

    ReindexTaskService newService() {
        return new ReindexTaskService(ragService, archive, properties, qdrantProperties,
                new ReindexStateStore(stateBackend), guard);
    }

    @AfterEach
    void tearDown() {
        if (service != null) {
            service.shutdown();
        }
    }

    void awaitTerminalMemoryReleased(String taskId, int seconds) throws InterruptedException {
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

    void awaitLeaseReleased(int seconds) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(seconds);
        while (guard.owner().isPresent() && System.nanoTime() < deadline) {
            Thread.sleep(10);
        }
        assertThat(guard.owner()).isEmpty();
    }

    ReindexTaskService.ReindexTaskView awaitTerminal(String taskId, int seconds)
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

    ReindexTaskService.ReindexTaskView awaitRevoked(String taskId, int seconds)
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

    ReindexTaskService.ReindexTaskView submitEventually(int seconds) throws InterruptedException {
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

    static void awaitThreadState(Thread thread, Thread.State state, int seconds)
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

    static ReindexStateStore.PersistedTask persistedTask(
            InMemoryReindexStateBackend backend, String taskId) {
        return backend.loadAll().stream()
                .filter(task -> task.view().taskId().equals(taskId))
                .findFirst()
                .orElseThrow();
    }

    ReindexTaskService.ReindexTaskView awaitStalled(String taskId, int seconds)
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

    static ReindexStateStore.PersistedTask awaitPersistedStatus(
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

    static ArchivedDocument document(String documentId) {
        return new ArchivedDocument(documentId, "正文", Map.of("source", "test"), "sig", "t");
    }

    static ReindexStateStore.PersistedTask persisted(String taskId, String status) {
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
    static final class CountingReindexStateBackend implements ReindexStateBackend {

        private final InMemoryReindexStateBackend delegate = new InMemoryReindexStateBackend();
        final AtomicInteger saves = new AtomicInteger();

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
    static final class FlakyDeleteReindexStateBackend implements ReindexStateBackend {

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
    static final class FlakyLoadReindexStateBackend implements ReindexStateBackend {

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
    static final class BlockingReindexStateBackend implements ReindexStateBackend {

        private final InMemoryReindexStateBackend delegate = new InMemoryReindexStateBackend();
        final CountDownLatch saveEntered = new CountDownLatch(1);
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

    static ReindexTaskService.ReindexTaskView revokedView(String taskId) {
        String now = Instant.now().toString();
        return new ReindexTaskService.ReindexTaskView(taskId, "reindex", "reindexing", 1, 0,
                0, 0, 0, null, now, false, false, now, null, false, null, true, null);
    }

    static ReindexTaskService.ReindexTaskView view(String taskId, String mode, String status,
            int total, int processed, int succeeded, int failed, String currentDocumentId,
            String finishedAt) {
        String now = Instant.now().toString();
        int percent = total <= 0 ? 0 : (int) Math.round(processed * 100.0 / total);
        return new ReindexTaskService.ReindexTaskView(taskId, mode, status, total, processed,
                succeeded, failed, percent, currentDocumentId, now, false, false, now, finishedAt,
                false, null, false, null);
    }

}
