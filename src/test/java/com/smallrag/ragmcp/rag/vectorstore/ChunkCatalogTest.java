package com.smallrag.ragmcp.rag.vectorstore;

import com.google.common.util.concurrent.Futures;
import com.smallrag.ragmcp.config.QdrantProperties;
import com.smallrag.ragmcp.config.RagProperties;
import io.qdrant.client.PointIdFactory;
import io.qdrant.client.QdrantClient;
import io.qdrant.client.grpc.Common.Condition;
import io.qdrant.client.grpc.Common.FieldCondition;
import io.qdrant.client.grpc.Common.Filter;
import io.qdrant.client.grpc.JsonWithInt.Value;
import io.qdrant.client.grpc.Points.RetrievedPoint;
import io.qdrant.client.grpc.Points.ScrollPoints;
import io.qdrant.client.grpc.Points.ScrollResponse;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.ArgumentCaptor;
import org.springframework.ai.document.Document;
import org.springframework.ai.embedding.EmbeddingModel;

import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.time.Duration;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.catchThrowable;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * {@link ChunkCatalog} 双后端（SQLite 真库 / Qdrant mock gRPC）查询契约测试：
 * {@code listChunks}、{@code findByPointId}、{@code findByParentId}、{@code findByHeadingPath}
 * 及读取失败路径。
 *
 * @author zjk
 */
class ChunkCatalogTest {

    /** point id 在真实后端恒为 UUID 字符串，样例同样使用 UUID 避免假警报。 */
    private static final String P1 = "11111111-1111-4111-8111-111111111111";
    private static final String C1 = "22222222-2222-4222-8222-222222222222";
    private static final String C2 = "33333333-3333-4333-8333-333333333333";
    private static final String C3 = "44444444-4444-4444-8444-444444444444";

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

    private static Document document(String id, String docId, String chunkType, String parentId,
            String headingPath) {
        Map<String, Object> metadata = new LinkedHashMap<>();
        metadata.put("doc_id", docId);
        metadata.put("chunk_type", chunkType);
        if (parentId != null) {
            metadata.put("parent_id", parentId);
        }
        if (headingPath != null) {
            metadata.put("heading_path", headingPath);
        }
        return Document.builder().id(id).text("正文 " + id).metadata(metadata).build();
    }

    @Test
    void sqliteCatalogFindsByPointParentAndHeadingPath() {
        EmbeddingModel model = TestEmbeddingModels.hashing(8);
        SqliteVectorStore store = new SqliteVectorStore(properties(8), model);
        store.ensureReady();
        store.add(List.of(
                document(P1, "doc-1", "parent", "doc-1#p0", "指南 > 安装"),
                document(C1, "doc-1", "child", "doc-1#p0", "指南 > 安装"),
                document(C2, "doc-2", "child", "doc-2#p0", "指南 > 安装"),
                document(C3, "doc-1", "child", "doc-1#p1", "指南 > 使用")));
        SqliteChunkCatalog catalog = new SqliteChunkCatalog(dbPath);

        assertThat(catalog.findByPointId(C1))
                .get().extracting(ChunkSummary::pointId).isEqualTo(C1);
        assertThat(catalog.findByPointId("missing")).isEmpty();
        assertThat(catalog.findByParentId("doc-1#p0"))
                .extracting(ChunkSummary::pointId)
                .containsExactlyInAnyOrder(P1, C1);
        assertThat(catalog.findByParentId("missing")).isEmpty();
        assertThat(catalog.findByHeadingPath("doc-1", "指南 > 安装"))
                .extracting(ChunkSummary::pointId)
                .containsExactlyInAnyOrder(P1, C1);
        assertThat(catalog.findByHeadingPath(null, "指南 > 安装"))
                .extracting(ChunkSummary::pointId)
                .containsExactlyInAnyOrder(P1, C1, C2);
        assertThat(catalog.findByHeadingPath("doc-1", "不存在")).isEmpty();
    }

