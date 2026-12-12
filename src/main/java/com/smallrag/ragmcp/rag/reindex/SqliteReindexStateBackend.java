package com.smallrag.ragmcp.rag.reindex;

import com.smallrag.ragmcp.rag.vectorstore.SqliteSupport;
import lombok.extern.slf4j.Slf4j;
import tools.jackson.databind.ObjectMapper;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;

/**
 * 把重建任务状态写入 SQLite 的 {@code reindex_state} 表（与向量数据同一数据库文件）。
 *
 * <p>任务快照以 JSON 字符串整体存放；单实例下不保存任何锁状态。
 * 读写失败直接抛出运行时异常，由 {@link ReindexStateStore} 决定是否降级。
 *
 * @author zjk
 */
@Slf4j
public final class SqliteReindexStateBackend implements ReindexStateBackend {

    private final ObjectMapper objectMapper;
    private final String path;
    private final java.util.concurrent.locks.ReentrantLock writeLock;

    /**
     * 独立使用（测试 / 单组件）时自带私有写锁。
     */
    public SqliteReindexStateBackend(ObjectMapper objectMapper, String path) {
        this(objectMapper, path, new java.util.concurrent.locks.ReentrantLock());
    }

    /**
     * @param writeLock 与 {@link SqliteVectorStore} / {@link SqliteDocumentPointsPort}
     *                  共享的写锁，由 {@code SqliteVectorStoreConfig} 注入：
     *                  同一 SQLite 文件的进程内写操作全部串行化，不只依赖 busy_timeout
     */
    public SqliteReindexStateBackend(ObjectMapper objectMapper, String path,
            java.util.concurrent.locks.ReentrantLock writeLock) {
        this.objectMapper = objectMapper;
        this.path = path;
        this.writeLock = writeLock;
    }

    @Override
    public String location() {
        return "sqlite:" + path + "#reindex_state";
    }

    @Override
    public List<ReindexStateStore.PersistedTask> loadAll() {
        List<ReindexStateStore.PersistedTask> tasks = new ArrayList<>();
        try (Connection connection = SqliteSupport.open(path)) {
            try (PreparedStatement select = connection.prepareStatement(
                    "SELECT payload FROM reindex_state");
                 ResultSet rows = select.executeQuery()) {
                while (rows.next()) {
                    ReindexStateStore.PersistedTask task = readTask(rows.getString("payload"));
                    if (task != null) {
                        tasks.add(task);
                    }
                }
            }
        } catch (Exception e) {
            throw new IllegalStateException("读取重建任务状态失败: " + location(), e);
        }
        tasks.sort(Comparator.comparing(
                (ReindexStateStore.PersistedTask task) -> parseInstant(task.view().startedAt()),
                Comparator.nullsLast(Comparator.naturalOrder())));
        return tasks;
    }

    @Override
    public void save(ReindexStateStore.PersistedTask task) {
        String json;
        try {
            json = objectMapper.writeValueAsString(task);
        } catch (Exception e) {
            throw new IllegalStateException("序列化重建任务状态失败: " + task.view().taskId(), e);
        }
        writeLock.lock();
        try (Connection connection = SqliteSupport.open(path)) {
            try (PreparedStatement upsert = connection.prepareStatement("""
                    INSERT OR REPLACE INTO reindex_state(task_id, payload, updated_at)
                    VALUES (?, ?, ?)
                    """)) {
                upsert.setString(1, task.view().taskId());
                upsert.setString(2, json);
                upsert.setString(3, Instant.now().toString());
                upsert.executeUpdate();
            }
        } catch (Exception e) {
            throw new IllegalStateException("写入重建任务状态失败: " + location(), e);
        } finally {
            writeLock.unlock();
        }
    }

    @Override
    public void delete(String taskId) {
        writeLock.lock();
        try (Connection connection = SqliteSupport.open(path)) {
            try (PreparedStatement delete = connection.prepareStatement(
                    "DELETE FROM reindex_state WHERE task_id = ?")) {
                delete.setString(1, taskId);
                delete.executeUpdate();
            }
        } catch (Exception e) {
            throw new IllegalStateException("删除重建任务状态失败: " + taskId, e);
        } finally {
            writeLock.unlock();
        }
    }

    private ReindexStateStore.PersistedTask readTask(String payload) {
        if (payload == null || payload.isBlank()) {
            return null;
        }
        try {
            ReindexStateStore.PersistedTask task =
                    objectMapper.readValue(payload, ReindexStateStore.PersistedTask.class);
            if (task.view() == null || task.view().taskId() == null) {
                // 完整 payload 可能含数万条已完成 id：只记长度，避免一条坏记录占满日志
                log.warn("跳过不完整的重建任务状态: payloadLength={}",
                        payload == null ? 0 : payload.length());
                return null;
            }
            return task;
        } catch (Exception e) {
            log.warn("跳过损坏的重建任务状态: 原因={}", e.toString());
            return null;
        }
    }

    private static Instant parseInstant(String instant) {
        if (instant == null || instant.isBlank()) {
            return null;
        }
        try {
            return Instant.parse(instant);
        } catch (RuntimeException e) {
            return null;
        }
    }
}
