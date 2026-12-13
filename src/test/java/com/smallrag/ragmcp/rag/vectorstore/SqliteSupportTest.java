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

        // 只统计 DDL（PRAGMA 不在缓存范围内）：3 张表 + 3 个索引
        assertThat(executed).filteredOn(sql -> sql.stripLeading().startsWith("CREATE")).hasSize(6);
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
        try (Connection real = SqliteSupport.open(dbPath)) {
            List<String> executed = new ArrayList<>();
            Connection recording = recordingConnection(real, executed);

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