    @Test
    void sqliteFindByPointIdNormalizesUppercaseUuid() {
        EmbeddingModel model = TestEmbeddingModels.hashing(8);
        SqliteVectorStore store = new SqliteVectorStore(properties(8), model);
        store.ensureReady();
        // 真实 UUID 含十六进制字母：大写拼写必须命中同一条记录（与 Qdrant 路径一致）
        String pointId = UUID.randomUUID().toString();
        store.add(List.of(document(pointId, "doc-1", "child", "doc-1#p0", "指南 > 安装")));
        SqliteChunkCatalog catalog = new SqliteChunkCatalog(dbPath);

        assertThat(catalog.findByPointId(pointId.toUpperCase()))
                .get().extracting(ChunkSummary::pointId).isEqualTo(pointId);
    }

    @Test
    void sqliteHeadingQueryToleratesMalformedMetadata() throws Exception {
        try (Connection connection = SqliteSupport.open(dbPath)) {
            try (PreparedStatement insert = connection.prepareStatement(
                    "INSERT INTO small_rag_chunks"
                            + " (id, content, metadata, embedding, dimension, doc_id, chunk_type, parent_id, created_at)"
                            + " VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)")) {
                insert.setString(1, "bad-1");
                insert.setString(2, "正文");
                insert.setString(3, "not-json");
                insert.setBytes(4, new byte[0]);
                insert.setInt(5, 0);
                insert.setString(6, "doc-1");
                insert.setString(7, "chunk");
                insert.setString(8, null);
                insert.setString(9, "2026-12-12T00:00:00Z");
                insert.executeUpdate();
            }
        }
        SqliteChunkCatalog catalog = new SqliteChunkCatalog(dbPath);

        // metadata 不是合法 JSON 时按未命中处理，不得抛 SQLite malformed JSON
        assertThat(catalog.findByHeadingPath("doc-1", "指南 > 安装")).isEmpty();
    }

    @Test
    void sqliteListChunksFiltersByDocIdAndTreatsBlankAsAll() {
        EmbeddingModel model = TestEmbeddingModels.hashing(8);
        SqliteVectorStore store = new SqliteVectorStore(properties(8), model);
        store.ensureReady();
        store.add(List.of(
                document(P1, "doc-1", "parent", "doc-1#p0", "指南 > 安装"),
                document(C1, "doc-1", "child", "doc-1#p0", "指南 > 安装"),
                document(C2, "doc-2", "child", "doc-2#p0", null)));
        SqliteChunkCatalog catalog = new SqliteChunkCatalog(dbPath);

        // 区分度：listChunks 忽略 docId 过滤时按文档的断言失败；把 blank 当普通值时 hasSize(3) 失败
        assertThat(catalog.listChunks(null)).extracting(ChunkSummary::pointId)
                .containsExactlyInAnyOrder(P1, C1, C2);
        assertThat(catalog.listChunks(" ")).extracting(ChunkSummary::pointId)
                .containsExactlyInAnyOrder(P1, C1, C2);
        assertThat(catalog.listChunks("doc-1")).extracting(ChunkSummary::pointId)
                .containsExactlyInAnyOrder(P1, C1);
        assertThat(catalog.listChunks("doc-1")).allSatisfy(summary ->
                assertThat(summary.metadata()).containsEntry("doc_id", "doc-1"));
        assertThat(catalog.listChunks("missing")).isEmpty();
    }

    @Test
    void sqliteListChunksWrapsReadFailure() throws Exception {
        // 合法 SQLite 文件但表结构不完整：读取 content 列时 SQLException 必须包装为 IllegalStateException。
        // 故意绕过 SqliteSupport.open（它会创建完整 schema），手工建残缺表。
        try (Connection connection = java.sql.DriverManager.getConnection("jdbc:sqlite:" + dbPath);
             PreparedStatement create = connection.prepareStatement(
                     "CREATE TABLE small_rag_chunks (id TEXT PRIMARY KEY, metadata TEXT NOT NULL,"
                             + " embedding BLOB NOT NULL, dimension INTEGER NOT NULL,"
                             + " doc_id TEXT, chunk_type TEXT, parent_id TEXT, created_at TEXT NOT NULL)")) {
            create.executeUpdate();
        }
        SqliteChunkCatalog catalog = new SqliteChunkCatalog(dbPath);

        assertThatThrownBy(() -> catalog.listChunks(null))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("SQLite 枚举 chunk 失败");
    }

