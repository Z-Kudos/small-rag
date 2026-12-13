package com.smallrag.ragmcp.rag.vectorstore;

import com.smallrag.ragmcp.config.RagProperties;
import com.smallrag.ragmcp.rag.reindex.ReindexStateStore;
import com.smallrag.ragmcp.rag.reindex.ReindexTaskService;
import com.smallrag.ragmcp.rag.reindex.SqliteReindexStateBackend;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.ai.document.Document;
import org.springframework.ai.embedding.EmbeddingModel;
import org.springframework.ai.vectorstore.SearchRequest;
import org.springframework.ai.vectorstore.filter.Filter;
import org.springframework.ai.vectorstore.filter.FilterExpressionBuilder;

import java.lang.reflect.Proxy;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.ReentrantLock;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * {@link SqliteVectorStore} 的功能测试（临时文件 SQLite + 确定性哈希向量模型）。
 *
 * @author zjk
 */
class SqliteVectorStoreTest {

    @TempDir
    Path tempDir;

    private String dbPath;

    @BeforeEach
    void setUp() {
        dbPath = tempDir.resolve("smallrag.sqlite").toString();
    }

    private RagProperties properties(int dimension) {
        RagProperties properties = new RagProperties();
        properties.getVectorStore().setType("sqlite");
        properties.getVectorStore().getSqlite().setPath(dbPath);
        properties.getVectorStore().getSqlite().setDimension(dimension);
        return properties;
    }

    private static Document document(String docId, String chunkType, String parentId, String text) {
        return Document.builder()
                .id(UUID.randomUUID().toString())
                .text(text)
                .metadata(Map.of(
                        "doc_id", docId,
                        "chunk_type", chunkType,
                        "parent_id", parentId))
                .build();
    }

    @Test
    void addAndSearchReturnsScoredResultsInDescendingOrder() {
        EmbeddingModel model = TestEmbeddingModels.hashing(32);
        SqliteVectorStore store = new SqliteVectorStore(properties(32), model);
        store.ensureReady();
        store.add(List.of(
                document("d1", "child", "p1", "向量数据库负责存储向量并做相似度检索"),
                document("d2", "child", "p2", "完全无关的内容：今天天气晴朗适合出门散步"),
                document("d3", "child", "p3", "向量检索基于余弦相似度计算")));

        List<Document> hits = store.similaritySearch(SearchRequest.builder()
                .query("向量检索原理")
                .topK(10)
                .similarityThreshold(0.0)
                .build());

        assertThat(hits).isNotEmpty();
        for (int i = 1; i < hits.size(); i++) {
            assertThat(hits.get(i - 1).getScore()).isGreaterThanOrEqualTo(hits.get(i).getScore());
        }
        assertThat(hits).allSatisfy(document -> assertThat(document.getScore()).isBetween(-1.0, 1.0));
    }

    @Test
    void searchAppliesSimilarityThreshold() {
        EmbeddingModel model = TestEmbeddingModels.hashing(32);
        SqliteVectorStore store = new SqliteVectorStore(properties(32), model);
        store.ensureReady();
        store.add(List.of(
                document("d1", "child", "p1", "向量数据库负责存储向量"),
                document("d2", "child", "p2", "完全无关的内容：今天天气晴朗适合出门散步")));

        List<Document> noFilter = store.similaritySearch(SearchRequest.builder()
                .query("向量数据库")
                .topK(10)
                .similarityThreshold(0.0)
                .build());
        assertThat(noFilter).hasSize(2);

        List<Document> filtered = store.similaritySearch(SearchRequest.builder()
                .query("向量数据库")
                .topK(10)
                .similarityThreshold(1.0)
                .build());
        assertThat(filtered).isEmpty();
    }

