package com.smallrag.ragmcp.rag.vectorstore;

import lombok.extern.slf4j.Slf4j;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.locks.ReentrantLock;

/**
 * SQLite 实现的 {@link DocumentPointsPort}：用 SQL 完成
 * 旧片段枚举、删除、父块取回与孤儿父块清理。
 *
 * <p>父块 id 由 {@link PointIds#parentPointUuid} 确定性生成，与 Qdrant 后端一致。
 * 写路径与 {@link SqliteVectorStore} 共享同一把进程内写锁，避免依赖
 * {@code busy_timeout} 兜底。
 *
 * @author zjk
 */
@Slf4j
public class SqliteDocumentPointsPort implements DocumentPointsPort {

    private static final int DELETE_BATCH_SIZE = 500;

    private final String path;
    private final ReentrantLock writeLock;

    /**
     * 独立使用（测试 / 单组件）时自带私有写锁。
     */
    public SqliteDocumentPointsPort(String path) {
        this(path, new ReentrantLock());
    }

    /**
     * @param writeLock 与 {@link SqliteVectorStore} 共享的写锁，由
     *                  {@code SqliteVectorStoreConfig} 注入
     */
    public SqliteDocumentPointsPort(String path, ReentrantLock writeLock) {
        this.path = path;
        this.writeLock = writeLock;
    }

    /** {@inheritDoc} */
    @Override
    public Optional<Set<String>> findPointIds(String docId) {
        // 端口契约：null / 空白 docId 返回空集，不查库
        if (docId == null || docId.isBlank()) {
            return Optional.of(Set.of());
        }
        try (Connection connection = SqliteSupport.open(path)) {
            try (PreparedStatement select = connection.prepareStatement(
                    "SELECT id FROM small_rag_chunks WHERE doc_id = ?")) {
                select.setString(1, docId);
                Set<String> ids = new HashSet<>();
                try (ResultSet rows = select.executeQuery()) {
                    while (rows.next()) {
                        ids.add(rows.getString("id"));
                    }
                }
                return Optional.of(ids);
            }
        } catch (Exception e) {
            log.debug("SQLite 读取文档旧片段 id 失败，回退为先删后写: docId={}, 原因={}",
                    docId, e.toString());
            return Optional.empty();
        }
    }

    /** {@inheritDoc} */
    @Override
    public void deletePoints(Set<String> pointIds) throws IllegalStateException {
        if (pointIds == null || pointIds.isEmpty()) {
            return;
        }
        writeLock.lock();
        try (Connection connection = SqliteSupport.open(path)) {
            connection.setAutoCommit(false);
            try {
                List<String> allIds = new ArrayList<>(pointIds);
                for (int from = 0; from < allIds.size(); from += DELETE_BATCH_SIZE) {
                    List<String> chunk = allIds.subList(from,
                            Math.min(allIds.size(), from + DELETE_BATCH_SIZE));
                    String placeholders = String.join(",", chunk.stream().map(id -> "?").toList());
                    try (PreparedStatement delete = connection.prepareStatement(
                            "DELETE FROM small_rag_chunks WHERE id IN (" + placeholders + ")")) {
                        int index = 1;
                        for (String id : chunk) {
                            delete.setString(index++, id);
                        }
                        delete.executeUpdate();
                    }
                }
                // 多批删除同一事务：中途失败整体回滚，不留下部分删除
                connection.commit();
            } catch (Exception e) {
                try {
                    connection.rollback();
                } catch (Exception ignored) {
                    // 回滚失败不掩盖原始失败
                }
                throw e;
            } finally {
                connection.setAutoCommit(true);
            }
        } catch (Exception e) {
            throw new IllegalStateException("SQLite 删除旧片段失败: " + pointIds.size() + "，原因=" + e.getMessage(), e);
        } finally {
            writeLock.unlock();
        }
    }

    /** {@inheritDoc} */
    @Override
    public CleanupResult cleanupOrphans() throws IllegalStateException {
        writeLock.lock();
        try {
            return cleanupOrphansLocked();
        } finally {
            writeLock.unlock();
        }
    }

