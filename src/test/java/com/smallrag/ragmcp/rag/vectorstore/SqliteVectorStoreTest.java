package com.smallrag.ragmcp.rag.vectorstore;

import com.smallrag.ragmcp.config.RagProperties;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.ai.document.Document;
import org.springframework.ai.embedding.EmbeddingModel;
import org.springframework.ai.vectorstore.SearchRequest;
import org.springframework.ai.vectorstore.filter.Filter;
import org.springframework.ai.vectorstore.filter.FilterExpressionBuilder;

import java.nio.file.Path;
import java.sql.Connection;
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
        // 相关文档必须排在无关文档之前，而不是只验证“有序”
        assertThat(hits.getFirst().getText()).contains("向量");
        assertThat(store.similaritySearch(SearchRequest.builder()
                .query("向量检索原理").topK(1).similarityThreshold(0.0).build())).hasSize(1);
    }

    @Test
    void searchMetadataNumbersMatchQdrantTypes() {
        EmbeddingModel model = TestEmbeddingModels.hashing(32);
        SqliteVectorStore store = new SqliteVectorStore(properties(32), model);
        store.ensureReady();
        store.add(List.of(Document.builder()
                .id(UUID.randomUUID().toString())
                .text("向量检索")
                .metadata(Map.of("doc_id", "d1", "chunk_index", 3))
                .build()));

        List<Document> hits = store.similaritySearch(SearchRequest.builder()
                .query("向量检索").topK(10).similarityThreshold(0.0).build());

        // Qdrant 的 INTEGER payload 读回是 Long：SQLite（Jackson）给 Integer 时必须归一
        assertThat(hits).singleElement().satisfies(hit ->
                assertThat(hit.getMetadata().get("chunk_index")).isEqualTo(3L));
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
        // F-8-8： :memory: 与 file: URI 拼写（file::memory:、cache=shared 变体、mode=memory）
        // 都是每连接私有内存库，必须统一在构造期拒绝，不得只认一种形态
        for (String path : new String[] {
                ":memory:", "file::memory:", "file::memory:?cache=shared", "file:memdb1?mode=memory",
                // F-8-8 大写拼写与小写同等对待（URI scheme 不区分大小写）
                "FILE::MEMORY:", "File::Memory:", "FILE:MEMDB1?MODE=MEMORY"}) {
            RagProperties memory = properties(32);
            memory.getVectorStore().getSqlite().setPath(path);

            // 每个操作新开连接：内存库写完即丢，必须 fail-fast 而不是静默空库
            assertThatThrownBy(() -> new SqliteVectorStore(memory, TestEmbeddingModels.hashing(32)))
                    .as("path=%s 应被拒绝", path)
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining("内存库");
        }
    }

    @Test
    void addNormalizesUppercasePointIdToLowercase() {
        EmbeddingModel model = TestEmbeddingModels.hashing(32);
        SqliteVectorStore store = new SqliteVectorStore(properties(32), model);
        store.ensureReady();
        UUID pointId = UUID.randomUUID();
        // 写路径规范化（F-8-1）：大写 id 入库后按小写规范形式读回/删除，
        // 否则 findPointIds 枚举出小写形式却删不到大写行（TEXT 二进制比较）
        store.add(List.of(Document.builder()
                .id(pointId.toString().toUpperCase(java.util.Locale.ROOT))
                .text("向量数据库负责存储向量")
                .metadata(Map.of("doc_id", "d1", "chunk_type", "chunk"))
                .build()));

        assertThat(store.similaritySearch(SearchRequest.builder()
                .query("向量数据库负责存储向量").topK(1).similarityThreshold(0.0).build()))
                .singleElement()
                .satisfies(hit -> assertThat(hit.getId()).isEqualTo(pointId.toString()));
        store.delete(List.of(pointId.toString()));
        assertThat(store.countChunks()).isZero();
    }

    @Test
    void addRejectsNonUuidPointId() {
        SqliteVectorStore store = new SqliteVectorStore(properties(32), TestEmbeddingModels.hashing(32));
        store.ensureReady();

        // F-8-1：非 UUID id 在写入时即拒绝，与读/删路径的严格解析同一口径
        assertThatThrownBy(() -> store.add(List.of(Document.builder()
                .id("not-a-uuid").text("任意文本")
                .metadata(Map.of("doc_id", "d1", "chunk_type", "chunk"))
                .build())))
                .isInstanceOf(IllegalArgumentException.class);
        assertThat(store.countChunks()).isZero();
    }

    @Test
    void deleteByIdListRemovesDocuments() {
        EmbeddingModel model = TestEmbeddingModels.hashing(32);
        SqliteVectorStore store = new SqliteVectorStore(properties(32), model);
        store.ensureReady();
        Document document = document("d1", "child", "p1", "向量数据库负责存储向量");
        store.add(List.of(document));
        assertThat(store.countChunks()).isEqualTo(1);

        // 与端口契约一致：UUID 大小写不敏感（id 列是 TEXT，直接按二进制比较会静默不删）
        store.delete(List.of(document.getId().toUpperCase(java.util.Locale.ROOT)));

        assertThat(store.countChunks()).isZero();
    }

    @Test
    void deleteByIdListRejectsInvalidIdInsteadOfSilentlyDoingNothing() {
        SqliteVectorStore store = new SqliteVectorStore(properties(32), TestEmbeddingModels.hashing(32));
        store.ensureReady();
        Document document = document("d1", "child", "p1", "向量数据库负责存储向量");
        store.add(List.of(document));

        assertThatThrownBy(() -> store.delete(List.of("not-a-uuid")))
                .isInstanceOf(IllegalArgumentException.class);
        assertThat(store.countChunks()).isEqualTo(1);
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
    void sqliteDocumentPointsPortFetchParentsFiltersByRequestedIds() {
        EmbeddingModel model = TestEmbeddingModels.hashing(32);
        SqliteVectorStore store = new SqliteVectorStore(properties(32), model);
        store.ensureReady();
        store.add(List.of(
                Document.builder().id(PointIds.parentPointUuid("doc-1#p0").toString())
                        .text("父块一正文")
                        .metadata(Map.of("doc_id", "doc-1", "chunk_type", "parent", "parent_id", "doc-1#p0"))
                        .build(),
                Document.builder().id(PointIds.parentPointUuid("doc-1#p1").toString())
                        .text("父块二正文")
                        .metadata(Map.of("doc_id", "doc-1", "chunk_type", "parent", "parent_id", "doc-1#p1"))
                        .build()));
        SqliteDocumentPointsPort port = new SqliteDocumentPointsPort(dbPath);

        Map<String, ParentPoint> fetched = port.fetchParents(Set.of("doc-1#p1"));

        // 区分度：忽略入参时这里会同时拿到 p0
        assertThat(fetched).containsOnlyKeys("doc-1#p1");
        assertThat(fetched.get("doc-1#p1").text()).isEqualTo("父块二正文");
        assertThat(fetched.get("doc-1#p1").pointId())
                .isEqualTo(PointIds.parentPointUuid("doc-1#p1").toString());
        assertThat(port.fetchParents(Set.of("missing"))).isEmpty();
        assertThat(port.fetchParents(null)).isEmpty();
        assertThat(port.fetchParents(Set.of())).isEmpty();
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
                        .build(),
                // legacy 片段：没有 chunk_type，清理必须同样覆盖
                Document.builder().id(PointIds.chunkPointUuid("d1", "sig", 1).toString()).text("旧片段")
                        .metadata(Map.of("doc_id", "d1"))
                        .build()));
        SqliteDocumentPointsPort port = new SqliteDocumentPointsPort(dbPath);

        CleanupResult result = port.cleanupOrphans();

        assertThat(result.parentPoints()).isEqualTo(2);
        assertThat(result.orphanParents()).isEqualTo(1);
        assertThat(result.legacyPoints()).isEqualTo(1);
        // 直接断言清理后的真实数据：孤儿父块与 legacy 片段都已删除，活父块与子块保留
        assertThat(port.findPointIds("d1").orElseThrow())
                .contains(PointIds.parentPointUuid("live").toString(),
                        PointIds.chunkPointUuid("d1", "sig", 0).toString())
                .doesNotContain(PointIds.parentPointUuid("orphan").toString(),
                        PointIds.chunkPointUuid("d1", "sig", 1).toString());
    }

    @Test
    void cleanupParentPointsCountsOnlyUuidParseableParents() throws Exception {
        EmbeddingModel model = TestEmbeddingModels.hashing(32);
        SqliteVectorStore store = new SqliteVectorStore(properties(32), model);
        store.ensureReady();
        store.add(List.of(
                Document.builder().id(PointIds.parentPointUuid("live").toString()).text("活父块")
                        .metadata(Map.of("doc_id", "d1", "chunk_type", "parent", "parent_id", "live"))
                        .build(),
                Document.builder().id(PointIds.chunkPointUuid("d1", "sig", 0).toString()).text("子块")
                        .metadata(Map.of("doc_id", "d1", "chunk_type", "child", "parent_id", "live"))
                        .build()));
        // 外部工具/旧数据可能写入非 UUID 的父块行（add 写路径已拒绝，此处直插模拟存量）：
        // CleanupResult.parentPoints 双后端口径统一为“可解析 UUID 的父块数”（F-8-6），非 UUID 行不计入
        try (Connection connection = SqliteSupport.open(dbPath);
             var insert = connection.prepareStatement(
                     "INSERT INTO small_rag_chunks"
                             + "(id, content, metadata, embedding, dimension, doc_id, chunk_type,"
                             + " parent_id, created_at) VALUES (?,?,?,?,?,?,?,?,?)")) {
            insert.setString(1, "bogus-parent-id");
            insert.setString(2, "存量父块");
            // parent_id 指向不存在的子块引用：该行是真正的孤儿父块行（非 UUID），
            // 清理须按行删除而不只是不计入 parentPoints（F-8-6 删除不变式）
            insert.setString(3, "{\"doc_id\":\"d1\",\"chunk_type\":\"parent\",\"parent_id\":\"bogus-parent-id\"}");
            insert.setBytes(4, new byte[32 * Float.BYTES]);
            insert.setInt(5, 32);
            insert.setString(6, "d1");
            insert.setString(7, "parent");
            insert.setString(8, "bogus-parent-id");
            insert.setString(9, "2026-01-01T00:00:00Z");
            insert.executeUpdate();
        }
        SqliteDocumentPointsPort port = new SqliteDocumentPointsPort(dbPath);

        CleanupResult result = port.cleanupOrphans();

        assertThat(result.parentPoints()).isEqualTo(1);
        // F-8-6 删除不变式：非 UUID 孤儿父块行被清理删除（不只是不计入计数），
        // 而有子块引用的活父块与子块保留
        assertThat(result.orphanParents()).isEqualTo(1);
        try (Connection connection = SqliteSupport.open(dbPath);
             var query = connection.prepareStatement(
                     "SELECT COUNT(*) FROM small_rag_chunks WHERE id = 'bogus-parent-id'");
             java.sql.ResultSet rows = query.executeQuery()) {
            assertThat(rows.next()).isTrue();
            assertThat(rows.getInt(1)).isZero();
        }
        assertThat(store.countChunks()).isEqualTo(2);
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
    void zeroThresholdFiltersNegativeSimilarityLikeQdrant() {
        // 2 维模型：positive → [1,0]，negative → [-1,0]，查询 positive 时后者余弦为 -1
        EmbeddingModel model = new EmbeddingModel() {
            @Override
            public org.springframework.ai.embedding.EmbeddingResponse call(
                    org.springframework.ai.embedding.EmbeddingRequest request) {
                List<org.springframework.ai.embedding.Embedding> embeddings = new java.util.ArrayList<>();
                for (int i = 0; i < request.getInstructions().size(); i++) {
                    embeddings.add(new org.springframework.ai.embedding.Embedding(
                            vectorFor(request.getInstructions().get(i)), i));
                }
                return new org.springframework.ai.embedding.EmbeddingResponse(embeddings);
            }

            @Override
            public float[] embed(Document document) {
                return vectorFor(document.getText());
            }

            @Override
            public int dimensions() {
                return 2;
            }

            private float[] vectorFor(String text) {
                return text.startsWith("negative") ? new float[] {-1f, 0f} : new float[] {1f, 0f};
            }
        };
        SqliteVectorStore store = new SqliteVectorStore(properties(2), model);
        store.ensureReady();
        Document positive = document("d1", "child", "p1", "positive content");
        Document negative = document("d2", "child", "p2", "negative content");
        store.add(List.of(positive, negative));

        // Qdrant 无条件应用 scoreThreshold：阈值 0 会丢弃负相似度，而不是“不过滤”
        List<Document> explicitZero = store.similaritySearch(SearchRequest.builder()
                .query("positive").topK(10).similarityThreshold(0.0).build());
        List<Document> defaultThreshold = store.similaritySearch(SearchRequest.builder()
                .query("positive").topK(10).build());

        assertThat(explicitZero).extracting(Document::getId).containsExactly(positive.getId());
        assertThat(explicitZero).allSatisfy(document ->
                assertThat(document.getScore()).isGreaterThanOrEqualTo(0d));
        assertThat(defaultThreshold).extracting(Document::getId)
                .containsExactlyElementsOf(explicitZero.stream().map(Document::getId).toList());
    }

    @Test
    void ensureReadyWrapsCorruptRecordedDimensionWithPath() throws Exception {
        try (Connection connection = SqliteSupport.open(dbPath);
             Statement statement = connection.createStatement()) {
            statement.execute("INSERT OR REPLACE INTO backend_meta(key, value) VALUES ('dimension', 'abc')");
        }
        SqliteVectorStore store = new SqliteVectorStore(properties(32), TestEmbeddingModels.hashing(32));

        // 裸 NumberFormatException 不含路径与修复方向；必须包装成可定位的启动错误
        assertThatThrownBy(store::ensureReady)
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("不是有效整数")
                .hasMessageContaining(dbPath);
    }

    @Test
    void deleteByIdListRollsBackWholeTransactionOnFailure() throws Exception {
        EmbeddingModel model = TestEmbeddingModels.fixed(new float[] {1f, 0f, 0f});
        SqliteVectorStore store = new SqliteVectorStore(properties(3), model);
        store.ensureReady();
        List<Document> documents = new java.util.ArrayList<>();
        for (int i = 0; i < 501; i++) {
            documents.add(document("d" + i, "child", "p", "文本" + i));
        }
        store.add(documents);
        List<String> ids = documents.stream().map(Document::getId).toList();
        // 触发器让第二批（第 501 个 id）删除失败：没有事务时第一批 500 条已提交
        try (Connection connection = SqliteSupport.open(dbPath);
             Statement statement = connection.createStatement()) {
            statement.execute("CREATE TRIGGER fail_delete BEFORE DELETE ON small_rag_chunks"
                    + " WHEN OLD.id = '" + ids.get(500) + "'"
                    + " BEGIN SELECT RAISE(ABORT, 'boom'); END");
        }

        assertThatThrownBy(() -> store.delete(ids)).isInstanceOf(IllegalStateException.class);

        assertThat(store.countChunks()).isEqualTo(501);
    }

    @Test
    void deleteByFilterFallbackRollsBackWholeTransactionOnFailure() throws Exception {
        EmbeddingModel model = TestEmbeddingModels.fixed(new float[] {1f, 0f, 0f});
        SqliteVectorStore store = new SqliteVectorStore(properties(3), model);
        store.ensureReady();
        List<Document> documents = new java.util.ArrayList<>();
        for (int i = 0; i < 501; i++) {
            documents.add(document("d" + i, "child", "p", "文本" + i));
        }
        store.add(documents);
        List<String> ids = documents.stream().map(Document::getId).toList();
        // 触发器让第二批（第 501 个 id）删除失败：没有事务时第一批 500 条已提交
        try (Connection connection = SqliteSupport.open(dbPath);
             Statement statement = connection.createStatement()) {
            statement.execute("CREATE TRIGGER fail_filter_delete BEFORE DELETE ON small_rag_chunks"
                    + " WHEN OLD.id = '" + ids.get(500) + "'"
                    + " BEGIN SELECT RAISE(ABORT, 'boom'); END");
        }
        // 顶层 OR 不可下推：必须走 Java 兜底分支，且匹配全部 501 条
        Filter.Expression filter = new Filter.Expression(Filter.ExpressionType.OR,
                new Filter.Expression(Filter.ExpressionType.EQ,
                        new Filter.Key("chunk_type"), new Filter.Value("child")),
                new Filter.Expression(Filter.ExpressionType.EQ,
                        new Filter.Key("chunk_type"), new Filter.Value("parent")));

        assertThatThrownBy(() -> store.delete(filter)).isInstanceOf(IllegalStateException.class);

        assertThat(store.countChunks()).isEqualTo(501);
    }

    @Test
    void searchRejectsQueryVectorWithUnexpectedDimension() {
        SqliteVectorStore store = new SqliteVectorStore(properties(32), TestEmbeddingModels.hashing(32));
        store.ensureReady();
        store.add(List.of(document("d1", "child", "p1", "向量检索")));
        // 同一数据库、不同维度的查询模型：不能让维度错误伪装成“空结果”
        SqliteVectorStore mismatched =
                new SqliteVectorStore(properties(32), TestEmbeddingModels.hashing(8));

        assertThatThrownBy(() -> mismatched.similaritySearch(SearchRequest.builder()
                .query("向量检索").topK(5).similarityThreshold(0.0).build()))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("查询 Embedding 维度")
                .hasMessageContaining("期望=32")
                .hasMessageContaining("实际=8");
    }

    @Test
    void addRejectsNullEmbeddingVectorWithContext() {
        EmbeddingModel model = org.mockito.Mockito.mock(EmbeddingModel.class);
        org.mockito.Mockito.when(model.embed(org.mockito.ArgumentMatchers.<List<String>>any()))
                .thenReturn(java.util.Arrays.asList((float[]) null));
        SqliteVectorStore store = new SqliteVectorStore(properties(3), model);
        Document document = document("d1", "child", "p1", "文本");

        assertThatThrownBy(() -> store.add(List.of(document)))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("空向量")
                .hasMessageContaining(document.getId());
        assertThat(store.countChunks()).isZero();
    }

    @Test
    void sqliteDocumentPointsPortFallsBackWhenDatabaseUnreadable() {
        // 路径指向目录：打开数据库必然失败，端口必须按契约回退而不是抛异常
        SqliteDocumentPointsPort port = new SqliteDocumentPointsPort(tempDir.toString());

        assertThat(port.findPointIds("doc-1")).isEmpty();
        assertThat(port.fetchParents(Set.of("doc-1#p0"))).isEmpty();
    }

    @Test
    void sqliteDocumentPointsPortRejectsNonUuidPointIds() {
        SqliteDocumentPointsPort port = new SqliteDocumentPointsPort(dbPath);

        // 与 Qdrant 实现一致：非法元素在访问后端前抛 IllegalArgumentException
        assertThatThrownBy(() -> port.deletePoints(Set.of("not-a-uuid")))
                .isInstanceOf(IllegalArgumentException.class);
        // JDK 宽松解析会接受该值：非规范形式同样必须拒绝
        assertThatThrownBy(() -> port.deletePoints(Set.of("1-1-1-1-1")))
                .isInstanceOf(IllegalArgumentException.class);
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
        SignalingLock shared = new SignalingLock();
        SqliteVectorStore store = new SqliteVectorStore(properties(3), model, shared);
        store.ensureReady();
        Document first = document("d1", "child", "p1", "第一个片段");
        store.add(List.of(first));
        SqliteDocumentPointsPort port = new SqliteDocumentPointsPort(dbPath, shared);
        ExecutorService executor = Executors.newFixedThreadPool(2);
        try {
            // 主线程先成为持有者：持有线程自己的 lock() 不计入“worker 在等锁”，
            // 否则 latch 会被主线程消耗一次，只能证明一个写路径被阻塞。
            shared.lock();
            Future<?> portWrite;
            Future<?> storeWrite;
            try {
                shared.expectAttempts(2);
                portWrite = executor.submit(() -> port.deletePoints(Set.of(first.getId())));
                storeWrite = executor.submit(
                        () -> store.add(List.of(document("d2", "child", "p2", "第二个片段"))));
                // 两条写路径都已在同一把 lock() 上阻塞（由锁自身计数，不靠队列长度猜）：
                // 任一写路径绕过共享锁都会立即完成，使这里等不到第二次尝试。
                assertThat(shared.awaitAttempts()).isTrue();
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

    @Test
    void ensureReadyFailsWhenMetaMissingButStoredVectorsDifferDimension() throws Exception {
        try (Connection connection = SqliteSupport.open(dbPath)) {
            insertChunk(connection, "id-1", "d1", "chunk", 8);
        }
        SqliteVectorStore store = new SqliteVectorStore(properties(32), TestEmbeddingModels.hashing(32));

        // meta 行缺失时不能只写配置维度：已有异维数据会让检索静默得到 -Infinity 空结果
        assertThatThrownBy(store::ensureReady)
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("维度")
                .hasMessageContaining("8");
    }

    @Test
    void ensureReadyFailsWhenRecordedDimensionMatchesButStoredVectorsDiffer() throws Exception {
        try (Connection connection = SqliteSupport.open(dbPath)) {
            insertChunk(connection, "id-1", "d1", "chunk", 8);
            try (Statement statement = connection.createStatement()) {
                // meta 与配置一致（32），但库内向量是 8 维：只信 meta 会让检索静默返回空结果
                statement.execute(
                        "INSERT OR REPLACE INTO backend_meta(key, value) VALUES ('dimension', '32')");
            }
        }
        SqliteVectorStore store = new SqliteVectorStore(properties(32), TestEmbeddingModels.hashing(32));

        assertThatThrownBy(store::ensureReady)
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("维度")
                .hasMessageContaining("8");
    }

    @Test
    void ensureReadyFailsWhenStoredVectorsHaveTwoDifferentDimensions() throws Exception {
        // F-8-9：库内同时存在两种维度（8 与 16）时，无论配置取哪一个都必须失败——
        // 旧用例只有单一错误维度，覆盖不到 lengths.size() > 1 的分支
        try (Connection connection = SqliteSupport.open(dbPath)) {
            insertChunk(connection, "id-1", "d1", "chunk", 8);
            insertChunk(connection, "id-2", "d1", "chunk", 16);
        }
        SqliteVectorStore store = new SqliteVectorStore(properties(8), TestEmbeddingModels.hashing(8));

        assertThatThrownBy(store::ensureReady)
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("维度")
                .hasMessageContaining("8")
                .hasMessageContaining("16");
    }

    @Test
    void ensureReadyAcceptsStoredVectorsMatchingMetaAndConfig() throws Exception {
        try (Connection connection = SqliteSupport.open(dbPath)) {
            insertChunk(connection, "id-1", "d1", "chunk", 32);
            try (Statement statement = connection.createStatement()) {
                statement.execute(
                        "INSERT OR REPLACE INTO backend_meta(key, value) VALUES ('dimension', '32')");
            }
        }
        SqliteVectorStore store = new SqliteVectorStore(properties(32), TestEmbeddingModels.hashing(32));

        // 32 个 float 编码为 128 字节：必须换算成 float 数再比较，按字节比较会误报
        store.ensureReady();
    }

    @Test
    void ensureReadyWritesMetaFromMatchingStoredDimension() throws Exception {
        try (Connection connection = SqliteSupport.open(dbPath)) {
            insertChunk(connection, "id-1", "d1", "chunk", 32);
        }
        SqliteVectorStore store = new SqliteVectorStore(properties(32), TestEmbeddingModels.hashing(32));

        store.ensureReady();

        try (Connection connection = SqliteSupport.open(dbPath);
             Statement statement = connection.createStatement();
             java.sql.ResultSet rows = statement.executeQuery(
                     "SELECT value FROM backend_meta WHERE key = 'dimension'")) {
            assertThat(rows.next() ? rows.getString(1) : null).isEqualTo("32");
        }
    }

    @Test
    void sqliteDocumentPointsPortFallsBackWhenStoredIdIsNotUuid() throws Exception {
        try (Connection connection = SqliteSupport.open(dbPath)) {
            insertChunk(connection, "not-a-uuid", "d1", "child", 3);
        }
        SqliteDocumentPointsPort port = new SqliteDocumentPointsPort(dbPath);

        // 非 UUID 行无法交给 deletePoints：整体回退为先删后写（按 doc_id 过滤器能删掉它）
        assertThat(port.findPointIds("d1")).isEmpty();
    }

    @Test
    void sqliteDocumentPointsPortDeleteRollsBackWholeTransactionOnFailure() throws Exception {
        List<String> ids = new java.util.ArrayList<>();
        try (Connection connection = SqliteSupport.open(dbPath)) {
            for (int i = 0; i < 501; i++) {
                String id = UUID.randomUUID().toString();
                ids.add(id);
                insertChunk(connection, id, "d1", "child", 3);
            }
            try (Statement statement = connection.createStatement()) {
                // 第二批（第 501 个 id）失败：没有事务时第一批 500 条已提交
                statement.execute("CREATE TRIGGER fail_port_delete BEFORE DELETE ON small_rag_chunks"
                        + " WHEN OLD.id = '" + ids.get(500) + "'"
                        + " BEGIN SELECT RAISE(ABORT, 'boom'); END");
            }
        }
        SqliteDocumentPointsPort port = new SqliteDocumentPointsPort(dbPath);

        assertThatThrownBy(() -> port.deletePoints(new java.util.LinkedHashSet<>(ids)))
                .isInstanceOf(IllegalStateException.class);
        try (Connection connection = SqliteSupport.open(dbPath);
             Statement statement = connection.createStatement();
             java.sql.ResultSet rows = statement.executeQuery("SELECT COUNT(*) FROM small_rag_chunks")) {
            assertThat(rows.next() ? rows.getInt(1) : -1).isEqualTo(501);
        }
    }

    @Test
    void sqliteDocumentPointsPortCleanupRollsBackWholeTransactionOnFailure() throws Exception {
        try (Connection connection = SqliteSupport.open(dbPath)) {
            insertChunk(connection, "legacy-1", "d1", null, 3);
            insertChunk(connection, PointIds.parentPointUuid("orphan").toString(),
                    "d1", "parent", 3);
            try (Statement statement = connection.createStatement()) {
                statement.execute("CREATE TRIGGER fail_orphan_delete BEFORE DELETE ON small_rag_chunks"
                        + " WHEN OLD.chunk_type = 'parent'"
                        + " BEGIN SELECT RAISE(ABORT, 'boom'); END");
            }
        }
        SqliteDocumentPointsPort port = new SqliteDocumentPointsPort(dbPath);

        assertThatThrownBy(port::cleanupOrphans).isInstanceOf(IllegalStateException.class);

        // legacy 删除与孤儿删除在同一事务：孤儿失败必须连 legacy 一起回滚
        try (Connection connection = SqliteSupport.open(dbPath);
             Statement statement = connection.createStatement();
             java.sql.ResultSet rows = statement.executeQuery("SELECT COUNT(*) FROM small_rag_chunks")) {
            assertThat(rows.next() ? rows.getInt(1) : -1).isEqualTo(2);
        }
    }

    @Test
    void cleanupLegacyMatchesQdrantIsEmptySemantics() throws Exception {
        try (Connection connection = SqliteSupport.open(dbPath)) {
            insertChunk(connection, "null-type", "d1", null, 3);
            insertChunk(connection, "empty-type", "d1", "", 3);
            insertChunk(connection, "empty-doc", "", null, 3);
            insertChunk(connection, "typed", null, "chunk", 3);
        }
        SqliteDocumentPointsPort port = new SqliteDocumentPointsPort(dbPath);

        CleanupResult result = port.cleanupOrphans();

        // 与 Qdrant 的 IsEmpty 对齐：空串不算 empty（chunk_type='' 保留、doc_id='' 视为存在并删除）
        assertThat(result.legacyPoints()).isEqualTo(2);
        try (Connection connection = SqliteSupport.open(dbPath);
             Statement statement = connection.createStatement();
             java.sql.ResultSet rows = statement.executeQuery(
                     "SELECT id FROM small_rag_chunks ORDER BY id")) {
            List<String> remaining = new ArrayList<>();
            while (rows.next()) {
                remaining.add(rows.getString(1));
            }
            assertThat(remaining).containsExactly("empty-type", "typed");
        }
    }

    /** 直接写一行 chunk：绕过 store 的维度校验，用于构造历史/外部数据。 */
    private static void insertChunk(Connection connection, String id, String docId, String chunkType,
            int dimension) throws Exception {
        Map<String, Object> metadata = new java.util.LinkedHashMap<>();
        if (docId != null) {
            metadata.put("doc_id", docId);
        }
        if (chunkType != null) {
            metadata.put("chunk_type", chunkType);
        }
        try (java.sql.PreparedStatement insert = connection.prepareStatement(
                "INSERT INTO small_rag_chunks"
                        + " (id, content, metadata, embedding, dimension, doc_id, chunk_type, parent_id, created_at)"
                        + " VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)")) {
            insert.setString(1, id);
            insert.setString(2, "正文 " + id);
            insert.setString(3, new tools.jackson.databind.ObjectMapper().writeValueAsString(metadata));
            insert.setBytes(4, SqliteSupport.encodeVector(new float[dimension]));
            insert.setInt(5, dimension);
            insert.setString(6, docId);
            insert.setString(7, chunkType);
            insert.setString(8, "parent".equals(chunkType) ? "orphan" : null);
            insert.setString(9, "2026-12-14T00:00:00Z");
            insert.executeUpdate();
        }
    }

    /**
     * 在真正加锁前计数的锁：让测试观察到“两个 worker 都已尝试加锁”。
     *
     * <p>只有非重入的 {@code lock()} 才计数：持有锁的线程（主线程）自己再次加锁不是等待者。
     */
    private static final class SignalingLock extends ReentrantLock {

        private volatile java.util.concurrent.CountDownLatch attempted =
                new java.util.concurrent.CountDownLatch(0);

        void expectAttempts(int attempts) {
            attempted = new java.util.concurrent.CountDownLatch(attempts);
        }

        @Override
        public void lock() {
            if (!isHeldByCurrentThread()) {
                attempted.countDown();
            }
            super.lock();
        }

        boolean awaitAttempts() throws InterruptedException {
            return attempted.await(5, TimeUnit.SECONDS);
        }
    }
}
