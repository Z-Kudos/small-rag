package com.smallrag.ragmcp.rag.vectorstore;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.lang.reflect.Proxy;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * {@link SqliteSupport} 的连接配置、schema 缓存与向量工具测试。
 *
 * @author zjk
 */
class SqliteSupportTest {

    @TempDir
    Path tempDir;

    @Test
    void cosineWithNaNComponentIsNegativeInfinity() {
        assertThat(SqliteSupport.cosineSimilarity(new float[]{Float.NaN, 1f}, new float[]{1f, 1f}))
                .isEqualTo(Double.NEGATIVE_INFINITY);
    }

    @Test
    void cosineWithUnusableVectorsIsNegativeInfinity() {
        // F-8-9：零向量/不等长/null/空数组都是静默跳过路径，必须统一为 -Infinity 而不是 NaN 或异常
        assertThat(SqliteSupport.cosineSimilarity(new float[]{0f, 0f}, new float[]{1f, 1f}))
                .isEqualTo(Double.NEGATIVE_INFINITY);
        assertThat(SqliteSupport.cosineSimilarity(new float[]{1f, 0f}, new float[]{0f, 0f}))
                .isEqualTo(Double.NEGATIVE_INFINITY);
        assertThat(SqliteSupport.cosineSimilarity(new float[]{1f, 2f}, new float[]{1f, 2f, 3f}))
                .isEqualTo(Double.NEGATIVE_INFINITY);
        assertThat(SqliteSupport.cosineSimilarity(null, new float[]{1f}))
                .isEqualTo(Double.NEGATIVE_INFINITY);
        assertThat(SqliteSupport.cosineSimilarity(new float[]{1f}, null))
                .isEqualTo(Double.NEGATIVE_INFINITY);
        assertThat(SqliteSupport.cosineSimilarity(new float[0], new float[0]))
                .isEqualTo(Double.NEGATIVE_INFINITY);
    }

    @Test
    void decodeVectorToleratesNullAndCorruptBlobs() {
        // F-8-9：读侧容错——null 与非 4 倍数损坏 BLOB 返回空数组（永不抛、永不返回 null）
        assertThat(SqliteSupport.decodeVector(null)).isEmpty();
        assertThat(SqliteSupport.decodeVector(new byte[5])).isEmpty();
        assertThat(SqliteSupport.decodeVector(new byte[0])).isEmpty();
        // 对照：合法 BLOB 仍正常解码
        assertThat(SqliteSupport.decodeVector(SqliteSupport.encodeVector(new float[] {2f})))
                .containsExactly(2f);
    }

    @Test
    void ensureSchemaRunsDdlOncePerDatabasePath() throws Exception {
        String dbPath = tempDir.resolve("smallrag.sqlite").toString();
        List<String> executed = new ArrayList<>();
        // 每个操作都会新开连接：同一路径连续 5 次连接必须只在第一次执行 DDL
        for (int i = 0; i < 5; i++) {
            try (Connection real = java.sql.DriverManager.getConnection("jdbc:sqlite:" + dbPath);
                 Connection recording = recordingConnection(real, executed)) {
                SqliteSupport.ensureSchema(recording, dbPath);
            }
        }

        // 只统计 DDL（PRAGMA 不在缓存范围内）：3 张表 + 4 个索引
        assertThat(executed).filteredOn(sql -> sql.stripLeading().startsWith("CREATE")).hasSize(7);
    }

    @Test
    void schemaRecordsVersionAndMigratesLegacyDatabaseInPlace() throws Exception {
        String dbPath = tempDir.resolve("legacy.sqlite").toString();
        try (Connection connection = java.sql.DriverManager.getConnection("jdbc:sqlite:" + dbPath);
             Statement statement = connection.createStatement()) {
            // 旧库：v0 schema（无 heading_path 索引、无 user_version），已有数据必须保留
            statement.execute("""
                    CREATE TABLE small_rag_chunks (
                      id TEXT PRIMARY KEY, content TEXT NOT NULL, metadata TEXT NOT NULL,
                      embedding BLOB NOT NULL, dimension INTEGER NOT NULL, doc_id TEXT,
                      chunk_type TEXT, parent_id TEXT, created_at TEXT NOT NULL)""");
            statement.execute("INSERT INTO small_rag_chunks VALUES"
                    + " ('id-1', '正文', '{}', x'00000000', 1, 'doc-1', 'chunk', NULL, 'now')");
            assertThat(pragmaInt(statement, "PRAGMA user_version")).isZero();
        }

        try (Connection connection = SqliteSupport.open(dbPath);
             Statement statement = connection.createStatement()) {
            // 迁移后版本写入，旧数据保留，新索引已建
            assertThat(pragmaInt(statement, "PRAGMA user_version"))
                    .isEqualTo(SqliteSupport.SCHEMA_VERSION);
            try (ResultSet rows = statement.executeQuery("SELECT COUNT(*) FROM small_rag_chunks")) {
                assertThat(rows.next() ? rows.getInt(1) : -1).isEqualTo(1);
            }
            try (ResultSet rows = statement.executeQuery(
                    "SELECT name FROM sqlite_master WHERE type = 'index' AND name = 'idx_chunks_heading_path'")) {
                assertThat(rows.next()).isTrue();
            }
        }
    }

