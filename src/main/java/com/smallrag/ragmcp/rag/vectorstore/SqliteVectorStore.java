package com.smallrag.ragmcp.rag.vectorstore;

import com.smallrag.ragmcp.config.RagProperties;
import lombok.extern.slf4j.Slf4j;
import org.springframework.ai.document.Document;
import org.springframework.ai.embedding.EmbeddingModel;
import org.springframework.ai.vectorstore.SearchRequest;
import org.springframework.ai.vectorstore.VectorStore;
import org.springframework.ai.vectorstore.filter.Filter;
import tools.jackson.databind.ObjectMapper;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.PriorityQueue;
import java.util.concurrent.locks.ReentrantLock;

/**
 * SQLite 实现的内嵌向量库：chunks 表 + 纯 Java 余弦相似度检索。
 *
 * <p>不引入任何 JNI / native 扩展（CJK 依赖面为零），检索为全表扫描，
 * 复杂度 O(N × dimension)；规模建议 &lt;5 万片段，更大请使用 Qdrant 后端。
 *
 * <p>通过 WAL 模式支持一写多读（本项目为单实例），写路径用
 * {@link #writeLock} 串行化。建表与维度校验由 {@link #ensureReady()} 完成，
 * 在应用启动时（SmartInitializingSingleton）执行；维度不一致 fail-fast。
 *
 * @author zjk
 */
@Slf4j
public class SqliteVectorStore implements VectorStore {

    private final String path;
    private final int dimension;
    private final EmbeddingModel embeddingModel;
    private final ObjectMapper objectMapper;
    private final ReentrantLock writeLock;

    /**
     * 独立使用（测试 / 单组件）时自带私有写锁与默认 mapper。
     */
    public SqliteVectorStore(RagProperties properties, EmbeddingModel embeddingModel) {
        this(properties, embeddingModel, new ReentrantLock(), new ObjectMapper());
    }

    /**
     * @param writeLock 与其他写路径（{@link SqliteDocumentPointsPort}）共享的写锁，
     *                  由 {@code SqliteVectorStoreConfig} 注入，保证同一 SQLite 文件的
     *                  进程内写操作串行化
     */
    public SqliteVectorStore(RagProperties properties, EmbeddingModel embeddingModel,
            ReentrantLock writeLock) {
        this(properties, embeddingModel, writeLock, new ObjectMapper());
    }

    /**
     * @param writeLock    与其他写路径共享的写锁
     * @param objectMapper 容器管理的 JSON mapper（metadata 写入/解析与 MCP 输出同源）
     */
    public SqliteVectorStore(RagProperties properties, EmbeddingModel embeddingModel,
            ReentrantLock writeLock, ObjectMapper objectMapper) {
        this.path = properties.getVectorStore().getSqlite().getPath();
        this.dimension = properties.getVectorStore().getSqlite().getDimension();
        this.embeddingModel = embeddingModel;
        this.writeLock = writeLock;
        this.objectMapper = objectMapper;
        if (path == null || path.isBlank()) {
            throw new IllegalStateException("rag.vector-store.sqlite.path 不能为空");
        }
        if (path.startsWith(":memory:") || path.contains("mode=memory")) {
            // 每个操作都新开连接：内存库写完即丢，表现为“永远空库”，配置错误必须在启动时暴露
            throw new IllegalStateException(
                    "rag.vector-store.sqlite.path 不支持内存库（每个连接独立，数据无法跨操作保留）: " + path);
        }
    }

    /**
     * 打开数据库、创建 schema（幂等）并校验维度一致性。
     *
     * @throws IllegalStateException 无法打开、创建失败或维度不一致时
     */
    public void ensureReady() {
        try (Connection connection = SqliteSupport.open(path)) {
            verifyDimension(connection);
        } catch (SQLException e) {
            throw new IllegalStateException("SQLite 初始化失败: " + path + "，原因=" + e.getMessage(), e);
        }
        log.info("SQLite 向量库就绪: {} (维度={})", path, dimension);
    }

