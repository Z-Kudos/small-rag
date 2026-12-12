package com.smallrag.ragmcp.rag.vectorstore;

import lombok.extern.slf4j.Slf4j;
import tools.jackson.databind.ObjectMapper;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * SQLite 实现的 {@link ChunkCatalog}：直接查询 {@code small_rag_chunks} 表。
 *
 * @author zjk
 */
@Slf4j
public class SqliteChunkCatalog implements ChunkCatalog {

    private final String path;
    private final ObjectMapper objectMapper = new ObjectMapper();

    public SqliteChunkCatalog(String path) {
        this.path = path;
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
        String sql = "SELECT id, content, metadata FROM small_rag_chunks WHERE id = ? LIMIT 1";
        List<ChunkSummary> hits = query(sql, statement -> statement.setString(1, pointId));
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
            SqliteSupport.ensureSchema(connection);
            try (PreparedStatement select = connection.prepareStatement(sql)) {
                binder.bind(select);
                try (ResultSet rows = select.executeQuery()) {
                    while (rows.next()) {
                        result.add(new ChunkSummary(
                                rows.getString("id"),
                                rows.getString("content"),
                                parseMetadata(rows.getString("metadata"))));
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

    @SuppressWarnings("unchecked")
    private Map<String, Object> parseMetadata(String json) {
        if (json == null || json.isBlank()) {
            return Map.of();
        }
        try {
            Map<String, Object> metadata = objectMapper.readValue(json, Map.class);
            return metadata == null ? Map.of() : metadata;
        } catch (Exception e) {
            log.warn("解析 SQLite chunk metadata 失败，按空对象处理: {}", e.toString());
            return Map.of();
        }
    }
}