    @Test
    void searchAppliesChunkTypeFilterExpression() {
        EmbeddingModel model = TestEmbeddingModels.hashing(32);
        SqliteVectorStore store = new SqliteVectorStore(properties(32), model);
        store.ensureReady();
        Document child = document("d1", "child", "p1", "向量数据库负责存储向量");
        Document parent = document("d1", "parent", "p1", "向量数据库负责存储向量");
        store.add(List.of(child, parent));

        List<Document> hits = store.similaritySearch(SearchRequest.builder()
                .query("向量数据库")
                .topK(10)
                .similarityThreshold(0.0)
                .filterExpression(new FilterExpressionBuilder().eq("chunk_type", "child").build())
                .build());

        assertThat(hits).isNotEmpty();
        assertThat(hits).allSatisfy(document ->
                assertThat(document.getMetadata().get("chunk_type")).isEqualTo("child"));
    }

    @Test
    void tagsInSearchAndOrDeleteUseJavaFallback() {
        EmbeddingModel model = TestEmbeddingModels.hashing(32);
        SqliteVectorStore store = new SqliteVectorStore(properties(32), model);
        store.ensureReady();
        store.add(List.of(
                Document.builder().id(UUID.randomUUID().toString()).text("标签检索甲")
                        .metadata(Map.of("doc_id", "d1", "tags", List.of("rag", "检索"))).build(),
                Document.builder().id(UUID.randomUUID().toString()).text("标签检索乙")
                        .metadata(Map.of("doc_id", "d2", "tags", List.of("运维"))).build(),
                Document.builder().id(UUID.randomUUID().toString()).text("标签检索丙")
                        .metadata(Map.of("doc_id", "d3", "tags", List.of("其他"))).build()));

        // tags IN 不是可下推形态：走 Java 兜底过滤
        List<Document> hits = store.similaritySearch(SearchRequest.builder()
                .query("标签检索")
                .topK(10)
                .similarityThreshold(0.0)
                .filterExpression(new FilterExpressionBuilder().in("tags", "rag", "运维").build())
                .build());
        assertThat(hits).extracting(document -> document.getMetadata().get("doc_id"))
                .containsExactlyInAnyOrder("d1", "d2");

        // OR 同样不可下推：删除必须走 Java 兜底
        store.delete(new Filter.Expression(Filter.ExpressionType.OR,
                new Filter.Expression(Filter.ExpressionType.EQ,
                        new Filter.Key("doc_id"), new Filter.Value("d1")),
                new Filter.Expression(Filter.ExpressionType.EQ,
                        new Filter.Key("doc_id"), new Filter.Value("d3"))));
        assertThat(store.countChunks()).isEqualTo(1);
    }

    @Test
    void inMemoryDatabasePathIsRejected() {
        RagProperties memory = properties(32);
        memory.getVectorStore().getSqlite().setPath(":memory:");

        // 每个操作新开连接：内存库写完即丢，必须 fail-fast 而不是静默空库
        assertThatThrownBy(() -> new SqliteVectorStore(memory, TestEmbeddingModels.hashing(32)))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("内存库");
    }

    @Test
    void deleteByIdListRemovesDocuments() {
        EmbeddingModel model = TestEmbeddingModels.hashing(32);
        SqliteVectorStore store = new SqliteVectorStore(properties(32), model);
        store.ensureReady();
        Document document = document("d1", "child", "p1", "向量数据库负责存储向量");
        store.add(List.of(document));
        assertThat(store.countChunks()).isEqualTo(1);

        store.delete(List.of(document.getId()));

        assertThat(store.countChunks()).isZero();
    }

    @Test
    void deleteByFilterRemovesByDocId() {
        EmbeddingModel model = TestEmbeddingModels.hashing(32);
        SqliteVectorStore store = new SqliteVectorStore(properties(32), model);
        store.ensureReady();
        store.add(List.of(
                document("keep", "child", "p1", "需要保留的文档"),
                document("drop", "child", "p2", "需要删除的文档"),
                document("drop", "parent", "p2", "需要删除的父块")));

        store.delete(new FilterExpressionBuilder().eq("doc_id", "drop").build());

        assertThat(store.countChunks()).isEqualTo(1);
    }