    @Test
    void qdrantListChunksSendsDocFilterAndMapsPayload() throws Exception {
        QdrantClient client = mock(QdrantClient.class);
        UUID pointId = UUID.randomUUID();
        when(client.scrollAsync(any(ScrollPoints.class))).thenReturn(Futures.immediateFuture(
                ScrollResponse.newBuilder()
                        .addResult(qdrantPoint(pointId, "doc-1", "doc-1#p0", "指南 > 安装"))
                        .build()));
        QdrantChunkCatalog catalog = new QdrantChunkCatalog(client, new QdrantProperties());

        List<ChunkSummary> all = catalog.listChunks(null);
        List<ChunkSummary> blank = catalog.listChunks(" ");
        List<ChunkSummary> filtered = catalog.listChunks("doc-1");

        assertThat(all).singleElement().satisfies(summary -> {
            assertThat(summary.pointId()).isEqualTo(pointId.toString());
            assertThat(summary.text()).isEqualTo("正文");
            assertThat(summary.metadata()).containsEntry("doc_id", "doc-1");
        });
        assertThat(blank).hasSameSizeAs(all);
        assertThat(filtered).hasSize(1);

        ArgumentCaptor<ScrollPoints> requests = ArgumentCaptor.forClass(ScrollPoints.class);
        verify(client, times(3)).scrollAsync(requests.capture());
        // 区分度：blank 被当作普通 docId 时第二页会带 doc_id=" " 过滤器
        assertThat(requests.getAllValues().get(0).hasFilter()).isFalse();
        assertThat(requests.getAllValues().get(1).hasFilter()).isFalse();
        assertThat(keywordConditions(requests.getAllValues().get(2).getFilter()))
                .containsExactly(Map.entry("doc_id", "doc-1"));
    }

    @Test
    void qdrantListChunksWrapsReadFailure() {
        QdrantClient client = mock(QdrantClient.class);
        when(client.scrollAsync(any(ScrollPoints.class)))
                .thenReturn(Futures.immediateFailedFuture(new IllegalStateException("qdrant down")));
        QdrantChunkCatalog catalog = new QdrantChunkCatalog(client, new QdrantProperties());

        assertThatThrownBy(() -> catalog.listChunks(null))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("Qdrant 枚举 chunk 失败");
    }

    @Test
    void qdrantFindByPointIdWrapsReadFailure() {
        QdrantClient client = mock(QdrantClient.class);
        when(client.retrieveAsync(anyString(), anyList(), eq(true), eq(false), isNull()))
                .thenReturn(Futures.immediateFailedFuture(new IllegalStateException("qdrant down")));
        QdrantChunkCatalog catalog = new QdrantChunkCatalog(client, new QdrantProperties());

        assertThatThrownBy(() -> catalog.findByPointId(UUID.randomUUID().toString()))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("Qdrant 按 id 读取 chunk 失败");
    }

