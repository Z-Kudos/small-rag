package com.smallrag.ragmcp.rag.vectorstore;

import lombok.extern.slf4j.Slf4j;
import tools.jackson.databind.ObjectMapper;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * SQLite 支持工具：连接（WAL + busy_timeout）、schema 创建、metadata 解析与向量编解码。
 *
 * @author zjk
 */
@Slf4j
public final class SqliteSupport {

    static final String META_KEY_DIMENSION = "dimension";

    /**
     * 当前 SQLite schema 版本（{@code PRAGMA user_version}）。
     *
     * <p>加列 / 改索引时递增版本并在 {@link #migrateToV1} 之后追加顺序迁移步骤：
     * 旧库打开时按版本逐级升级，而不是只靠 {@code CREATE ... IF NOT EXISTS}
     * （后者对已存在的表是空操作，缺列会让后续索引 / INSERT 失败）。
     */
    static final int SCHEMA_VERSION = 1;

    /** 单条 IN 语句（删除 / 按 id 查询）的 id 数上限：避免超长列表触达 SQLite 变量上限。 */
    static final int SQL_IN_BATCH_SIZE = 500;

    /**
     * 孤儿父块判定（表别名必须为 {@code p}）：父块自身没有可用 parent_id，
     * 或 parent_id 已无存活的子块引用。
     *
     * <p>计数（诊断）与清理共用同一条件，避免两处 SQL 分叉后给出矛盾结论。
     */
    static final String ORPHAN_PARENT_PREDICATE = """
            p.chunk_type = 'parent'
              AND (p.parent_id IS NULL OR TRIM(p.parent_id) = ''
                OR p.parent_id NOT IN (
                    SELECT DISTINCT c.parent_id FROM small_rag_chunks c
                    WHERE c.chunk_type IN ('child', 'chunk')
                      AND c.parent_id IS NOT NULL AND TRIM(c.parent_id) <> ''))
            """;

    /**
     * 本进程内已建好 schema 的数据库路径（规范化绝对路径）。
     *
     * <p>每个操作都会新开连接，按连接缓存不会命中；schema 只用
     * {@code CREATE ... IF NOT EXISTS} 创建且从不删除，因此按路径缓存到进程结束是安全的。
     * 多进程共享同一文件时仍由 IF NOT EXISTS 保证幂等。
     *
     * <p>已知限制：缓存只按路径记录。若在同一进程运行期间删除 / 替换 / 回滚该路径的数据库
     * 文件，需要重启进程（或改用新路径），否则不会再执行 DDL。
     */
    private static final Set<String> SCHEMA_READY = ConcurrentHashMap.newKeySet();

    private SqliteSupport() {
    }

    /**
     * 打开一个 SQLite 连接：配置 PRAGMA（WAL / busy_timeout 等）并确保 schema 已创建
     * （同一路径在本进程内只执行一次 DDL）。
     *
     * @param path 数据库文件路径（{@code :memory:} 只适合单连接探活：每连接私有库；
     *             {@link SqliteVectorStore} 会拒绝该配置）
     * @return 已配置的连接
     * @throws IllegalStateException 无法打开或初始化失败时
     */
    public static Connection open(String path) {
        if (path == null || path.isBlank()) {
            throw new IllegalStateException("SQLite 路径为空");
        }
        try {
            Path parent = Paths.get(path).toAbsolutePath().getParent();
            if (parent != null) {
                Files.createDirectories(parent);
            }
            Connection connection = DriverManager.getConnection("jdbc:sqlite:" + path);
            try {
                configure(connection);
                ensureSchema(connection, path);
            } catch (Exception e) {
                // 初始化失败必须关连接，否则 WAL 文件锁残留
                try {
                    connection.close();
                } catch (Exception ignored) {
                    // 关连接失败不掩盖原始失败
                }
                throw e;
            }
            return connection;
        } catch (Exception e) {
            throw new IllegalStateException("无法打开 SQLite 数据库: " + path + "，原因=" + e.getMessage(), e);
        }
    }

    /**
     * 配置连接的 PRAGMA（顺序敏感，见方法体注释）。
     *
     * @param connection 已打开的连接
     * @throws SQLException PRAGMA 执行失败时
     */
    static void configure(Connection connection) throws SQLException {
        try (Statement pragma = connection.createStatement()) {
            // busy_timeout 必须先于 journal_mode=WAL：切换到 WAL 需要短暂独占锁，
            // 未设置 busy_timeout 时并发打开会立刻 SQLITE_BUSY。
            pragma.execute("PRAGMA busy_timeout=5000");
            pragma.execute("PRAGMA journal_mode=WAL");
            // WAL 下的常用取舍：提交不再每次 fsync，崩溃最多丢最后一个事务
            pragma.execute("PRAGMA synchronous=NORMAL");
            pragma.execute("PRAGMA foreign_keys=ON");
            // 内存优化：限制页面缓存约 4MB，禁用 mmap，避免 native 内存随数据规模膨胀
            pragma.execute("PRAGMA cache_size=-4000");
            pragma.execute("PRAGMA mmap_size=0");
        }
    }

