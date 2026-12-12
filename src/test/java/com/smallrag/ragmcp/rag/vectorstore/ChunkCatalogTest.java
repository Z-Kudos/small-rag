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
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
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
 * {@code findByPointId}、{@code findByParentId}、{@code findByHeadingPath}。
 *
 * @author zjk
 */
class ChunkCatalogTest {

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
                document("p1", "doc-1", "parent", "doc-1#p0", "指南 > 安装"),
                document("c1", "doc-1", "child", "doc-1#p0", "指南 > 安装"),
                document("c2", "doc-2", "child", "doc-2#p0", "指南 > 安装"),
                document("c3", "doc-1", "child", "doc-1#p1", "指南 > 使用")));
        SqliteChunkCatalog catalog = new SqliteChunkCatalog(dbPath);

        assertThat(catalog.findByPointId("c1"))
                .get().extracting(ChunkSummary::pointId).isEqualTo("c1");
        assertThat(catalog.findByPointId("missing")).isEmpty();
        assertThat(catalog.findByParentId("doc-1#p0"))
                .extracting(ChunkSummary::pointId)
                .containsExactlyInAnyOrder("p1", "c1");
        assertThat(catalog.findByParentId("missing")).isEmpty();
        assertThat(catalog.findByHeadingPath("doc-1", "指南 > 安装"))
                .extracting(ChunkSummary::pointId)
                .containsExactlyInAnyOrder("p1", "c1");
        assertThat(catalog.findByHeadingPath(null, "指南 > 安装"))
                .extracting(ChunkSummary::pointId)
                .containsExactlyInAnyOrder("p1", "c1", "c2");
        assertThat(catalog.findByHeadingPath("doc-1", "不存在")).isEmpty();
    }

    @Test
    void sqliteHeadingQueryToleratesMalformedMetadata() throws Exception {
        try (Connection connection = SqliteSupport.open(dbPath)) {
            SqliteSupport.ensureSchema(connection);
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
    void qdrantCatalogStopsOnRepeatedScrollOffset() {
        QdrantClient client = mock(QdrantClient.class);
        UUID pointId = UUID.randomUUID();
        when(client.scrollAsync(any(ScrollPoints.class))).thenReturn(Futures.immediateFuture(
                ScrollResponse.newBuilder()
                        .addResult(qdrantPoint(pointId, "doc-1", "doc-1#p0", null))
                        .setNextPageOffset(PointIdFactory.id(pointId))
                        .build()));
        QdrantChunkCatalog catalog = new QdrantChunkCatalog(client, new QdrantProperties());

        List<ChunkSummary> result = assertTimeoutPreemptively(Duration.ofSeconds(5),
                () -> catalog.findByParentId("doc-1#p0"));

        // 重复 offset 必须中止枚举，不得死循环
        assertThat(result).isNotEmpty();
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

    private static Map<String, String> keywordConditions(Filter filter) {
        Map<String, String> conditions = new LinkedHashMap<>();
        for (Condition condition : filter.getMustList()) {
            FieldCondition field = condition.getField();
            conditions.put(field.getKey(), field.getMatch().getKeyword());
        }
        return conditions;
    }
}