    @Test
    void sqliteAndQdrantListChunksAreEquivalent() {
        // C2 带数值 metadata：Qdrant 返回 Long、SQLite 的 Jackson 解析返回 Integer，
        // ChunkSummary 必须归一后两者才相等
        Map<String, Object> numericMetadata = new LinkedHashMap<>();
        numericMetadata.put("doc_id", "doc-2");
        numericMetadata.put("chunk_type", "child");
        numericMetadata.put("parent_id", "doc-2#p0");
        numericMetadata.put("chunk_index", 0);
        List<Document> documents = List.of(
                document(P1, "doc-1", "parent", "doc-1#p0", "指南 > 安装"),
                document(C1, "doc-1", "child", "doc-1#p0", "指南 > 安装"),
                Document.builder().id(C2).text("正文 " + C2).metadata(numericMetadata).build());
        EmbeddingModel model = TestEmbeddingModels.hashing(8);
        SqliteVectorStore store = new SqliteVectorStore(properties(8), model);
        store.ensureReady();
        store.add(documents);
        SqliteChunkCatalog sqlite = new SqliteChunkCatalog(dbPath);

        QdrantClient client = mock(QdrantClient.class);
        when(client.scrollAsync(any(ScrollPoints.class))).thenAnswer(invocation -> {
            ScrollPoints request = invocation.getArgument(0);
            Map<String, String> conditions = request.hasFilter()
                    ? keywordConditions(request.getFilter()) : Map.of();
            List<RetrievedPoint> matching = documents.stream()
                    .filter(document -> matchesConditions(document, conditions))
                    .map(ChunkCatalogTest::qdrantPoint)
                    .toList();
            return Futures.immediateFuture(
                    ScrollResponse.newBuilder().addAllResult(matching).build());
        });
        when(client.retrieveAsync(anyString(), anyList(), eq(true), eq(false), isNull()))
                .thenAnswer(invocation -> {
                    @SuppressWarnings("unchecked")
                    List<io.qdrant.client.grpc.Common.PointId> ids = invocation.getArgument(1);
                    List<RetrievedPoint> matching = documents.stream()
                            .filter(document -> ids.stream().anyMatch(id ->
                                    id.getUuid().equals(document.getId())))
                            .map(ChunkCatalogTest::qdrantPoint)
                            .toList();
                    return Futures.immediateFuture(matching);
                });
        QdrantChunkCatalog qdrant = new QdrantChunkCatalog(client, new QdrantProperties());

        // 同一数据集、同一查询在两个后端得到相同的摘要（id/正文/metadata）
        assertThat(sortedById(qdrant.listChunks(null)))
                .isEqualTo(sortedById(sqlite.listChunks(null)));
        assertThat(sortedById(qdrant.listChunks("doc-1")))
                .isEqualTo(sortedById(sqlite.listChunks("doc-1")));
        // 空白 docId 在两个后端都表示“不过滤”
        assertThat(sortedById(qdrant.listChunks(" "))).isEqualTo(sortedById(sqlite.listChunks(" ")));
        assertThat(sortedById(qdrant.findByParentId("doc-1#p0")))
                .isEqualTo(sortedById(sqlite.findByParentId("doc-1#p0")));
        assertThat(sortedById(qdrant.findByHeadingPath("doc-1", "指南 > 安装")))
                .isEqualTo(sortedById(sqlite.findByHeadingPath("doc-1", "指南 > 安装")));
        assertThat(qdrant.findByPointId(C1)).isEqualTo(sqlite.findByPointId(C1));
        assertThat(qdrant.findByPointId(UUID.randomUUID().toString())).isEmpty();
        assertThat(sqlite.findByPointId(UUID.randomUUID().toString())).isEmpty();
    }

    @Test
    void qdrantFindByPointIdRetrievesPoint() throws Exception {
        QdrantClient client = mock(QdrantClient.class);
        UUID pointId = UUID.randomUUID();
        RetrievedPoint point = RetrievedPoint.newBuilder()
                .setId(PointIdFactory.id(pointId))
                .putPayload("content", Value.newBuilder().setStringValue("正文").build())
                .build();
        when(client.retrieveAsync(anyString(), anyList(), eq(true), eq(false), isNull()))
                .thenReturn(Futures.immediateFuture(List.of(point)));
        QdrantChunkCatalog catalog = new QdrantChunkCatalog(client, new QdrantProperties());

        assertThat(catalog.findByPointId(pointId.toString()))
                .get().extracting(ChunkSummary::pointId).isEqualTo(pointId.toString());
        assertThat(catalog.findByPointId(" ")).isEmpty();
        assertThat(catalog.findByPointId("not-a-uuid")).isEmpty();
        // JDK 宽松解析会接受 "1-1-1-1-1"：非规范形式必须视为未命中
        assertThat(catalog.findByPointId("1-1-1-1-1")).isEmpty();
    }

    @Test
    void qdrantCatalogFiltersByParentAndHeadingPath() throws Exception {
        QdrantClient client = mock(QdrantClient.class);
        QdrantProperties properties = new QdrantProperties();
        UUID pointId = UUID.randomUUID();
        when(client.scrollAsync(any(ScrollPoints.class))).thenReturn(Futures.immediateFuture(
                ScrollResponse.newBuilder()
                        .addResult(qdrantPoint(pointId, "doc-1", "doc-1#p0", "指南 > 安装"))
                        .build()));
        QdrantChunkCatalog catalog = new QdrantChunkCatalog(client, properties);

        assertThat(catalog.findByParentId("doc-1#p0")).hasSize(1);
        assertThat(catalog.findByHeadingPath("doc-1", "指南 > 安装")).hasSize(1);
        assertThat(catalog.findByHeadingPath(null, "指南 > 安装")).hasSize(1);

        ArgumentCaptor<ScrollPoints> requests = ArgumentCaptor.forClass(ScrollPoints.class);
        verify(client, times(3)).scrollAsync(requests.capture());
        assertThat(keywordConditions(requests.getAllValues().get(0).getFilter()))
                .containsExactly(Map.entry("parent_id", "doc-1#p0"));
        assertThat(keywordConditions(requests.getAllValues().get(1).getFilter()))
                .containsExactly(Map.entry("heading_path", "指南 > 安装"), Map.entry("doc_id", "doc-1"));
        assertThat(keywordConditions(requests.getAllValues().get(2).getFilter()))
                .containsExactly(Map.entry("heading_path", "指南 > 安装"));
    }