    @Test
    void embeddingDimensionMismatchFailsFastOnAdd() {
        // 配置期望 32 维，但 Embedding 实际返回 8 维
        EmbeddingModel model = TestEmbeddingModels.hashing(8);
        SqliteVectorStore store = new SqliteVectorStore(properties(32), model);
        store.ensureReady();

        assertThatThrownBy(() -> store.add(List.of(document("d1", "child", "p1", "任意文本"))))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("维度");
        // 维度检查在批量写入前：失败不得留下部分写入
        assertThat(store.countChunks()).isZero();
    }

    @Test
    void ensureReadyFailsWhenRecordedDimensionDiffers() {
        EmbeddingModel model = TestEmbeddingModels.hashing(16);
        new SqliteVectorStore(properties(16), model).ensureReady();

        SqliteVectorStore mismatched = new SqliteVectorStore(properties(32), model);

        assertThatThrownBy(mismatched::ensureReady)
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("维度");
    }

    @Test
    void sqliteReindexStateBackendRoundTripsPersistedTasks() {
        ReindexTaskService.ReindexTaskView view = new ReindexTaskService.ReindexTaskView(
                "task-1", "rebuild", "RUNNING", 10, 3, 1, 0, 30,
                null, null, false, false, "2026-11-11T00:00:00Z", null, false, null, false, null);
        ReindexStateStore.PersistedTask task =
                new ReindexStateStore.PersistedTask(view, true, Set.of("doc-1"));
        SqliteReindexStateBackend backend =
                new SqliteReindexStateBackend(new tools.jackson.databind.ObjectMapper(), dbPath);

        backend.save(task);

        List<ReindexStateStore.PersistedTask> loaded = backend.loadAll();
        assertThat(loaded).hasSize(1);
        assertThat(loaded.get(0).view().taskId()).isEqualTo("task-1");
        assertThat(loaded.get(0).completedDocumentIds()).containsExactly("doc-1");

        backend.delete("task-1");
        assertThat(backend.loadAll()).isEmpty();
    }

    @Test
    void reindexStateOrdersByInstantNotString() {
        SqliteReindexStateBackend backend =
                new SqliteReindexStateBackend(new tools.jackson.databind.ObjectMapper(), dbPath);
        backend.save(persistedTask("early", "2026-01-01T00:00:00Z"));
        backend.save(persistedTask("later", "2026-01-01T00:00:00.500Z"));

        // 字典序会因 '.' < 'Z' 把 .500Z 排在 00Z 之前
        assertThat(backend.loadAll())
                .extracting(task -> task.view().taskId())
                .containsExactly("early", "later");
    }

    private static ReindexStateStore.PersistedTask persistedTask(String taskId, String startedAt) {
        ReindexTaskService.ReindexTaskView view = new ReindexTaskService.ReindexTaskView(
                taskId, "reindex", "interrupted", 1, 0, 0, 0, 0,
                null, startedAt, false, false, startedAt, null, false, null, false, null);
        return new ReindexStateStore.PersistedTask(view, false, Set.of());
    }

    @Test
    void sqliteDocumentPointsPortFindAndDeleteWork() {
        EmbeddingModel model = TestEmbeddingModels.hashing(32);
        SqliteVectorStore store = new SqliteVectorStore(properties(32), model);
        store.ensureReady();
        store.add(List.of(
                document("d1", "child", "p1", "甲的文档片段"),
                document("d1", "child", "p1", "甲的另一个片段"),
                document("d2", "child", "p2", "乙的文档片段")));
        SqliteDocumentPointsPort port = new SqliteDocumentPointsPort(dbPath);

        Optional<Set<String>> found = port.findPointIds("d1");

        assertThat(found).isPresent();
        assertThat(found.get()).hasSize(2);

        port.deletePoints(found.get());

        assertThat(store.countChunks()).isEqualTo(1);
    }

