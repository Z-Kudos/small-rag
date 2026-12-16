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
import java.util.UUID;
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
                        Optional<UUID> uuid = PointIds.tryParsePointId(rows.getString("id"));
                        if (uuid.isEmpty()) {
                            // 非 UUID 行无法交给 deletePoints：整体回退为先删后写
                            // （按 doc_id 过滤器能删掉它），避免截断集在写入新片段后失败
                            log.warn("文档旧片段包含非 UUID point id，回退为先删后写: docId={}, pointId={}",
                                    docId, rows.getString("id"));
                            return Optional.empty();
                        }
                        ids.add(uuid.get().toString());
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
        // 契约：元素必须是规范 UUID；非法元素在访问后端前抛 IllegalArgumentException
        List<String> allIds = pointIds.stream().map(id -> PointIds.parsePointId(id).toString()).toList();
        writeLock.lock();
        try (Connection connection = SqliteSupport.open(path)) {
            connection.setAutoCommit(false);
            try {
                // 多批删除同一事务：中途失败整体回滚，不留下部分删除
                SqliteSupport.deleteChunksByIds(connection, allIds);
                connection.commit();
            } catch (Exception e) {
                try {
                    connection.rollback();
                } catch (Exception ignored) {
                    // 回滚失败不掩盖原始失败
                }
                throw e;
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
                        WHERE chunk_type IS NULL
                          AND doc_id IS NOT NULL
                        """)) {
                    // 与 Qdrant 的 IsEmpty 语义严格对齐（见 CleanupResult#legacyPoints）：
                    // 空串不算 empty，因此 chunk_type='' 保留、doc_id='' 视为存在并删除。
                    // 旧版本片段数取 DELETE 的受影响行数（Qdrant 实现是先计数后删除）
                    legacyPoints = legacy.executeUpdate();
                }
                int parentCount = 0;
                try (PreparedStatement countParents = connection.prepareStatement(
                        "SELECT id FROM small_rag_chunks WHERE chunk_type = 'parent'");
                     ResultSet rows = countParents.executeQuery()) {
                    // 双后端口径统一（F-8-6）：parentPoints 只计可解析为 UUID 的父块行，
                    // 与 Qdrant 实现（非 UUID 父块跳过并告警）一致；存量非 UUID 行仍参与
                    // 下方孤儿删除判定（按行 id 删除），只是不进入该诊断计数
                    while (rows.next()) {
                        if (PointIds.tryParsePointId(rows.getString("id")).isPresent()) {
                            parentCount++;
                        }
                    }
                }
                // 孤儿判定集中在 SqliteSupport.ORPHAN_PARENT_PREDICATE，与清理选择同一条件
                List<String> orphans = new ArrayList<>();
                try (PreparedStatement selectOrphans = connection.prepareStatement(
                        "SELECT p.id FROM small_rag_chunks p WHERE "
                                + SqliteSupport.ORPHAN_PARENT_PREDICATE);
                     ResultSet rows = selectOrphans.executeQuery()) {
                    while (rows.next()) {
                        orphans.add(rows.getString("id"));
                    }
                }
                SqliteSupport.deleteChunksByIds(connection, orphans);
                connection.commit();
                log.info("SQLite 孤儿片段清理完成: legacyPoints={}, parents={}, orphanParents={}",
                        legacyPoints, parentCount, orphans.size());
                return new CleanupResult(parentCount, orphans.size(), legacyPoints);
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
            for (int from = 0; from < allIds.size(); from += SqliteSupport.SQL_IN_BATCH_SIZE) {
                List<String> batch = allIds.subList(from,
                        Math.min(allIds.size(), from + SqliteSupport.SQL_IN_BATCH_SIZE));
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