    private CleanupResult cleanupOrphansLocked() {
        try (Connection connection = SqliteSupport.open(path)) {
            connection.setAutoCommit(false);
            try {
                int legacyPoints;
                try (PreparedStatement legacy = connection.prepareStatement("""
                        DELETE FROM small_rag_chunks
                        WHERE (chunk_type IS NULL OR chunk_type = '')
                          AND doc_id IS NOT NULL AND doc_id <> ''
                        """)) {
                    legacyPoints = legacy.executeUpdate();
                }
                Map<String, String> parents = new HashMap<>();
                try (PreparedStatement selectParents = connection.prepareStatement(
                        "SELECT id, parent_id FROM small_rag_chunks WHERE chunk_type = 'parent'");
                     ResultSet rows = selectParents.executeQuery()) {
                    while (rows.next()) {
                        parents.put(rows.getString("id"), rows.getString("parent_id"));
                    }
                }
                Set<String> liveParentIds = new HashSet<>();
                try (PreparedStatement selectLive = connection.prepareStatement("""
                        SELECT DISTINCT parent_id FROM small_rag_chunks
                        WHERE chunk_type IN ('child', 'chunk')
                          AND parent_id IS NOT NULL AND TRIM(parent_id) <> ''
                        """);
                     ResultSet rows = selectLive.executeQuery()) {
                    while (rows.next()) {
                        liveParentIds.add(rows.getString("parent_id"));
                    }
                }
                List<String> orphans = new ArrayList<>();
                for (Map.Entry<String, String> entry : parents.entrySet()) {
                    String parentId = entry.getValue();
                    if (parentId == null || parentId.isBlank() || !liveParentIds.contains(parentId)) {
                        orphans.add(entry.getKey());
                    }
                }
                for (int from = 0; from < orphans.size(); from += DELETE_BATCH_SIZE) {
                    List<String> chunk = orphans.subList(from,
                            Math.min(orphans.size(), from + DELETE_BATCH_SIZE));
                    String placeholders = String.join(",", chunk.stream().map(id -> "?").toList());
                    try (PreparedStatement delete = connection.prepareStatement(
                            "DELETE FROM small_rag_chunks WHERE id IN (" + placeholders + ")")) {
                        for (int i = 0; i < chunk.size(); i++) {
                            delete.setString(i + 1, chunk.get(i));
                        }
                        delete.executeUpdate();
                    }
                }
                connection.commit();
                log.info("SQLite 孤儿片段清理完成: legacyPoints={}, parents={}, orphanParents={}",
                        legacyPoints, parents.size(), orphans.size());
                return new CleanupResult(parents.size(), orphans.size(), legacyPoints);
            } catch (Exception e) {
                try {
                    connection.rollback();
                } catch (Exception ignored) {
                    // 回滚失败不掩盖原始清理失败
                }
                throw e;
            }
        } catch (Exception e) {
            throw new IllegalStateException("SQLite 孤儿片段清理失败: " + path + "，原因=" + e.getMessage(), e);
        }
    }

    /** {@inheritDoc} */
    @Override
    public Map<String, ParentPoint> fetchParents(Set<String> parentIds) {
        if (parentIds == null || parentIds.isEmpty()) {
            return Map.of();
        }
        Map<String, ParentPoint> result = new HashMap<>();
        try (Connection connection = SqliteSupport.open(path)) {
            Map<String, String> pointIds = new HashMap<>();
            for (String parentId : parentIds) {
                pointIds.put(PointIds.parentPointUuid(parentId).toString(), parentId);
            }
            List<String> allIds = new ArrayList<>(pointIds.keySet());
            // 与删除路径一致分批：避免超大父块集合触达 SQLite 变量上限
            for (int from = 0; from < allIds.size(); from += DELETE_BATCH_SIZE) {
                List<String> batch = allIds.subList(from,
                        Math.min(allIds.size(), from + DELETE_BATCH_SIZE));
                String idPlaceholders = String.join(",", batch.stream().map(id -> "?").toList());
                try (PreparedStatement select = connection.prepareStatement(
                        "SELECT id, content, embedding FROM small_rag_chunks WHERE id IN ("
                                + idPlaceholders + ")")) {
                    int index = 1;
                    for (String pointId : batch) {
                        select.setString(index++, pointId);
                    }
                    try (ResultSet rows = select.executeQuery()) {
                        while (rows.next()) {
                            String parentId = pointIds.get(rows.getString("id"));
                            if (parentId == null) {
                                continue;
                            }
                            String content = rows.getString("content");
                            if (content == null || content.isBlank()) {
                                continue;
                            }
                            float[] vector = SqliteSupport.decodeVector(rows.getBytes("embedding"));
                            result.put(parentId, new ParentPoint(parentId, rows.getString("id"),
                                    content, vector.length == 0 ? null : vector));
                        }
                    }
                }
            }
        } catch (Exception e) {
            log.warn("SQLite 父块取回失败，回退为子块结果: {}", e.toString());
            return Map.of();
        }
        return result;
    }
}