    @Test
    void sqliteDocumentPointsPortShortCircuitsNullAndBlankDocId() {
        // 路径指向目录：一旦真的打开数据库就会失败并回退 Optional.empty()
        SqliteDocumentPointsPort port = new SqliteDocumentPointsPort(tempDir.toString());

        // 端口契约：null / 空白 docId 返回空集且不查库
        assertThat(port.findPointIds(null)).isEqualTo(Optional.of(Set.of()));
        assertThat(port.findPointIds("   ")).isEqualTo(Optional.of(Set.of()));
    }

    @Test
    void sqliteDocumentPointsPortCleansOrphanParents() {
        EmbeddingModel model = TestEmbeddingModels.hashing(32);
        SqliteVectorStore store = new SqliteVectorStore(properties(32), model);
        store.ensureReady();
        // liveParent 有子块；orphanParent 没有
        store.add(List.of(
                Document.builder().id(PointIds.parentPointUuid("live").toString()).text("活父块")
                        .metadata(Map.of("doc_id", "d1", "chunk_type", "parent", "parent_id", "live"))
                        .build(),
                Document.builder().id(PointIds.parentPointUuid("orphan").toString()).text("孤儿父块")
                        .metadata(Map.of("doc_id", "d1", "chunk_type", "parent", "parent_id", "orphan"))
                        .build(),
                Document.builder().id(PointIds.chunkPointUuid("d1", "sig", 0).toString()).text("子块")
                        .metadata(Map.of("doc_id", "d1", "chunk_type", "child", "parent_id", "live"))
                        .build()));
        SqliteDocumentPointsPort port = new SqliteDocumentPointsPort(dbPath);

        CleanupResult result = port.cleanupOrphans();

        assertThat(result.parentPoints()).isEqualTo(2);
        assertThat(result.orphanParents()).isEqualTo(1);
        assertThat(store.countOrphanParents()).isZero();
    }

    @Test
    void deleteByIdListBatchesBeyondSqliteVariableLimit() {
        EmbeddingModel model = TestEmbeddingModels.hashing(32);
        SqliteVectorStore store = new SqliteVectorStore(properties(32), model);
        store.ensureReady();

        // 超过 SQLite 变量上限（32766）的 id 列表必须分批删除，不得抛 'too many SQL variables'
        java.util.List<String> ids = java.util.stream.IntStream.range(0, 40_000)
                .mapToObj(i -> UUID.randomUUID().toString())
                .toList();
        org.assertj.core.api.Assertions.assertThatCode(() -> store.delete(ids))
                .doesNotThrowAnyException();
    }

    @Test
    void equalScoresKeepInsertionOrder() {
        EmbeddingModel model = TestEmbeddingModels.fixed(new float[] { 1f, 0f, 0f });
        SqliteVectorStore store = new SqliteVectorStore(properties(3), model);
        store.ensureReady();
        List<Document> documents = List.of(
                document("d1", "child", "p1", "第一行"),
                document("d2", "child", "p2", "第二行"),
                document("d3", "child", "p3", "第三行"),
                document("d4", "child", "p4", "第四行"));
        store.add(documents);

        List<Document> hits = store.similaritySearch(SearchRequest.builder()
                .query("任意")
                .topK(2)
                .similarityThreshold(0.0)
                .build());

        // 分数完全相等时与旧稳定排序一致：按插入顺序取前 topK 个
        assertThat(hits).extracting(Document::getId)
                .containsExactly(documents.get(0).getId(), documents.get(1).getId());
    }