    /** {@inheritDoc} */
    @Override
    public void add(List<Document> documents) {
        if (documents == null || documents.isEmpty()) {
            return;
        }
        List<String> texts = new ArrayList<>(documents.size());
        for (Document document : documents) {
            texts.add(document.getText());
        }
        List<float[]> vectors;
        try {
            vectors = embeddingModel.embed(texts);
        } catch (Exception e) {
            throw new IllegalStateException("Embedding 调用失败: " + e.getMessage(), e);
        }
        if (vectors == null || vectors.size() != documents.size()) {
            throw new IllegalStateException(
                    "Embedding 返回数量与文档数不一致: expected=" + documents.size()
                            + ", actual=" + (vectors == null ? -1 : vectors.size()));
        }
        // 打开连接前先校验：维度错误 / null 向量不应进入事务，也不该以无上下文的 NPE 出现
        for (int i = 0; i < documents.size(); i++) {
            float[] vector = vectors.get(i);
            if (vector == null) {
                throw new IllegalStateException("Embedding 返回空向量: 文档序号=" + i
                        + ", documentId=" + documents.get(i).getId());
            }
            if (vector.length != dimension) {
                throw new IllegalStateException(
                        "Embedding 维度与配置不一致: 期望=" + dimension + ", 实际=" + vector.length
                                + "。请让 rag.vector-store.sqlite.dimension 与 Embedding 模型一致。");
            }
        }
        writeLock.lock();
        try (Connection connection = SqliteSupport.open(path)) {
            connection.setAutoCommit(false);
            try (PreparedStatement insert = connection.prepareStatement(
                    "INSERT OR REPLACE INTO small_rag_chunks"
                            + "(id, content, metadata, embedding, dimension,"
                            + " doc_id, chunk_type, parent_id, created_at)"
                            + " VALUES (?,?,?,?,?,?,?,?,?)")) {
                for (int i = 0; i < documents.size(); i++) {
                    Document document = documents.get(i);
                    float[] vector = vectors.get(i);
                    Map<String, Object> metadata = document.getMetadata() == null
                            ? Map.of() : document.getMetadata();
                    insert.setString(1, document.getId());
                    insert.setString(2, document.getText());
                    insert.setString(3, objectMapper.writeValueAsString(metadata));
                    insert.setBytes(4, SqliteSupport.encodeVector(vector));
                    insert.setInt(5, dimension);
                    insert.setString(6, stringValue(metadata.get("doc_id")));
                    insert.setString(7, stringValue(metadata.get("chunk_type")));
                    insert.setString(8, stringValue(metadata.get("parent_id")));
                    insert.setString(9, Instant.now().toString());
                    insert.addBatch();
                }
                insert.executeBatch();
                connection.commit();
            } catch (Exception e) {
                // 不只 SQLException：JSON 序列化失败等运行时异常同样必须显式回滚，
                // 不能依赖“关闭连接时由驱动回滚”的实现细节
                try {
                    connection.rollback();
                } catch (Exception ignored) {
                    // 回滚失败不掩盖原始失败
                }
                if (e instanceof SQLException sql) {
                    throw new IllegalStateException(
                            "SQLite 写入失败: " + path + "，原因=" + sql.getMessage(), sql);
                }
                throw e instanceof RuntimeException runtime ? runtime
                        : new IllegalStateException("SQLite 写入失败: " + path, e);
            }
        } catch (SQLException e) {
            throw new IllegalStateException("SQLite 写入失败: " + path + "，原因=" + e.getMessage(), e);
        } finally {
            writeLock.unlock();
        }
    }

    /** {@inheritDoc} */
    @Override
    public void delete(List<String> idList) {
        if (idList == null || idList.isEmpty()) {
            return;
        }
        writeLock.lock();
        try (Connection connection = SqliteSupport.open(path)) {
            connection.setAutoCommit(false);
            try {
                // 与 DocumentPointsPort.deletePoints 一致：先严格解析并规范化 UUID，
                // 非法 id 抛 IllegalArgumentException，大写 UUID 仍能命中（TEXT 主键按二进制比较）
                List<String> normalized = idList.stream()
                        .map(id -> PointIds.parsePointId(id).toString())
                        .toList();
                // 多批删除同一事务，失败整体回滚
                SqliteSupport.deleteChunksByIds(connection, normalized);
                connection.commit();
            } catch (Exception e) {
                try {
                    connection.rollback();
                } catch (Exception ignored) {
                    // 回滚失败不掩盖原始失败
                }
                throw e;
            }
        } catch (IllegalArgumentException e) {
            // 参数错误保持原类型（端口契约）：不要伪装成后端失败
            throw e;
        } catch (Exception e) {
            throw new IllegalStateException("SQLite 删除失败: " + path + "，原因=" + e.getMessage(), e);
        } finally {
            writeLock.unlock();
        }
    }