    @Test
    void schemaSkipsDdlWhenDatabaseVersionIsCurrent() throws Exception {
        String dbPath = tempDir.resolve("current.sqlite").toString();
        List<String> executed = new ArrayList<>();
        try (Connection real = java.sql.DriverManager.getConnection("jdbc:sqlite:" + dbPath)) {
            try (Statement statement = real.createStatement()) {
                statement.execute("PRAGMA user_version=" + SqliteSupport.SCHEMA_VERSION);
            }
            try (Connection recording = recordingConnection(real, executed)) {
                SqliteSupport.ensureSchema(recording, dbPath);
            }
        }

        // 版本已是最新：不得重复执行任何建表/建索引 DDL（未来迁移只在版本落后时执行）
        assertThat(executed).filteredOn(sql -> sql.stripLeading().startsWith("CREATE")).isEmpty();
    }

    @Test
    void headingPathQueryUsesExpressionIndex() throws Exception {
        String dbPath = tempDir.resolve("smallrag.sqlite").toString();
        try (Connection connection = SqliteSupport.open(dbPath);
             Statement statement = connection.createStatement()) {
            try (ResultSet rows = statement.executeQuery(
                    "EXPLAIN QUERY PLAN SELECT id, content, metadata FROM small_rag_chunks"
                            + " WHERE json_valid(metadata)"
                            + " AND json_extract(metadata, '$.heading_path') = '指南 > 安装'")) {
                List<String> details = new ArrayList<>();
                while (rows.next()) {
                    details.add(rows.getString("detail"));
                }
                // Qdrant 对 heading_path 建 keyword 索引；SQLite 后端必须对称，否则每个 section 全表扫描
                assertThat(details).anyMatch(detail -> detail.contains("idx_chunks_heading_path"));
            }
        }
    }

    @Test
    void encodeVectorRejectsNullAndRoundTrips() {
        // 读侧 decodeVector 容忍 null/损坏输入，写侧 null 是调用方错误
        assertThatThrownBy(() -> SqliteSupport.encodeVector(null))
                .isInstanceOf(NullPointerException.class)
                .hasMessageContaining("vector");

        float[] vector = {1.5f, -2f, 0f};
        assertThat(SqliteSupport.decodeVector(SqliteSupport.encodeVector(vector)))
                .containsExactly(vector);
    }

    @Test
    void busyTimeoutIsSetBeforeWalMode() throws Exception {
        String dbPath = tempDir.resolve("smallrag.sqlite").toString();
        List<String> executed = new ArrayList<>();
        // 代理连接也纳入 try-with-resources：不然它会比 real 多活一轮，共享文件锁场景下可能 SQLITE_BUSY
        try (Connection real = SqliteSupport.open(dbPath);
             Connection recording = recordingConnection(real, executed)) {

            SqliteSupport.configure(recording);

            int busyTimeout = executed.indexOf("PRAGMA busy_timeout=5000");
            int wal = executed.indexOf("PRAGMA journal_mode=WAL");
            // 切换 WAL 需要短暂独占锁：busy_timeout 必须先就位，否则并发打开立即 SQLITE_BUSY
            assertThat(busyTimeout).isGreaterThanOrEqualTo(0).isLessThan(wal);
            assertThat(executed).contains("PRAGMA synchronous=NORMAL");
        }
    }

    @Test
    void connectionPragmasEnableWalBusyTimeoutAndNormalSynchronous() throws Exception {
        String dbPath = tempDir.resolve("smallrag.sqlite").toString();
        try (Connection connection = SqliteSupport.open(dbPath);
             Statement statement = connection.createStatement()) {
            assertThat(pragmaString(statement, "PRAGMA journal_mode")).isEqualTo("wal");
            assertThat(pragmaInt(statement, "PRAGMA busy_timeout")).isEqualTo(5000);
            // WAL 下 synchronous=NORMAL(1)：提交不再每次 fsync
            assertThat(pragmaInt(statement, "PRAGMA synchronous")).isEqualTo(1);
        }
    }

    private static int pragmaInt(Statement statement, String pragma) throws Exception {
        try (ResultSet rows = statement.executeQuery(pragma)) {
            return rows.next() ? rows.getInt(1) : -1;
        }
    }

    private static String pragmaString(Statement statement, String pragma) throws Exception {
        try (ResultSet rows = statement.executeQuery(pragma)) {
            return rows.next() ? rows.getString(1) : null;
        }
    }

    private static Connection recordingConnection(Connection delegate, List<String> executedSql) {
        ClassLoader loader = SqliteSupportTest.class.getClassLoader();
        return (Connection) Proxy.newProxyInstance(loader, new Class<?>[] { Connection.class },
                (proxy, method, args) -> {
                    Object result = method.invoke(delegate, args);
                    if ("createStatement".equals(method.getName()) && result instanceof Statement statement) {
                        return Proxy.newProxyInstance(loader, new Class<?>[] { Statement.class },
                                (statementProxy, statementMethod, statementArgs) -> {
                                    if ("execute".equals(statementMethod.getName())
                                            && statementArgs != null
                                            && statementArgs[0] instanceof String sql) {
                                        executedSql.add(sql);
                                    }
                                    return statementMethod.invoke(statement, statementArgs);
                                });
                    }
                    return result;
                });
    }
}