    @Test
    void qdrantCatalogFailsOnRepeatedScrollOffset() {
        QdrantClient client = mock(QdrantClient.class);
        UUID pointId = UUID.randomUUID();
        when(client.scrollAsync(any(ScrollPoints.class))).thenReturn(Futures.immediateFuture(
                ScrollResponse.newBuilder()
                        .addResult(qdrantPoint(pointId, "doc-1", "doc-1#p0", null))
                        .setNextPageOffset(PointIdFactory.id(pointId))
                        .build()));
        QdrantChunkCatalog catalog = new QdrantChunkCatalog(client, new QdrantProperties());

        // 截断结果不能伪装成完整结果：调用方（图查询 / 标签统计）必须收到读取失败
        assertTimeoutPreemptively(Duration.ofSeconds(5), () -> {
            Throwable thrown = catchThrowable(() -> catalog.findByParentId("doc-1#p0"));
            assertThat(thrown)
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining("中止枚举")
                    // F-8-5：防环失败不得被本方法 catch 二次包装成“枚举失败”（cause 为自身刚抛的异常）
                    .satisfies(t -> assertThat(t.getMessage()).doesNotContain("枚举 chunk 失败"));
            assertThat(thrown.getCause()).isNull();
        });
    }

    @Test
    void qdrantCatalogSkipsNumericPointIds() {
        QdrantClient client = mock(QdrantClient.class);
        UUID pointId = UUID.randomUUID();
        when(client.scrollAsync(any(ScrollPoints.class))).thenReturn(Futures.immediateFuture(
                ScrollResponse.newBuilder()
                        .addResult(RetrievedPoint.newBuilder()
                                .setId(io.qdrant.client.grpc.Common.PointId.newBuilder().setNum(9))
                                .putPayload("content", Value.newBuilder().setStringValue("数值 id").build())
                                .build())
                        .addResult(qdrantPoint(pointId, "doc-1", "doc-1#p0", null))
                        .build()));
        QdrantChunkCatalog catalog = new QdrantChunkCatalog(client, new QdrantProperties());

        // numeric point id 的 getUuid() 是空串：不能产出 pointId 为空的摘要（图节点会指向空 id）
        assertThat(catalog.findByParentId("doc-1#p0"))
                .extracting(ChunkSummary::pointId)
                .containsExactly(pointId.toString());
    }

    @Test
    void qdrantCatalogFailsOnCyclicScrollOffsets() {
        QdrantClient client = mock(QdrantClient.class);
        io.qdrant.client.grpc.Common.PointId offsetA = PointIdFactory.id(UUID.randomUUID());
        io.qdrant.client.grpc.Common.PointId offsetB = PointIdFactory.id(UUID.randomUUID());
        when(client.scrollAsync(any(ScrollPoints.class))).thenAnswer(invocation -> {
            ScrollPoints request = invocation.getArgument(0);
            io.qdrant.client.grpc.Common.PointId offset =
                    request.hasOffset() ? request.getOffset() : null;
            if (offset == null) {
                return Futures.immediateFuture(ScrollResponse.newBuilder()
                        .setNextPageOffset(offsetA).build());
            }
            if (offset.equals(offsetA)) {
                return Futures.immediateFuture(ScrollResponse.newBuilder()
                        .setNextPageOffset(offsetB).build());
            }
            // A → B → A：只比较“下一页 == 本页”时永远不会终止
            return Futures.immediateFuture(ScrollResponse.newBuilder()
                    .setNextPageOffset(offsetA).build());
        });
        QdrantChunkCatalog catalog = new QdrantChunkCatalog(client, new QdrantProperties());

        // 环状 offset 与重复 offset 同语义：不得静默返回截断结果
        assertTimeoutPreemptively(Duration.ofSeconds(5),
                () -> assertThatThrownBy(() -> catalog.findByParentId("doc-1#p0"))
                        .isInstanceOf(IllegalStateException.class)
                        .hasMessageContaining("中止枚举"));
    }