    /** {@inheritDoc} */
    @Override
    public void delete(Filter.Expression filterExpression) {
        if (filterExpression == null) {
            return;
        }
        List<SqliteFilters.Eq> pushdown = SqliteFilters.extractPushdown(filterExpression);
        writeLock.lock();
        try (Connection connection = SqliteSupport.open(path)) {
            if (pushdown != null && !pushdown.isEmpty()) {
                try (PreparedStatement delete = connection.prepareStatement(
                        "DELETE FROM small_rag_chunks WHERE " + SqliteFilters.pushdownWhere(pushdown))) {
                    bindEq(delete, pushdown);
                    delete.executeUpdate();
                }
                return;
            }
            // 表达式形态无法下推：全量扫描后用 Java 层语义计算待删 id。
            // 与 delete(List) 一致：多批删除包在同一事务里，中途失败整体回滚。
            connection.setAutoCommit(false);
            try {
                List<String> doomed = new ArrayList<>();
                try (PreparedStatement select = connection.prepareStatement(
                        "SELECT id, metadata FROM small_rag_chunks");
                     ResultSet rows = select.executeQuery()) {
                    while (rows.next()) {
                        Map<String, Object> metadata = parseMetadata(rows.getString("metadata"));
                        if (SqliteFilters.matches(filterExpression, metadata)) {
                            doomed.add(rows.getString("id"));
                        }
                    }
                }
                SqliteSupport.deleteChunksByIds(connection, doomed);
                connection.commit();
            } catch (Exception e) {
                try {
                    connection.rollback();
                } catch (Exception ignored) {
                    // 回滚失败不掩盖原始失败
                }
                if (e instanceof SQLException sql) {
                    throw new IllegalStateException(
                            "SQLite 删除失败: " + path + "，原因=" + sql.getMessage(), sql);
                }
                throw e instanceof RuntimeException runtime ? runtime
                        : new IllegalStateException("SQLite 删除失败: " + path, e);
            }
        } catch (SQLException e) {
            throw new IllegalStateException("SQLite 删除失败: " + path + "，原因=" + e.getMessage(), e);
        } finally {
            writeLock.unlock();
        }
    }

    /** {@inheritDoc} */
    @Override
    public List<Document> similaritySearch(SearchRequest request) {
        String query = request.getQuery() == null ? "" : request.getQuery();
        List<float[]> embedded;
        try {
            embedded = embeddingModel.embed(List.of(query));
        } catch (Exception e) {
            throw new IllegalStateException("Embedding 调用失败: " + e.getMessage(), e);
        }
        if (embedded == null || embedded.isEmpty()) {
            throw new IllegalStateException("Embedding 返回空向量");
        }
        float[] queryVector = embedded.get(0);
        if (queryVector == null || queryVector.length != dimension) {
            // 不能让维度错误伪装成“空结果”：cosineSimilarity 对长度不等返回 -Infinity 并被跳过
            throw new IllegalStateException(
                    "查询 Embedding 维度与配置不一致: 期望=" + dimension
                            + ", 实际=" + (queryVector == null ? "null" : queryVector.length)
                            + "。请让 rag.vector-store.sqlite.dimension 与 Embedding 模型一致。");
        }
        int topK = request.getTopK() > 0 ? request.getTopK() : SearchRequest.DEFAULT_TOP_K;
        double threshold = request.getSimilarityThreshold();
        Filter.Expression filter = request.hasFilterExpression() ? request.getFilterExpression() : null;
        List<SqliteFilters.Eq> pushdown = filter == null ? null : SqliteFilters.extractPushdown(filter);

        StringBuilder sql = new StringBuilder(
                "SELECT id, content, metadata, embedding FROM small_rag_chunks");
        if (pushdown != null && !pushdown.isEmpty()) {
            sql.append(" WHERE ").append(SqliteFilters.pushdownWhere(pushdown));
        }
        // 显式 rowid 顺序：并列分数的 tie-break 依赖扫描顺序，SQL 不保证未排序查询的顺序
        sql.append(" ORDER BY rowid");
        // 容量 topK 的最小堆：堆顶是“最差”候选（分数最低；并列时序号最大）。
        // 出堆顺序为最差→最好，反转后即分数降序、并列按插入序号升序（与旧稳定排序一致）。
        Comparator<ScoredDocument> worstFirst = Comparator
                .comparingDouble(ScoredDocument::score)
                .thenComparing(Comparator.comparingLong(ScoredDocument::sequence).reversed());
        PriorityQueue<ScoredDocument> top = new PriorityQueue<>(worstFirst);
        long sequence = 0;
        try (Connection connection = SqliteSupport.open(path)) {
            try (PreparedStatement select = connection.prepareStatement(sql.toString())) {
                if (pushdown != null && !pushdown.isEmpty()) {
                    bindEq(select, pushdown);
                }
                try (ResultSet rows = select.executeQuery()) {
                    while (rows.next()) {
                        Map<String, Object> metadata = parseMetadata(rows.getString("metadata"));
                        if (filter != null && !SqliteFilters.matches(filter, metadata)) {
                            continue;
                        }
                        float[] vector = SqliteSupport.decodeVector(rows.getBytes("embedding"));
                        double cosine = SqliteSupport.cosineSimilarity(queryVector, vector);
                        // 零向量 / 损坏向量得到 -Infinity：与 Qdrant 一致，永不进入结果
                        if (!Double.isFinite(cosine)) {
                            continue;
                        }
                        // 与 Qdrant 一致：SearchRequest 的阈值（默认 0）总是生效，
                        // 0 也会丢弃负相似度，而不是被当作“不过滤”
                        if (cosine < threshold) {
                            continue;
                        }
                        ScoredDocument candidate = new ScoredDocument(Document.builder()
                                .id(rows.getString("id"))
                                .text(rows.getString("content"))
                                // 与 Qdrant 读路径一致：整数 Long、浮点 Double（Jackson 给小整数 Integer）
                                .metadata(MetadataValues.normalizedCopy(metadata))
                                .score(cosine)
                                .build(), cosine, sequence++);
                        if (top.size() < topK) {
                            top.add(candidate);
                        } else if (worstFirst.compare(candidate, top.peek()) > 0) {
                            top.poll();
                            top.add(candidate);
                        }
                    }
                }
            }
        } catch (SQLException e) {
            throw new IllegalStateException("SQLite 检索失败: " + path + "，原因=" + e.getMessage(), e);
        }
        List<Document> results = new ArrayList<>(top.size());
        while (!top.isEmpty()) {
            results.add(top.poll().document());
        }
        Collections.reverse(results);
        return results;
    }