    /**
     * 创建 schema（幂等）。同一数据库路径在本进程内只执行一次 DDL。
     *
     * <p>内存库（{@code :memory:} / {@code mode=memory}）每连接都是独立库，不参与缓存。
     * DDL 失败不入缓存，下次调用会重试。
     *
     * @param connection 已打开的连接
     * @param path       数据库路径（用于缓存，可相对）
     * @throws SQLException DDL 失败时
     */
    static void ensureSchema(Connection connection, String path) throws SQLException {
        if (isMemoryDatabase(path)) {
            createSchema(connection);
            return;
        }
        String key = Paths.get(path).toAbsolutePath().normalize().toString();
        if (SCHEMA_READY.contains(key)) {
            return;
        }
        synchronized (SCHEMA_READY) {
            if (SCHEMA_READY.contains(key)) {
                return;
            }
            createSchema(connection);
            SCHEMA_READY.add(key);
        }
    }

    /**
     * 是否为内存库路径（F-8-8）：{@code :memory:}、{@code file::memory:}（含
     * {@code ?cache=shared} 等参数变体）与含 {@code mode=memory} 的 URI 都是每连接私有库。
     * 构造期拒绝（{@link SqliteVectorStore}）与 schema 缓存豁免共用这一份判定。
     *
     * @param path 数据库路径，可为 null
     * @return 是内存库路径时为 true
     */
    static boolean isMemoryDatabase(String path) {
        if (path == null) {
            return false;
        }
        // URI scheme / 参数不区分大小写（FILE::MEMORY:、MODE=MEMORY 与小写等价），统一小写后判定
        String value = path.strip().toLowerCase(java.util.Locale.ROOT);
        return value.startsWith(":memory:")
                || value.startsWith("file::memory:")
                || value.contains("mode=memory");
    }

    private static void createSchema(Connection connection) throws SQLException {
        int version = readUserVersion(connection);
        if (version >= SCHEMA_VERSION) {
            return;
        }
        try (Statement statement = connection.createStatement()) {
            if (version < 1) {
                migrateToV1(statement);
            }
            // 版本号最后写：迁移中途失败时不推进版本，下次打开会重试（DDL 本身幂等）
            statement.execute("PRAGMA user_version=" + SCHEMA_VERSION);
        }
    }

    private static int readUserVersion(Connection connection) throws SQLException {
        try (Statement statement = connection.createStatement();
             ResultSet rows = statement.executeQuery("PRAGMA user_version")) {
            return rows.next() ? rows.getInt(1) : 0;
        }
    }

    /**
     * v1 基线 schema：三张表 + 四个索引。
     *
     * <p>全部使用 {@code IF NOT EXISTS}：v0 旧库（user_version=0）与空库都从这里升级，
     * 旧库只补缺失的表 / 索引，不动已有数据。
     */
    private static void migrateToV1(Statement statement) throws SQLException {
        // dimension / created_at 目前只写不读：保留用于诊断与未来按时间排序，避免破坏既有库
        statement.execute("""
                CREATE TABLE IF NOT EXISTS small_rag_chunks (
                  id          TEXT PRIMARY KEY,
                  content     TEXT NOT NULL,
                  metadata    TEXT NOT NULL,
                  embedding   BLOB NOT NULL,
                  dimension   INTEGER NOT NULL,
                  doc_id      TEXT,
                  chunk_type  TEXT,
                  parent_id   TEXT,
                  created_at  TEXT NOT NULL
                )
                """);
        statement.execute("CREATE INDEX IF NOT EXISTS idx_chunks_doc_id ON small_rag_chunks(doc_id)");
        statement.execute("CREATE INDEX IF NOT EXISTS idx_chunks_chunk_type ON small_rag_chunks(chunk_type)");
        statement.execute("CREATE INDEX IF NOT EXISTS idx_chunks_parent_id ON small_rag_chunks(parent_id)");
        // 与 Qdrant 的 heading_path keyword payload 索引对称：图查询按 section 逐次查找，
        // 无索引时每次都对全表做 json_valid + json_extract。
        // 部分索引（WHERE json_valid）与查询条件一致，且损坏 metadata 行不参与索引维护
        // （否则 json_extract 会在建索引 / 插入坏行时直接报 malformed JSON）
        statement.execute("CREATE INDEX IF NOT EXISTS idx_chunks_heading_path"
                + " ON small_rag_chunks(json_extract(metadata, '$.heading_path'))"
                + " WHERE json_valid(metadata)");
        statement.execute("""
                CREATE TABLE IF NOT EXISTS reindex_state (
                  task_id    TEXT PRIMARY KEY,
                  payload    TEXT NOT NULL,
                  updated_at TEXT NOT NULL
                )
                """);
        statement.execute("""
                CREATE TABLE IF NOT EXISTS backend_meta (
                  key TEXT PRIMARY KEY,
                  value TEXT NOT NULL
                )
                """);
    }

