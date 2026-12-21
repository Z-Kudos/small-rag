package com.smallrag.ragmcp.rag.vectorstore;

import tools.jackson.databind.ObjectMapper;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

/**
 * SQLite 实现的 {@link ChunkCatalog}：直接查询 {@code small_rag_chunks} 表。
 *
 * @author zjk
 */
public class SqliteChunkCatalog implements ChunkCatalog {

    private final String path;
    private final ObjectMapper objectMapper;

    public SqliteChunkCatalog(String path) {
        this(path, new ObjectMapper());
    }

    /**
     * @param path         同一 SQLite 数据库文件
     * @param objectMapper 容器管理的 JSON mapper（与 MCP 输出/归档格式同源）
     */
    public SqliteChunkCatalog(String path, ObjectMapper objectMapper) {
        this.path = path;
        this.objectMapper = objectMapper;
    }

    @Override
    public List<ChunkSummary> listChunks(String docId) throws IllegalStateException {
        if (docId == null || docId.isBlank()) {
            return query("SELECT id, content, metadata FROM small_rag_chunks", statement -> {
            });
        }
        return query("SELECT id, content, metadata FROM small_rag_chunks WHERE doc_id = ?",
                statement -> statement.setString(1, docId));
    }

    @Override
    public Optional<ChunkSummary> findByPointId(String pointId) throws IllegalStateException {
        if (pointId == null || pointId.isBlank()) {
            return Optional.empty();
        }
        // 与 Qdrant 路径一致：先严格解析再以小写规范形式查询；否则大写 UUID 在 Qdrant 命中、SQLite 未命中
        Optional<UUID> uuid = PointIds.tryParsePointId(pointId);
        if (uuid.isEmpty()) {
            return Optional.empty();
        }
        String sql = "SELECT id, content, metadata FROM small_rag_chunks WHERE id = ? LIMIT 1";
        List<ChunkSummary> hits = query(sql, statement -> statement.setString(1, uuid.get().toString()));
        return hits.stream().findFirst();
    }

    @Override
    public List<ChunkSummary> findByParentId(String parentId) throws IllegalStateException {
        if (parentId == null || parentId.isBlank()) {
            return List.of();
        }
        return query("SELECT id, content, metadata FROM small_rag_chunks WHERE parent_id = ?",
                statement -> statement.setString(1, parentId));
    }

    @Override
    public List<ChunkSummary> findByHeadingPath(String docId, String headingPath)
            throws IllegalStateException {
        if (headingPath == null || headingPath.isBlank()) {
            return List.of();
        }
        // metadata 是 JSON 文本：json_valid 防 malformed JSON 直接抛错；
        // heading_path 以字符串存储，字符串形状直接等值比较，其余形状自然不命中。
        StringBuilder sql = new StringBuilder("SELECT id, content, metadata FROM small_rag_chunks"
                + " WHERE json_valid(metadata)"
                + " AND json_extract(metadata, '$.heading_path') = ?");
        boolean filterDoc = docId != null && !docId.isBlank();
        if (filterDoc) {
            sql.append(" AND doc_id = ?");
        }
        return query(sql.toString(), statement -> {
            statement.setString(1, headingPath);
            if (filterDoc) {
                statement.setString(2, docId);
            }
        });
    }

    private List<ChunkSummary> query(String sql, StatementBinder binder) throws IllegalStateException {
        List<ChunkSummary> result = new ArrayList<>();
        try (Connection connection = SqliteSupport.open(path)) {
            try (PreparedStatement select = connection.prepareStatement(sql)) {
                binder.bind(select);
                try (ResultSet rows = select.executeQuery()) {
                    while (rows.next()) {
                        result.add(new ChunkSummary(
                                rows.getString("id"),
                                rows.getString("content"),
                                SqliteSupport.parseMetadata(objectMapper, rows.getString("metadata"))));
                    }
                }
            }
        } catch (SQLException e) {
            throw new IllegalStateException("SQLite 枚举 chunk 失败: " + path + "，原因=" + e.getMessage(), e);
        }
        return result;
    }

    @FunctionalInterface
    private interface StatementBinder {
        void bind(PreparedStatement statement) throws SQLException;
    }
}