    /**
     * 检索候选：文档 + 相似度 + 扫描序号（并列分数时保持旧稳定排序）。
     */
    private record ScoredDocument(Document document, double score, long sequence) {
    }

    /**
     * 校验库内维度：{@code backend_meta} 与数据实际向量长度都必须与配置一致。
     *
     * <p>只信 {@code backend_meta} 会让“meta 正确、数据异维”（恢复 / 合并数据库、外部工具写入）
     * 通过启动检查：检索时 {@code cosineSimilarity} 对不等长向量全部返回 {@code -Infinity}，
     * 维度错误就伪装成“空结果”。因此 meta 命中后仍校验每行 embedding BLOB 的长度
     * （{@link SqliteSupport#decodeVector} 约定 little-endian float32，字节数 / 4 = 维数）。
     *
     * <p>代价：启动时一次有界全表扫描
     * （{@code SELECT DISTINCT length(embedding) ... LIMIT 2}）。{@code length} 只需读取
     * BLOB 头部的长度字段、不加载向量内容，{@code DISTINCT} 找到第二种长度即提前结束；
     * 没有可用的表达式索引（为此加索引会改动 schema 版本并增加每次写入的维护成本），
     * 接受这次顺序扫描。
     *
     * @param connection 已打开的连接
     * @throws SQLException           读取失败时
     * @throws IllegalStateException  meta 或库内向量维度与配置不一致时
     */
    private void verifyDimension(Connection connection) throws SQLException {
        Integer recorded = recordedDimension(connection);
        if (recorded != null && recorded != dimension) {
            throw dimensionMismatch(String.valueOf(recorded));
        }
        verifyStoredEmbeddingDimensions(connection);
        if (recorded == null) {
            // meta 行缺失（恢复 / 合并数据库、手工清理）时按校验通过的配置维度补写
            try (PreparedStatement insert = connection.prepareStatement(
                    "INSERT OR IGNORE INTO backend_meta(key, value) VALUES (?, ?)")) {
                insert.setString(1, SqliteSupport.META_KEY_DIMENSION);
                insert.setString(2, String.valueOf(dimension));
                insert.executeUpdate();
            }
        }
    }

    /**
     * 读取 {@code backend_meta.dimension}；缺失返回 null。
     *
     * @param connection 已打开的连接
     * @return 记录的维度；缺失为 null
     * @throws SQLException          读取失败时
     * @throws IllegalStateException 记录值不是有效整数时
     */
    private Integer recordedDimension(Connection connection) throws SQLException {
        try (PreparedStatement select = connection.prepareStatement(
                "SELECT value FROM backend_meta WHERE key = ?")) {
            select.setString(1, SqliteSupport.META_KEY_DIMENSION);
            try (ResultSet rows = select.executeQuery()) {
                if (!rows.next()) {
                    return null;
                }
                String raw = rows.getString("value");
                try {
                    return Integer.parseInt(raw == null ? "" : raw.trim());
                } catch (NumberFormatException e) {
                    throw new IllegalStateException("SQLite backend_meta.dimension 不是有效整数: path="
                            + path + ", value=" + raw + "；请改用新数据库文件或重建索引", e);
                }
            }
        }
    }