    /**
     * 解析行内 metadata JSON：null / 空白返回空 Map；损坏 JSON 只告警并返回空 Map。
     *
     * <p>两个调用方（chunk 目录与向量库）共用同一实现，避免容错策略与日志格式分叉。
     *
     * @param mapper ObjectMapper（Jackson 3）
     * @param json   行内 JSON 文本
     * @return 可变的 metadata Map（永不返回 null）
     */
    static Map<String, Object> parseMetadata(ObjectMapper mapper, String json) {
        if (json == null || json.isBlank()) {
            return new HashMap<>();
        }
        try {
            @SuppressWarnings("unchecked")
            Map<String, Object> metadata = mapper.readValue(json, Map.class);
            return metadata == null ? new HashMap<>() : metadata;
        } catch (Exception e) {
            log.warn("解析 SQLite 行 metadata 失败，按空对象处理: {}", e.toString());
            return new HashMap<>();
        }
    }

    /**
     * 编码稠密向量为 little-endian float32 BLOB。
     *
     * @param vector 向量，不得为 null（写入 null 向量是调用方错误；
     *               读侧的 {@link #decodeVector} 才容忍 null/损坏输入）
     * @return 编码后的字节
     * @throws NullPointerException vector 为 null
     */
    public static byte[] encodeVector(float[] vector) {
        Objects.requireNonNull(vector, "vector");
        ByteBuffer buffer = ByteBuffer.allocate(vector.length * Float.BYTES).order(ByteOrder.LITTLE_ENDIAN);
        for (float value : vector) {
            buffer.putFloat(value);
        }
        return buffer.array();
    }

    /**
     * 按 id 分批删除 chunk 行（IN 占位符 + 绑定），不做事务：提交 / 回滚由调用方决定。
     *
     * @param connection 连接
     * @param ids        point id 列表
     * @return 受影响行数合计
     * @throws SQLException 任一语句失败时（已执行的批次由调用方事务语义决定是否回滚）
     */
    static int deleteChunksByIds(Connection connection, List<String> ids) throws SQLException {
        int deleted = 0;
        for (int from = 0; from < ids.size(); from += SQL_IN_BATCH_SIZE) {
            List<String> batch = ids.subList(from, Math.min(ids.size(), from + SQL_IN_BATCH_SIZE));
            String placeholders = String.join(",", batch.stream().map(id -> "?").toList());
            try (PreparedStatement delete = connection.prepareStatement(
                    "DELETE FROM small_rag_chunks WHERE id IN (" + placeholders + ")")) {
                bindIds(delete, batch);
                deleted += delete.executeUpdate();
            }
        }
        return deleted;
    }

    /**
     * 按顺序把 id 绑定为语句的前 N 个字符串参数。
     *
     * @param statement 目标语句
     * @param ids       id 列表
     * @throws SQLException 绑定失败时
     */
    static void bindIds(PreparedStatement statement, List<String> ids) throws SQLException {
        for (int i = 0; i < ids.size(); i++) {
            statement.setString(i + 1, ids.get(i));
        }
    }

    /**
     * 解码 little-endian float32 BLOB 为向量。
     *
     * <p>读侧容错：null、长度不是 4 的倍数（损坏 BLOB）都返回空数组而不是抛异常，
     * 由调用方决定空向量是跳过还是回退。
     *
     * @param blob 编码后的字节，可为 null
     * @return 解码后的向量；输入不可读时为空数组（永不返回 null）
     */
    public static float[] decodeVector(byte[] blob) {
        if (blob == null || blob.length % Float.BYTES != 0) {
            return new float[0];
        }
        ByteBuffer buffer = ByteBuffer.wrap(blob).order(ByteOrder.LITTLE_ENDIAN);
        float[] vector = new float[blob.length / Float.BYTES];
        for (int i = 0; i < vector.length; i++) {
            vector[i] = buffer.getFloat();
        }
        return vector;
    }

    /**
     * 余弦相似度。
     *
     * <p>约定：任一参数为 null、长度不等或为空数组时返回
     * {@link Double#NEGATIVE_INFINITY}（调用方据此跳过，永不进入结果）；
     * 零向量或 NaN/∞ 输入同样返回 {@code -Infinity}，而不是 NaN。
     *
     * @param a 向量 a
     * @param b 向量 b；与 a 不等长时返回 {@code -Infinity}（不可比较），不抛异常
     * @return [-1, 1] 内的相似度，或 {@code -Infinity} 表示不可比较
     */
    public static double cosineSimilarity(float[] a, float[] b) {
        if (a == null || b == null || a.length != b.length || a.length == 0) {
            return Double.NEGATIVE_INFINITY;
        }
        double dot = 0d;
        double normA = 0d;
        double normB = 0d;
        for (int i = 0; i < a.length; i++) {
            double x = a[i];
            double y = b[i];
            dot += x * y;
            normA += x * x;
            normB += y * y;
        }
        if (normA == 0d || normB == 0d) {
            return Double.NEGATIVE_INFINITY;
        }
        double result = dot / (Math.sqrt(normA) * Math.sqrt(normB));
        // NaN/∞ 输入（如损坏向量）不得以 NaN 混入结果（阈值过滤 NaN < t 恒 false 会放行）
        return Double.isFinite(result) ? result : Double.NEGATIVE_INFINITY;
    }
}