    @Test
    void qdrantCatalogConsumesAllPagesAndPassesOffset() {
        QdrantClient client = mock(QdrantClient.class);
        UUID first = UUID.randomUUID();
        UUID second = UUID.randomUUID();
        io.qdrant.client.grpc.Common.PointId pageOffset = PointIdFactory.id(first);
        when(client.scrollAsync(any(ScrollPoints.class))).thenAnswer(invocation -> {
            ScrollPoints request = invocation.getArgument(0);
            if (request.hasOffset() && request.getOffset().equals(pageOffset)) {
                return Futures.immediateFuture(ScrollResponse.newBuilder()
                        .addResult(qdrantPoint(second, "doc-1", "doc-1#p1", null))
                        .build());
            }
            return Futures.immediateFuture(ScrollResponse.newBuilder()
                    .addResult(qdrantPoint(first, "doc-1", "doc-1#p0", null))
                    .setNextPageOffset(pageOffset)
                    .build());
        });
        QdrantChunkCatalog catalog = new QdrantChunkCatalog(client, new QdrantProperties());

        List<ChunkSummary> result = catalog.findByParentId("doc-1#p0");

        assertThat(result).extracting(ChunkSummary::pointId)
                .containsExactly(first.toString(), second.toString());
        ArgumentCaptor<ScrollPoints> requests = ArgumentCaptor.forClass(ScrollPoints.class);
        verify(client, times(2)).scrollAsync(requests.capture());
        assertThat(requests.getAllValues().get(0).hasOffset()).isFalse();
        assertThat(requests.getAllValues().get(1).getOffset()).isEqualTo(pageOffset);
    }

    private static RetrievedPoint qdrantPoint(UUID id, String docId, String parentId, String headingPath) {
        RetrievedPoint.Builder point = RetrievedPoint.newBuilder()
                .setId(PointIdFactory.id(id))
                .putPayload("content", Value.newBuilder().setStringValue("正文").build());
        if (docId != null) {
            point.putPayload("doc_id", Value.newBuilder().setStringValue(docId).build());
        }
        if (parentId != null) {
            point.putPayload("parent_id", Value.newBuilder().setStringValue(parentId).build());
        }
        if (headingPath != null) {
            point.putPayload("heading_path", Value.newBuilder().setStringValue(headingPath).build());
        }
        return point.build();
    }

    private static RetrievedPoint qdrantPoint(Document document) {
        RetrievedPoint.Builder point = RetrievedPoint.newBuilder()
                .setId(PointIdFactory.id(UUID.fromString(document.getId())))
                .putPayload("content", Value.newBuilder().setStringValue(document.getText()).build());
        for (Map.Entry<String, Object> entry : document.getMetadata().entrySet()) {
            point.putPayload(entry.getKey(), payloadValue(entry.getValue()));
        }
        return point.build();
    }

    /** 数值 metadata 映射为 Qdrant INTEGER（与真实写入一致），其余按字符串。 */
    private static Value payloadValue(Object value) {
        if (value instanceof Integer || value instanceof Long) {
            return Value.newBuilder().setIntegerValue(((Number) value).longValue()).build();
        }
        return Value.newBuilder().setStringValue(String.valueOf(value)).build();
    }

    private static boolean matchesConditions(Document document, Map<String, String> conditions) {
        for (Map.Entry<String, String> condition : conditions.entrySet()) {
            Object value = document.getMetadata().get(condition.getKey());
            if (value == null || !String.valueOf(value).equals(condition.getValue())) {
                return false;
            }
        }
        return true;
    }

    private static List<ChunkSummary> sortedById(List<ChunkSummary> summaries) {
        return summaries.stream()
                .sorted(Comparator.comparing(ChunkSummary::pointId))
                .toList();
    }

    private static Map<String, String> keywordConditions(Filter filter) {
        Map<String, String> conditions = new LinkedHashMap<>();
        for (Condition condition : filter.getMustList()) {
            FieldCondition field = condition.getField();
            conditions.put(field.getKey(), field.getMatch().getKeyword());
        }
        return conditions;
    }
}