    /**
     * 校验库内已存向量的实际维度（BLOB 字节数 / 4）。
     *
     * <p>取 {@code DISTINCT length(embedding)} 最多两行：既能看到唯一维度，
     * 也能发现数据内本身就有多种维度。空表直接通过。
     *
     * @param connection 已打开的连接
     * @throws SQLException          读取失败时
     * @throws IllegalStateException 任一向量长度与配置维度不一致时
     */
    private void verifyStoredEmbeddingDimensions(Connection connection) throws SQLException {
        List<Integer> lengths = new ArrayList<>();
        try (Statement statement = connection.createStatement();
             ResultSet rows = statement.executeQuery(
                     "SELECT DISTINCT length(embedding) FROM small_rag_chunks"
                             + " WHERE embedding IS NOT NULL LIMIT 2")) {
            while (rows.next()) {
                lengths.add(rows.getInt(1));
            }
        }
        if (lengths.isEmpty()) {
            return;
        }
        boolean mismatch = lengths.size() > 1
                || lengths.get(0) % Float.BYTES != 0
                || lengths.get(0) / Float.BYTES != dimension;
        if (mismatch) {
            String stored = lengths.stream()
                    .map(SqliteVectorStore::describeEmbeddingLength)
                    .collect(java.util.stream.Collectors.joining(", "));
            throw dimensionMismatch(stored);
        }
    }

    /**
     * 把 embedding BLOB 的字节长度描述为维数；非 float32 对齐时保留原始字节数。
     *
     * @param bytes BLOB 字节数
     * @return 可读描述
     */
    private static String describeEmbeddingLength(int bytes) {
        return bytes % Float.BYTES == 0
                ? String.valueOf(bytes / Float.BYTES)
                : bytes + " 字节（非 float32 对齐）";
    }

    /**
     * 维度不一致的启动错误：统一列出库内维度、配置维度与修复方向。
     *
     * @param stored 库内维度描述（meta 值或实际向量维数）
     * @return 待抛出的异常
     */
    private IllegalStateException dimensionMismatch(String stored) {
        return new IllegalStateException(String.format(
                "SQLite 向量维度与配置不一致：数据库=%s, rag.vector-store.sqlite.dimension=%d。%n"
                        + "请让 dimension 与 Embedding 模型一致，或改用新数据库文件 / 重建索引。",
                stored, dimension));
    }

    private void bindEq(PreparedStatement statement, List<SqliteFilters.Eq> pushdown) throws SQLException {
        for (int i = 0; i < pushdown.size(); i++) {
            statement.setString(i + 1, pushdown.get(i).value());
        }
    }

    private Map<String, Object> parseMetadata(String json) {
        return SqliteSupport.parseMetadata(objectMapper, json);
    }

    private static String stringValue(Object value) {
        return value == null ? null : String.valueOf(value);
    }

    /**
     * @return 当前片段总数（供空库探活）；数据库不可用时抛异常，由调用方降级
     */
    public long countChunks() {
        try (Connection connection = SqliteSupport.open(path)) {
            try (PreparedStatement select = connection.prepareStatement(
                    "SELECT COUNT(*) FROM small_rag_chunks");
                 ResultSet rows = select.executeQuery()) {
                return rows.next() ? rows.getLong(1) : 0L;
            }
        } catch (SQLException e) {
            throw new IllegalStateException("SQLite 统计片段数失败: " + path + "，原因=" + e.getMessage(), e);
        }
    }

    /**
     * @return 无对应子块父块的数量（管理 / 诊断用途）；统计失败抛异常
     */
    public long countOrphanParents() {
        try (Connection connection = SqliteSupport.open(path)) {
            try (Statement statement = connection.createStatement();
                 ResultSet rows = statement.executeQuery(
                         "SELECT COUNT(*) FROM small_rag_chunks p WHERE "
                                 + SqliteSupport.ORPHAN_PARENT_PREDICATE)) {
                return rows.next() ? rows.getLong(1) : 0L;
            }
        } catch (SQLException e) {
            throw new IllegalStateException("SQLite 统计孤儿父块数失败: " + path, e);
        }
    }
}