    @Test
    void nonPositiveThresholdMatchesQdrant() {
        EmbeddingModel model = TestEmbeddingModels.hashing(32);
        SqliteVectorStore store = new SqliteVectorStore(properties(32), model);
        store.ensureReady();
        Document normal = document("d1", "child", "p1", "向量数据库负责存储向量");
        // 空白文本 → 零向量 → 余弦为 -Infinity：不得以该分数进入结果
        Document zeroVector = document("d2", "child", "p2", " ");
        store.add(List.of(normal, zeroVector));

        // SearchRequest 校验阈值必须落在 [0,1]：0 即“不过滤”语义，与默认值一致
        List<Document> noThreshold = store.similaritySearch(SearchRequest.builder()
                .query("向量数据库").topK(10).build());
        List<Document> zeroThreshold = store.similaritySearch(SearchRequest.builder()
                .query("向量数据库").topK(10).similarityThreshold(0.0).build());

        assertThat(zeroThreshold).allSatisfy(document ->
                assertThat(document.getScore()).isFinite());
        assertThat(zeroThreshold).extracting(Document::getId)
                .containsExactlyElementsOf(noThreshold.stream().map(Document::getId).toList());
        assertThat(zeroThreshold).extracting(Document::getId).doesNotContain(zeroVector.getId());
    }

    @Test
    void cosineWithNaNComponentIsNegativeInfinity() {
        assertThat(SqliteSupport.cosineSimilarity(new float[]{Float.NaN, 1f}, new float[]{1f, 1f}))
                .isEqualTo(Double.NEGATIVE_INFINITY);
    }

    @Test
    void blankDocIdCatalogBehavesLikeQdrantUnfiltered() {
        EmbeddingModel model = TestEmbeddingModels.hashing(32);
        SqliteVectorStore store = new SqliteVectorStore(properties(32), model);
        store.ensureReady();
        store.add(List.of(document("d1", "child", "p1", "片段正文")));

        SqliteChunkCatalog catalog = new SqliteChunkCatalog(dbPath);

        assertThat(catalog.listChunks("")).hasSize(1);
        assertThat(catalog.listChunks("d1")).hasSize(1);
        assertThat(catalog.listChunks("missing")).isEmpty();
    }

    @Test
    void vectorStoreAndPointsPortSerializeOnSharedWriteLock() throws Exception {
        EmbeddingModel model = TestEmbeddingModels.hashing(3);
        ReentrantLock shared = new ReentrantLock();
        SqliteVectorStore store = new SqliteVectorStore(properties(3), model, shared);
        store.ensureReady();
        Document first = document("d1", "child", "p1", "第一个片段");
        store.add(List.of(first));
        SqliteDocumentPointsPort port = new SqliteDocumentPointsPort(dbPath, shared);
        ExecutorService executor = Executors.newFixedThreadPool(2);
        try {
            shared.lock();
            Future<?> portWrite;
            Future<?> storeWrite;
            try {
                portWrite = executor.submit(() -> port.deletePoints(Set.of(first.getId())));
                assertThat(awaitQueued(shared, 1)).isTrue();
                storeWrite = executor.submit(
                        () -> store.add(List.of(document("d2", "child", "p2", "第二个片段"))));
                assertThat(awaitQueued(shared, 2)).isTrue();
                assertThat(portWrite.isDone()).isFalse();
                assertThat(storeWrite.isDone()).isFalse();
            } finally {
                shared.unlock();
            }
            portWrite.get(5, TimeUnit.SECONDS);
            storeWrite.get(5, TimeUnit.SECONDS);
        } finally {
            executor.shutdownNow();
        }
        assertThat(store.countChunks()).isEqualTo(1);
    }

    private static boolean awaitQueued(ReentrantLock lock, int expected) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (System.nanoTime() < deadline) {
            if (lock.getQueueLength() >= expected) {
                return true;
            }
            Thread.sleep(10);
        }
        return lock.getQueueLength() >= expected;
    }

    @Test
    void ensureSchemaRunsDdlOncePerDatabasePath() throws Exception {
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
    void busyTimeoutIsSetBeforeWalMode() throws Exception {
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
        ClassLoader loader = SqliteVectorStoreTest.class.getClassLoader();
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
