package com.smallrag.ragmcp.rag;

import com.smallrag.ragmcp.config.QdrantProperties;
import com.smallrag.ragmcp.rag.vectorstore.CleanupResult;
import com.smallrag.ragmcp.rag.vectorstore.FakeDocumentPointsPort;
import com.smallrag.ragmcp.rag.vectorstore.ParentPoint;
import com.smallrag.ragmcp.rag.archive.ArchivedDocument;
import com.smallrag.ragmcp.rag.archive.ArchivedDocumentSummary;
import com.smallrag.ragmcp.rag.archive.DocumentArchive;
import com.smallrag.ragmcp.rag.reindex.ReindexListener;
import com.smallrag.ragmcp.rag.reindex.ReindexProgress;
import com.smallrag.ragmcp.rag.reindex.ReindexRevokedException;
import com.smallrag.ragmcp.rag.chunking.ChunkingService;
import com.smallrag.ragmcp.rag.chunking.ChunkingStrategy;
import com.smallrag.ragmcp.config.RagProperties;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.ai.document.Document;
import org.springframework.ai.embedding.EmbeddingModel;
import org.springframework.ai.vectorstore.qdrant.QdrantVectorStore;
import org.springframework.ai.vectorstore.SearchRequest;
import org.springframework.ai.vectorstore.VectorStore;
import org.springframework.ai.vectorstore.filter.Filter;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/**
 * @author zjk
 */
class RagServiceTest {

    private static ChunkingService chunkingService(RagProperties properties) {
        return new ChunkingService(properties, mock(EmbeddingModel.class));
    }

    private static void stubArchive(DocumentArchive archive, ArchivedDocument... documents) {
        when(archive.listSummaries()).thenReturn(List.of(documents).stream()
                .map(ArchivedDocumentSummary::of)
                .toList());
        for (ArchivedDocument document : documents) {
            when(archive.find(document.documentId())).thenReturn(Optional.of(document));
        }
    }

    @Test
    void emptyKnowledgeBaseShortCircuitsWithoutEmbedding() {
        VectorStore vectorStore = mock(VectorStore.class);
        RagProperties properties = new RagProperties();

        RagService service = new RagService(vectorStore, properties, new QueryCircuitBreaker(properties), new QdrantProperties(), () -> true, chunkingService(properties), mock(DocumentArchive.class), new FakeDocumentPointsPort(), mock(EmbeddingModel.class), new IndexActivityGuard());

        assertThat(service.query("项目支持哪些向量数据库？", 3))
                .isEqualTo(properties.getEmptyContextAnswer());
        verifyNoInteractions(vectorStore);
    }

    @Test
    void noHitsReturnsFriendlyMessage() {
        VectorStore vectorStore = mock(VectorStore.class);
        RagProperties properties = new RagProperties();
        when(vectorStore.similaritySearch(any(SearchRequest.class))).thenReturn(List.of());

        RagService service = new RagService(vectorStore, properties, new QueryCircuitBreaker(properties), new QdrantProperties(), () -> false, chunkingService(properties), mock(DocumentArchive.class), new FakeDocumentPointsPort(), mock(EmbeddingModel.class), new IndexActivityGuard());

        assertThat(service.query("任意问题", 3)).isEqualTo(properties.getEmptyContextAnswer());
    }

    @Test
    void hitsReturnNumberedContextWithSourceAndScore() {
        VectorStore vectorStore = mock(VectorStore.class);
        RagProperties properties = new RagProperties();
        Document document = Document.builder()
                .id(UUID.randomUUID().toString())
                .text("Qdrant 负责向量存储")
                .metadata(Map.of("source", "verify", "heading_path", "指南 > 存储"))
                .score(0.9)
                .build();
        when(vectorStore.similaritySearch(any(SearchRequest.class))).thenReturn(List.of(document));

        RagService service = new RagService(vectorStore, properties, new QueryCircuitBreaker(properties), new QdrantProperties(), () -> false, chunkingService(properties), mock(DocumentArchive.class), new FakeDocumentPointsPort(), mock(EmbeddingModel.class), new IndexActivityGuard());

        assertThat(service.query("向量库是什么？", 3))
                .contains("[1]")
                .contains("source=verify")
                .contains("heading=指南 > 存储")
                .contains("score=0.900")
                .contains("Qdrant 负责向量存储");
    }

    @Test
    void ingestSplitsPureTextIntoOverlappingChunks() {
        VectorStore vectorStore = mock(VectorStore.class);
        RagProperties properties = new RagProperties();
        properties.getChunking().setStrategy(ChunkingStrategy.FIXED);
        RagService service = new RagService(vectorStore, properties, new QueryCircuitBreaker(properties), new QdrantProperties(), () -> false, chunkingService(properties), mock(DocumentArchive.class), new FakeDocumentPointsPort(), mock(EmbeddingModel.class), new IndexActivityGuard());

        @SuppressWarnings("unchecked")
        ArgumentCaptor<List<Document>> captor = ArgumentCaptor.forClass(List.class);

        RagService.IngestResult result = service.ingest("字".repeat(2000), Map.of("source", "unit-test"));

        verify(vectorStore).add(captor.capture());
        List<Document> documents = captor.getValue();
        assertThat(documents).hasSize(3);
        assertThat(result.chunkCount()).isEqualTo(3);
        assertThat(result.parentCount()).isZero();
        assertThat(documents.get(0).getMetadata())
                .containsEntry("doc_id", result.documentId())
                .containsEntry("chunk_index", 0)
                .containsEntry("chunk_count", 3)
                .containsEntry("chunk_strategy", "fixed")
                .containsEntry("source", "unit-test");
        assertThat(documents.get(1).getMetadata()).containsEntry("chunk_index", 1);
    }

    @Test
    void blankIngestTextIsRejected() {
        RagProperties properties = new RagProperties();
        RagService service = new RagService(mock(VectorStore.class), properties, new QueryCircuitBreaker(properties), new QdrantProperties(), () -> false,
                chunkingService(properties), mock(DocumentArchive.class), new FakeDocumentPointsPort(), mock(EmbeddingModel.class), new IndexActivityGuard());

        assertThatThrownBy(() -> service.ingest("  ", null))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("不能为空");
    }

    @Test
    void parentChildSearchFiltersChildrenAndExpandsParentText() {
        VectorStore vectorStore = mock(VectorStore.class);
        FakeDocumentPointsPort qdrantClient = new FakeDocumentPointsPort();
        RagProperties properties = new RagProperties();
        properties.getChunking().setStrategy(ChunkingStrategy.PARENT_CHILD);

        Document child = Document.builder()
                .id(UUID.randomUUID().toString())
                .text("指南 > 安装\n命中的子块")
                .metadata(Map.of(
                        "chunk_type", "child",
                        "parent_id", "doc-1#p0",
                        "heading_path", "指南 > 安装",
                        "source", "handbook"))
                .score(0.88)
                .build();
        when(vectorStore.similaritySearch(any(SearchRequest.class))).thenReturn(List.of(child));
        qdrantClient.parents = Map.ofEntries(parent("doc-1#p0", "父块正文包含完整上下文", null));

        RagService service = new RagService(vectorStore, properties, new QueryCircuitBreaker(properties), new QdrantProperties(), () -> false,
                chunkingService(properties), mock(DocumentArchive.class), qdrantClient, mock(EmbeddingModel.class), new IndexActivityGuard());

        ArgumentCaptor<SearchRequest> requestCaptor = ArgumentCaptor.forClass(SearchRequest.class);
        String context = service.query("上下文是什么？", 2);

        verify(vectorStore).similaritySearch(requestCaptor.capture());
        assertThat(requestCaptor.getValue().hasFilterExpression()).isTrue();
        assertThat(context)
                .contains("父块正文包含完整上下文")
                .contains("source=handbook")
                .doesNotContain("命中的子块");
    }

    @Test
    void parentChildSearchDeduplicatesHitsFromSameParent() {
        VectorStore vectorStore = mock(VectorStore.class);
        FakeDocumentPointsPort qdrantClient = new FakeDocumentPointsPort();
        RagProperties properties = new RagProperties();
        properties.getChunking().setStrategy(ChunkingStrategy.PARENT_CHILD);

        Document first = childHit("doc-1#p0", "子块一", 0.9);
        Document second = childHit("doc-1#p0", "子块二", 0.85);
        Document third = childHit("doc-1#p1", "子块三", 0.7);
        when(vectorStore.similaritySearch(any(SearchRequest.class)))
                .thenReturn(List.of(first, second, third));
        qdrantClient.parents = Map.ofEntries(
                parent("doc-1#p0", "第一个父块的正文", null),
                parent("doc-1#p1", "第二个父块的正文", null));

        RagService service = new RagService(vectorStore, properties, new QueryCircuitBreaker(properties), new QdrantProperties(), () -> false,
                chunkingService(properties), mock(DocumentArchive.class), qdrantClient, mock(EmbeddingModel.class), new IndexActivityGuard());

        String context = service.query("问题", 2);

        // 同一父块的两次命中只保留一条，topK=2 返回两个不同父块
        assertThat(context).contains("第一个父块的正文").contains("第二个父块的正文");
        assertThat(context.indexOf("第一个父块的正文")).isEqualTo(context.lastIndexOf("第一个父块的正文"));
    }

    @Test
    void contextTruncatesAroundMatchedChildInsteadOfHead() {
        VectorStore vectorStore = mock(VectorStore.class);
        FakeDocumentPointsPort qdrantClient = new FakeDocumentPointsPort();
        RagProperties properties = new RagProperties();
        properties.getChunking().setStrategy(ChunkingStrategy.PARENT_CHILD);
        properties.setMaxChunkChars(50);

        String parentText = "前导内容。".repeat(20) + "命中的关键内容。" + "后续内容。".repeat(20);
        when(vectorStore.similaritySearch(any(SearchRequest.class)))
                .thenReturn(List.of(childHit("doc-1#p0", "命中的关键内容。", 0.9)));
        qdrantClient.parents = Map.ofEntries(parent("doc-1#p0", parentText, null));

        RagService service = new RagService(vectorStore, properties, new QueryCircuitBreaker(properties), new QdrantProperties(), () -> false,
                chunkingService(properties), mock(DocumentArchive.class), qdrantClient, mock(EmbeddingModel.class), new IndexActivityGuard());

        String context = service.query("问题", 1);

        // 窗口截断以命中子块为中心，命中内容不被截掉
        assertThat(context).contains("命中的关键内容").contains("…");
    }

    @Test
    void truncateAroundAnchorClampsFallbackEnd() {
        VectorStore vectorStore = mock(VectorStore.class);
        RagProperties properties = new RagProperties();
        properties.getChunking().setStrategy(ChunkingStrategy.FIXED);
        properties.setMaxChunkChars(70);

        // 锚点只有头部 64 字符能匹配，且匹配位置在文本尾部：
        // 旧实现用完整锚点长度计算 anchorEnd，会越过 text.length() 抛越界
        String anchor = "H".repeat(64) + "Z".repeat(100);
        String text = "a".repeat(300) + "H".repeat(64);
        Document document = Document.builder()
                .id(UUID.randomUUID().toString())
                .text(text)
                .metadata(Map.of("source", "unit-test", "matched_text", anchor))
                .score(0.9)
                .build();
        when(vectorStore.similaritySearch(any(SearchRequest.class))).thenReturn(List.of(document));

        RagService service = new RagService(vectorStore, properties, new QueryCircuitBreaker(properties),
                new QdrantProperties(), () -> false, chunkingService(properties),
                mock(DocumentArchive.class), new FakeDocumentPointsPort(), mock(EmbeddingModel.class),
                new IndexActivityGuard());

        String context = service.query("问题", 1);

        assertThat(context).contains("H".repeat(10)).doesNotContain("ZZ");
    }

    @Test
    void parentChildIngestStoresParentsAsIndependentPoints() {
        VectorStore vectorStore = mock(VectorStore.class);
        RagProperties properties = new RagProperties();

        RagService service = new RagService(vectorStore, properties, new QueryCircuitBreaker(properties), new QdrantProperties(), () -> false,
                chunkingService(properties), mock(DocumentArchive.class), new FakeDocumentPointsPort(),
                mock(EmbeddingModel.class), new IndexActivityGuard());

        RagService.IngestResult result =
                service.ingest("# 章节\n\n" + "内容段落。".repeat(60), Map.of("source", "handbook"));

        @SuppressWarnings("unchecked")
        ArgumentCaptor<List<Document>> captor = ArgumentCaptor.forClass(List.class);
        verify(vectorStore).add(captor.capture());
        List<Document> documents = captor.getValue();

        List<Document> parents = documents.stream()
                .filter(d -> "parent".equals(d.getMetadata().get("chunk_type")))
                .toList();
        List<Document> children = documents.stream()
                .filter(d -> "child".equals(d.getMetadata().get("chunk_type")))
                .toList();

        assertThat(result.parentCount()).isGreaterThan(0);
        assertThat(parents).hasSize(result.parentCount());
        assertThat(children).isNotEmpty();

        // 子块不再复制 parent_text；父块 id 由 parent_id 确定性生成，重切后稳定
        assertThat(children).allSatisfy(d ->
                assertThat(d.getMetadata()).doesNotContainKey("parent_text"));
        assertThat(parents).allSatisfy(d -> {
            String parentId = String.valueOf(d.getMetadata().get("parent_id"));
            assertThat(d.getId()).isEqualTo(RagService.parentPointUuid(parentId).toString());
            assertThat(d.getText()).isNotBlank();
        });
        assertThat(result.chunkCount()).isEqualTo(children.size());
    }

    @Test
    void mmrSelectsDiverseParentsOverNearDuplicates() {
        VectorStore vectorStore = mock(VectorStore.class);
        FakeDocumentPointsPort qdrantClient = new FakeDocumentPointsPort();
        RagProperties properties = new RagProperties();
        properties.getChunking().setStrategy(ChunkingStrategy.PARENT_CHILD);
        properties.setMmrLambda(0.5);

        when(vectorStore.similaritySearch(any(SearchRequest.class))).thenReturn(List.of(
                childHit("doc-1#p0", "子块甲", 0.95),
                childHit("doc-1#p1", "子块乙", 0.94),
                childHit("doc-1#p2", "子块丙", 0.90)));
        qdrantClient.parents = Map.ofEntries(
                parent("doc-1#p0", "父块甲的正文", List.of(1f, 0f)),
                parent("doc-1#p1", "父块乙的正文", List.of(0.8f, 0.6f)),
                parent("doc-1#p2", "父块丙的正文", List.of(0f, 1f)));

        RagService service = new RagService(vectorStore, properties, new QueryCircuitBreaker(properties), new QdrantProperties(), () -> false,
                chunkingService(properties), mock(DocumentArchive.class), qdrantClient, mock(EmbeddingModel.class), new IndexActivityGuard());

        List<Document> results = service.search("问题", 2);

        // λ=0.5：甲先选；乙与甲 cos=0.8 → 0.47-0.4=0.07；丙与甲 cos=0 → 0.45 → 选丙
        assertThat(results).extracting(Document::getText)
                .containsExactly("父块甲的正文", "父块丙的正文");
    }

    @Test
    void mmrAppliesToPlainStrategiesViaEmbedding() {
        VectorStore vectorStore = mock(VectorStore.class);
        EmbeddingModel embeddingModel = mock(EmbeddingModel.class);
        RagProperties properties = new RagProperties();
        properties.getChunking().setStrategy(ChunkingStrategy.FIXED);
        properties.setMmrLambda(0.5);

        Document a = plainHit("内容甲", 0.95);
        Document b = plainHit("内容乙", 0.94);
        Document c = plainHit("内容丙", 0.90);
        when(vectorStore.similaritySearch(any(SearchRequest.class))).thenReturn(List.of(a, b, c));
        when(embeddingModel.embed(anyList())).thenAnswer(invocation -> {
            List<String> texts = invocation.getArgument(0);
            List<float[]> vectors = new ArrayList<>(texts.size());
            for (String text : texts) {
                if (text.contains("甲")) {
                    vectors.add(new float[] { 1f, 0f });
                } else if (text.contains("乙")) {
                    vectors.add(new float[] { 0.8f, 0.6f });
                } else {
                    vectors.add(new float[] { 0f, 1f });
                }
            }
            return vectors;
        });

        RagService service = new RagService(vectorStore, properties, new QueryCircuitBreaker(properties), new QdrantProperties(), () -> false,
                chunkingService(properties), mock(DocumentArchive.class), new FakeDocumentPointsPort(), embeddingModel, new IndexActivityGuard());

        List<Document> results = service.search("问题", 2);

        assertThat(results).extracting(Document::getText).containsExactly("内容甲", "内容丙");
    }

    @Test
    void parentFetchFailureFallsBackToChildHits() {
        VectorStore vectorStore = mock(VectorStore.class);
        FakeDocumentPointsPort qdrantClient = new FakeDocumentPointsPort();
        RagProperties properties = new RagProperties();
        properties.getChunking().setStrategy(ChunkingStrategy.PARENT_CHILD);

        when(vectorStore.similaritySearch(any(SearchRequest.class)))
                .thenReturn(List.of(childHit("doc-1#p0", "命中的子块", 0.9)));
        // 默认 parents 为空 map，即取回失败后的回退路径

        RagService service = new RagService(vectorStore, properties, new QueryCircuitBreaker(properties), new QdrantProperties(), () -> false,
                chunkingService(properties), mock(DocumentArchive.class), qdrantClient, mock(EmbeddingModel.class), new IndexActivityGuard());

        String context = service.query("问题", 2);

        // 父块取回失败不中断检索：回退为子块原文
        assertThat(context).contains("命中的子块");
    }

    private static Document childHit(String parentId, String text, double score) {
        return Document.builder()
                .id(UUID.randomUUID().toString())
                .text(text)
                .metadata(Map.of("chunk_type", "child", "parent_id", parentId))
                .score(score)
                .build();
    }

    private static Document plainHit(String text, double score) {
        return Document.builder()
                .id(UUID.randomUUID().toString())
                .text(text)
                .metadata(Map.of("chunk_type", "chunk"))
                .score(score)
                .build();
    }

    private static Map.Entry<String, ParentPoint> parent(String parentId, String text, List<Float> vector) {
        float[] v = vector == null ? null : toFloatArray(vector);
        return Map.entry(parentId, new ParentPoint(parentId, parentId, text, v));
    }

    private static float[] toFloatArray(List<Float> vector) {
        float[] result = new float[vector.size()];
        for (int i = 0; i < vector.size(); i++) {
            result[i] = vector.get(i);
        }
        return result;
    }

    @Test
    void ingestArchivesOriginalDocumentForAutomaticRechunk() {
        VectorStore vectorStore = mock(VectorStore.class);
        RagProperties properties = new RagProperties();
        DocumentArchive archive = mock(DocumentArchive.class);
        RagService service = new RagService(vectorStore, properties, new QueryCircuitBreaker(properties), new QdrantProperties(), () -> false,
                chunkingService(properties), archive, new FakeDocumentPointsPort(), mock(EmbeddingModel.class), new IndexActivityGuard());

        RagService.IngestResult result = service.ingest("hello world", Map.of("source", "handbook"));

        verify(archive).save(
                eq(result.documentId()),
                eq("hello world"),
                eq(Map.of("source", "handbook")),
                isNull());
        verify(archive).markIndexed(eq(result.documentId()), anyString());
    }

    @Test
    void ingestRemovesArchiveWhenVectorWriteFails() {
        VectorStore vectorStore = mock(VectorStore.class);
        doThrow(new IllegalStateException("qdrant down")).when(vectorStore).add(anyList());
        RagProperties properties = new RagProperties();
        DocumentArchive archive = mock(DocumentArchive.class);
        RagService service = new RagService(vectorStore, properties, new QueryCircuitBreaker(properties), new QdrantProperties(), () -> false,
                chunkingService(properties), archive, new FakeDocumentPointsPort(), mock(EmbeddingModel.class), new IndexActivityGuard());

        assertThatThrownBy(() -> service.ingest("hello", null))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("qdrant down");
        verify(archive).delete(anyString());
    }

    @Test
    void reindexDeletesOldChunksBeforeAddingNewOnes() {
        VectorStore vectorStore = mock(VectorStore.class);
        RagProperties properties = new RagProperties();
        RagService service = new RagService(vectorStore, properties, new QueryCircuitBreaker(properties), new QdrantProperties(), () -> false,
                chunkingService(properties), mock(DocumentArchive.class), new FakeDocumentPointsPort(), mock(EmbeddingModel.class), new IndexActivityGuard());
        String documentId = UUID.randomUUID().toString();

        service.reindex(documentId, "a".repeat(2000), Map.of());

        var ordered = inOrder(vectorStore);
        ordered.verify(vectorStore).delete(any(Filter.Expression.class));
        ordered.verify(vectorStore).add(anyList());
    }

    @Test
    void reindexWritesNewChunksBeforeDeletingOldOnesWhenIdsAreKnown() throws Exception {
        VectorStore vectorStore = mock(VectorStore.class);
        com.smallrag.ragmcp.rag.vectorstore.DocumentPointsPort pointsPort =
                mock(com.smallrag.ragmcp.rag.vectorstore.DocumentPointsPort.class);
        String oldPointId = UUID.randomUUID().toString();
        when(pointsPort.findPointIds(anyString())).thenReturn(Optional.of(Set.of(oldPointId)));
        RagProperties properties = new RagProperties();
        RagService service = new RagService(vectorStore, properties, new QueryCircuitBreaker(properties), new QdrantProperties(), () -> false,
                chunkingService(properties), mock(DocumentArchive.class), pointsPort,
                mock(EmbeddingModel.class), new IndexActivityGuard());
        String documentId = UUID.randomUUID().toString();

        service.reindex(documentId, "a".repeat(2000), Map.of());

        var ordered = inOrder(vectorStore, pointsPort);
        ordered.verify(vectorStore).add(anyList());
        ordered.verify(pointsPort).deletePoints(Set.of(oldPointId));
        verify(vectorStore, never()).delete(any(Filter.Expression.class));
    }

    @Test
    void reindexUsesDeterministicChunkIdsForSameSignature() {
        VectorStore vectorStore = mock(VectorStore.class);
        RagProperties properties = new RagProperties();
        RagService service = new RagService(vectorStore, properties, new QueryCircuitBreaker(properties),
                new QdrantProperties(), () -> false, chunkingService(properties),
                mock(DocumentArchive.class), new FakeDocumentPointsPort(), mock(EmbeddingModel.class), new IndexActivityGuard());
        String documentId = UUID.randomUUID().toString();

        service.reindex(documentId, "a".repeat(2000), Map.of());
        service.reindex(documentId, "a".repeat(2000), Map.of());

        @SuppressWarnings("unchecked")
        ArgumentCaptor<List<Document>> captor = ArgumentCaptor.forClass(List.class);
        verify(vectorStore, times(2)).add(captor.capture());
        List<Document> first = captor.getAllValues().get(0);
        List<Document> second = captor.getAllValues().get(1);
        assertThat(first).extracting(Document::getId)
                .isEqualTo(second.stream().map(Document::getId).toList());
    }

    @Test
    void cleanupOrphansDelegatesToPointsPort() throws Exception {
        FakeDocumentPointsPort pointsPort = new FakeDocumentPointsPort();
        pointsPort.cleanupResult = new CleanupResult(2, 1);
        RagProperties properties = new RagProperties();
        RagService service = new RagService(mock(VectorStore.class), properties,
                new QueryCircuitBreaker(properties), new QdrantProperties(), () -> false,
                chunkingService(properties), mock(DocumentArchive.class), pointsPort,
                mock(EmbeddingModel.class), new IndexActivityGuard());

        CleanupResult result = service.cleanupOrphans();

        assertThat(result.parentPoints()).isEqualTo(2);
        assertThat(result.orphanParents()).isEqualTo(1);
        assertThat(pointsPort.cleanupCalls).isEqualTo(1);
    }

    @Test
    void updateUsesArchivedMetadataAndReindexes() {
        VectorStore vectorStore = mock(VectorStore.class);
        RagProperties properties = new RagProperties();
        DocumentArchive archive = mock(DocumentArchive.class);
        String documentId = UUID.randomUUID().toString();
        when(archive.isEnabled()).thenReturn(true);
        when(archive.find(documentId)).thenReturn(Optional.of(new ArchivedDocument(
                documentId, "旧文本", Map.of("source", "handbook"), "old-signature", "t1")));
        RagService service = new RagService(vectorStore, properties, new QueryCircuitBreaker(properties), new QdrantProperties(), () -> false,
                chunkingService(properties), archive, new FakeDocumentPointsPort(), mock(EmbeddingModel.class), new IndexActivityGuard());

        RagService.IngestResult result = service.update(documentId, "新的完整文本", null);

        verify(archive).save(documentId, "新的完整文本", Map.of("source", "handbook"), null);
        verify(vectorStore).delete(any(Filter.Expression.class));
        verify(vectorStore).add(anyList());
        verify(archive).markIndexed(eq(documentId), anyString());
        assertThat(result.chunkCount()).isGreaterThan(0);
    }

    @Test
    void upsertCreatesNewDocumentWithGivenId() {
        VectorStore vectorStore = mock(VectorStore.class);
        RagProperties properties = new RagProperties();
        DocumentArchive archive = mock(DocumentArchive.class);
        when(archive.isEnabled()).thenReturn(true);
        String documentId = UUID.randomUUID().toString();
        RagService service = new RagService(vectorStore, properties, new QueryCircuitBreaker(properties), new QdrantProperties(), () -> false,
                chunkingService(properties), archive, new FakeDocumentPointsPort(), mock(EmbeddingModel.class), new IndexActivityGuard());

        RagService.IngestResult result = service.upsert(
                documentId, "目录导入的完整文本", Map.of("source", "notes/a.md"));

        verify(archive).save(documentId, "目录导入的完整文本", Map.of("source", "notes/a.md"), null);
        verify(vectorStore).delete(any(Filter.Expression.class));
        verify(vectorStore).add(anyList());
        verify(archive).markIndexed(eq(documentId), anyString());
        assertThat(result.documentId()).isEqualTo(documentId);
        assertThat(result.chunkCount()).isGreaterThan(0);
    }

    @Test
    void upsertKeepsArchivedMetadataWhenNull() {
        VectorStore vectorStore = mock(VectorStore.class);
        RagProperties properties = new RagProperties();
        DocumentArchive archive = mock(DocumentArchive.class);
        when(archive.isEnabled()).thenReturn(true);
        String documentId = UUID.randomUUID().toString();
        when(archive.find(documentId)).thenReturn(Optional.of(new ArchivedDocument(
                documentId, "旧文本", Map.of("source", "handbook"), "old-signature", "t1")));
        RagService service = new RagService(vectorStore, properties, new QueryCircuitBreaker(properties), new QdrantProperties(), () -> false,
                chunkingService(properties), archive, new FakeDocumentPointsPort(), mock(EmbeddingModel.class), new IndexActivityGuard());

        service.upsert(documentId, "新的完整文本", null);

        verify(archive).save(documentId, "新的完整文本", Map.of("source", "handbook"), null);
    }

    @Test
    void deleteRemovesChunksAndArchive() {
        VectorStore vectorStore = mock(VectorStore.class);
        RagProperties properties = new RagProperties();
        DocumentArchive archive = mock(DocumentArchive.class);
        when(archive.isEnabled()).thenReturn(true);
        RagService service = new RagService(vectorStore, properties, new QueryCircuitBreaker(properties), new QdrantProperties(), () -> false,
                chunkingService(properties), archive, new FakeDocumentPointsPort(), mock(EmbeddingModel.class), new IndexActivityGuard());
        String documentId = UUID.randomUUID().toString();
        when(archive.find(documentId)).thenReturn(Optional.of(new ArchivedDocument(
                documentId, "旧文本", Map.of("source", "handbook"), "sig", "t1")));
        when(archive.delete(documentId)).thenReturn(true);

        RagService.DeleteResult result = service.delete(documentId);

        verify(vectorStore).delete(any(Filter.Expression.class));
        verify(archive).delete(documentId);
        assertThat(result.documentExisted()).isTrue();
        assertThat(result.archiveStatus()).isEqualTo(RagService.ArchiveStatus.DELETED);
    }

    @Test
    void deleteReportsNotFoundWhenArchiveEntryMissing() {
        VectorStore vectorStore = mock(VectorStore.class);
        RagProperties properties = new RagProperties();
        DocumentArchive archive = mock(DocumentArchive.class);
        when(archive.isEnabled()).thenReturn(true);
        when(archive.delete("11111111-1111-1111-1111-111111111111")).thenReturn(true);
        RagService service = new RagService(vectorStore, properties, new QueryCircuitBreaker(properties), new QdrantProperties(), () -> false,
                chunkingService(properties), archive, new FakeDocumentPointsPort(), mock(EmbeddingModel.class), new IndexActivityGuard());

        RagService.DeleteResult result = service.delete("11111111-1111-1111-1111-111111111111");

        assertThat(result.documentExisted()).isFalse();
        assertThat(result.archiveStatus()).isEqualTo(RagService.ArchiveStatus.NOT_FOUND);
    }

    @Test
    void deleteReportsDisabledWhenArchiveDisabled() {
        VectorStore vectorStore = mock(VectorStore.class);
        RagProperties properties = new RagProperties();
        DocumentArchive archive = mock(DocumentArchive.class);
        RagService service = new RagService(vectorStore, properties, new QueryCircuitBreaker(properties), new QdrantProperties(), () -> false,
                chunkingService(properties), archive, new FakeDocumentPointsPort(), mock(EmbeddingModel.class), new IndexActivityGuard());

        RagService.DeleteResult result = service.delete("22222222-2222-2222-2222-222222222222");

        assertThat(result.documentExisted()).isFalse();
        assertThat(result.archiveStatus()).isEqualTo(RagService.ArchiveStatus.DISABLED);
        verify(archive, never()).delete(anyString());
    }

    @Test
    void deleteReportsFailedWhenArchiveDeleteFails() {
        VectorStore vectorStore = mock(VectorStore.class);
        RagProperties properties = new RagProperties();
        DocumentArchive archive = mock(DocumentArchive.class);
        when(archive.isEnabled()).thenReturn(true);
        when(archive.delete("33333333-3333-3333-3333-333333333333")).thenReturn(false);
        RagService service = new RagService(vectorStore, properties, new QueryCircuitBreaker(properties), new QdrantProperties(), () -> false,
                chunkingService(properties), archive, new FakeDocumentPointsPort(), mock(EmbeddingModel.class), new IndexActivityGuard());

        RagService.DeleteResult result = service.delete("33333333-3333-3333-3333-333333333333");

        assertThat(result.archiveStatus()).isEqualTo(RagService.ArchiveStatus.FAILED);
    }

    @Test
    void reindexAllRebuildsEveryArchivedDocument() {
        VectorStore vectorStore = mock(VectorStore.class);
        RagProperties properties = new RagProperties();
        DocumentArchive archive = mock(DocumentArchive.class);
        when(archive.isEnabled()).thenReturn(true);

        ArchivedDocument first = new ArchivedDocument(
                UUID.randomUUID().toString(), "第一篇文章", Map.of("source", "a"), "sig", "t1");
        ArchivedDocument second = new ArchivedDocument(
                UUID.randomUUID().toString(), "第二篇文章", Map.of("source", "b"), "sig", "t2");
        stubArchive(archive, first, second);

        RagService service = new RagService(vectorStore, properties, new QueryCircuitBreaker(properties), new QdrantProperties(), () -> false,
                chunkingService(properties), archive, new FakeDocumentPointsPort(), mock(EmbeddingModel.class), new IndexActivityGuard());

        RagService.RebuildResult result = service.reindexAll();

        assertThat(result.total()).isEqualTo(2);
        assertThat(result.succeeded()).isEqualTo(2);
        assertThat(result.failed()).isZero();
        assertThat(result.aborted()).isFalse();
        verify(vectorStore, times(2)).add(anyList());
        verify(archive, times(2)).markIndexed(anyString(), anyString());
    }

    @Test
    void rebuildReportsProgressEvents() {
        VectorStore vectorStore = mock(VectorStore.class);
        RagProperties properties = new RagProperties();
        DocumentArchive archive = mock(DocumentArchive.class);
        when(archive.isEnabled()).thenReturn(true);

        ArchivedDocument first = new ArchivedDocument(
                UUID.randomUUID().toString(), "第一篇文章", Map.of("source", "a"), "sig", "t1");
        ArchivedDocument second = new ArchivedDocument(
                UUID.randomUUID().toString(), "第二篇文章", Map.of("source", "b"), "sig", "t2");
        stubArchive(archive, first, second);

        RagService service = new RagService(vectorStore, properties, new QueryCircuitBreaker(properties), new QdrantProperties(), () -> false,
                chunkingService(properties), archive, new FakeDocumentPointsPort(), mock(EmbeddingModel.class), new IndexActivityGuard());
        List<ReindexProgress> events = new ArrayList<>();

        RagService.RebuildResult result = service.reindexArchived(true, events::add);

        assertThat(result.succeeded()).isEqualTo(2);
        assertThat(events.getFirst().stage()).isEqualTo(ReindexProgress.Stage.CLEARING);
        assertThat(events.getLast().stage()).isEqualTo(ReindexProgress.Stage.COMPLETED);
        assertThat(events.getLast().processed()).isEqualTo(2);
        assertThat(events).anyMatch(progress -> progress.stage() == ReindexProgress.Stage.REINDEXING
                && progress.total() == 2
                && first.documentId().equals(progress.currentDocumentId()));
        assertThat(events).anyMatch(progress -> progress.stage() == ReindexProgress.Stage.REINDEXING
                && progress.processed() == 2
                && progress.succeeded() == 2);
    }

    @Test
    void rebuildStopsWhenCancelled() {
        VectorStore vectorStore = mock(VectorStore.class);
        RagProperties properties = new RagProperties();
        DocumentArchive archive = mock(DocumentArchive.class);
        when(archive.isEnabled()).thenReturn(true);

        ArchivedDocument first = new ArchivedDocument(
                UUID.randomUUID().toString(), "第一篇文章", Map.of("source", "a"), "sig", "t1");
        ArchivedDocument second = new ArchivedDocument(
                UUID.randomUUID().toString(), "第二篇文章", Map.of("source", "b"), "sig", "t2");
        stubArchive(archive, first, second);

        RagService service = new RagService(vectorStore, properties, new QueryCircuitBreaker(properties), new QdrantProperties(), () -> false,
                chunkingService(properties), archive, new FakeDocumentPointsPort(), mock(EmbeddingModel.class), new IndexActivityGuard());
        List<ReindexProgress> events = new ArrayList<>();
        boolean[] cancelled = {false};
        ReindexListener listener = new ReindexListener() {
            @Override
            public void onProgress(ReindexProgress progress) {
                events.add(progress);
                if (progress.stage() == ReindexProgress.Stage.REINDEXING && progress.processed() >= 1) {
                    cancelled[0] = true;
                }
            }

            @Override
            public boolean isCancelled() {
                return cancelled[0];
            }
        };

        RagService.RebuildResult result = service.reindexArchived(false, listener);

        assertThat(result.succeeded()).isEqualTo(1);
        assertThat(events.getLast().stage()).isEqualTo(ReindexProgress.Stage.CANCELLED);
        assertThat(events.getLast().processed()).isEqualTo(1);
        verify(vectorStore, times(1)).add(anyList());
    }

    @Test
    void rebuildStopsWritingWhenRevoked() {
        VectorStore vectorStore = mock(VectorStore.class);
        RagProperties properties = new RagProperties();
        DocumentArchive archive = mock(DocumentArchive.class);
        when(archive.isEnabled()).thenReturn(true);

        ArchivedDocument first = new ArchivedDocument(
                UUID.randomUUID().toString(), "第一篇文章", Map.of("source", "a"), "sig", "t1");
        ArchivedDocument second = new ArchivedDocument(
                UUID.randomUUID().toString(), "第二篇文章", Map.of("source", "b"), "sig", "t2");
        stubArchive(archive, first, second);

        RagService service = new RagService(vectorStore, properties, new QueryCircuitBreaker(properties), new QdrantProperties(), () -> false,
                chunkingService(properties), archive, new FakeDocumentPointsPort(), mock(EmbeddingModel.class), new IndexActivityGuard());
        boolean[] revoked = {false};
        ReindexListener listener = new ReindexListener() {
            @Override
            public void onProgress(ReindexProgress progress) {
                if (progress.stage() == ReindexProgress.Stage.REINDEXING && progress.processed() >= 1) {
                    revoked[0] = true;
                }
            }

            @Override
            public boolean isWritable() {
                return !revoked[0];
            }
        };

        assertThatThrownBy(() -> service.reindexArchived(false, listener))
                .isInstanceOf(ReindexRevokedException.class);

        // 第一篇已写入；撤销后第二篇不得再触发 add
        verify(vectorStore, times(1)).add(anyList());
        verify(vectorStore, times(1)).delete(any(Filter.Expression.class));
    }

    @Test
    void rebuildSkipsAlreadyCompletedDocuments() {
        VectorStore vectorStore = mock(VectorStore.class);
        RagProperties properties = new RagProperties();
        DocumentArchive archive = mock(DocumentArchive.class);
        when(archive.isEnabled()).thenReturn(true);

        ArchivedDocument first = new ArchivedDocument(
                UUID.randomUUID().toString(), "第一篇文章", Map.of("source", "a"), "sig", "t1");
        ArchivedDocument second = new ArchivedDocument(
                UUID.randomUUID().toString(), "第二篇文章", Map.of("source", "b"), "sig", "t2");
        stubArchive(archive, first, second);

        RagService service = new RagService(vectorStore, properties, new QueryCircuitBreaker(properties), new QdrantProperties(), () -> false,
                chunkingService(properties), archive, new FakeDocumentPointsPort(), mock(EmbeddingModel.class), new IndexActivityGuard());
        List<String> finished = new ArrayList<>();
        List<ReindexProgress> events = new ArrayList<>();
        ReindexListener listener = new ReindexListener() {
            @Override
            public void onProgress(ReindexProgress progress) {
                events.add(progress);
            }

            @Override
            public void onDocumentFinished(String documentId, boolean success) {
                finished.add(documentId);
            }
        };

        RagService.RebuildResult result = service.reindexArchived(
                false, listener, Set.of(first.documentId()));

        // 跳过的文档计入成功，但不再写入、不再触发完成回调
        assertThat(result.succeeded()).isEqualTo(2);
        assertThat(finished).containsExactly(second.documentId());
        assertThat(events.getLast().stage()).isEqualTo(ReindexProgress.Stage.COMPLETED);
        assertThat(events.getLast().processed()).isEqualTo(2);
        verify(vectorStore, times(1)).add(anyList());
    }

    @Test
    void resumeSkipResetsConsecutiveFailures() {
        VectorStore vectorStore = mock(VectorStore.class);
        RagProperties properties = new RagProperties();
        DocumentArchive archive = mock(DocumentArchive.class);
        when(archive.isEnabled()).thenReturn(true);

        String failingFirst = UUID.randomUUID().toString();
        String skipped = UUID.randomUUID().toString();
        String failingSecond = UUID.randomUUID().toString();
        String failingThird = UUID.randomUUID().toString();
        when(archive.listSummaries()).thenReturn(List.of(
                summary(failingFirst), summary(skipped), summary(failingSecond), summary(failingThird)));
        // 所有未跳过文档都读不出归档正文 → 失败
        when(archive.find(anyString())).thenReturn(Optional.empty());

        RagService service = new RagService(vectorStore, properties, new QueryCircuitBreaker(properties), new QdrantProperties(), () -> false,
                chunkingService(properties), archive, new FakeDocumentPointsPort(), mock(EmbeddingModel.class), new IndexActivityGuard());
        List<ReindexProgress> events = new ArrayList<>();

        // 失败、跳过、失败、失败：跳过代表进度，必须重置连续失败计数
        RagService.RebuildResult result = service.reindexArchived(false, events::add, Set.of(skipped));

        assertThat(result.aborted()).isFalse();
        assertThat(result.succeeded()).isEqualTo(1);
        assertThat(result.failed()).isEqualTo(3);
        assertThat(events).noneMatch(event -> event.stage() == ReindexProgress.Stage.ABORTED);
        assertThat(events.getLast().stage()).isEqualTo(ReindexProgress.Stage.COMPLETED);
    }

    private static ArchivedDocumentSummary summary(String documentId) {
        return ArchivedDocumentSummary.of(new ArchivedDocument(
                documentId, "归档正文", Map.of(), null, "t1"));
    }

    @Test
    void rebuildRefusesEmptyArchive() {
        RagProperties properties = new RagProperties();
        DocumentArchive archive = mock(DocumentArchive.class);
        when(archive.isEnabled()).thenReturn(true);
        when(archive.listSummaries()).thenReturn(List.of());

        RagService service = new RagService(mock(VectorStore.class), properties, new QueryCircuitBreaker(properties), new QdrantProperties(), () -> false,
                chunkingService(properties), archive, new FakeDocumentPointsPort(), mock(EmbeddingModel.class), new IndexActivityGuard());

        assertThatThrownBy(service::rebuild)
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("拒绝清空");
    }

    @Test
    void rebuildRefusesToClearWhenArchiveIsCorrupt() {
        VectorStore vectorStore = mock(VectorStore.class);
        RagProperties properties = new RagProperties();
        DocumentArchive archive = mock(DocumentArchive.class);
        when(archive.isEnabled()).thenReturn(true);
        String readableId = UUID.randomUUID().toString();
        String corruptId = UUID.randomUUID().toString();
        ArchivedDocument readable = new ArchivedDocument(
                readableId, "可读的归档原文", Map.of(), "sig", "t1");
        when(archive.listSummaries()).thenReturn(List.of(
                ArchivedDocumentSummary.of(readable),
                new ArchivedDocumentSummary(corruptId, Map.of(), null, "t2", 10)));
        when(archive.find(readableId)).thenReturn(Optional.of(readable));
        when(archive.find(corruptId)).thenReturn(Optional.empty());

        RagService service = new RagService(vectorStore, properties, new QueryCircuitBreaker(properties), new QdrantProperties(), () -> false,
                chunkingService(properties), archive, new FakeDocumentPointsPort(), mock(EmbeddingModel.class), new IndexActivityGuard());

        assertThatThrownBy(service::rebuild)
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("拒绝清空")
                .hasMessageContaining(corruptId)
                .hasMessageNotContaining(readableId);
        verify(vectorStore, never()).delete(any(Filter.Expression.class));
    }

    @Test
    void listDocumentsPaginates() {
        RagProperties properties = new RagProperties();
        DocumentArchive archive = mock(DocumentArchive.class);
        when(archive.isEnabled()).thenReturn(true);
        String firstId = UUID.randomUUID().toString();
        String secondId = UUID.randomUUID().toString();
        String thirdId = UUID.randomUUID().toString();
        when(archive.listSummaries()).thenReturn(List.of(
                ArchivedDocumentSummary.of(new ArchivedDocument(
                        firstId, "a", Map.of(), "sig", "t1")),
                ArchivedDocumentSummary.of(new ArchivedDocument(
                        secondId, "bb", Map.of(), "sig", "t2")),
                ArchivedDocumentSummary.of(new ArchivedDocument(
                        thirdId, "ccc", Map.of(), "sig", "t3"))));

        RagService service = new RagService(mock(VectorStore.class), properties, new QueryCircuitBreaker(properties), new QdrantProperties(), () -> false,
                chunkingService(properties), archive, new FakeDocumentPointsPort(), mock(EmbeddingModel.class), new IndexActivityGuard());

        RagService.DocumentPage page = service.listDocuments(2, 1);

        assertThat(page.total()).isEqualTo(3);
        assertThat(page.offset()).isEqualTo(1);
        assertThat(page.limit()).isEqualTo(2);
        assertThat(page.documents()).hasSize(2);
        assertThat(page.documents().get(0).documentId()).isEqualTo(secondId);
        assertThat(page.documents().get(0).textLength()).isEqualTo(2);
    }

    @Test
    void searchWithTagsAndCategoryBuildsCombinedFilter() {
        VectorStore vectorStore = mock(VectorStore.class);
        RagProperties properties = new RagProperties();
        properties.getChunking().setStrategy(ChunkingStrategy.FIXED);
        when(vectorStore.similaritySearch(any(SearchRequest.class))).thenReturn(List.of());
        RagService service = new RagService(vectorStore, properties, new QueryCircuitBreaker(properties),
                new QdrantProperties(), () -> false, chunkingService(properties),
                mock(DocumentArchive.class), new FakeDocumentPointsPort(), mock(EmbeddingModel.class), new IndexActivityGuard());

        service.search("任意问题", 4, true, List.of("rag"), "技术");

        ArgumentCaptor<SearchRequest> request = ArgumentCaptor.forClass(SearchRequest.class);
        verify(vectorStore).similaritySearch(request.capture());
        Filter.Expression filter = request.getValue().getFilterExpression();
        assertThat(filter).isNotNull();
        assertThat(filter.toString()).contains("tags").contains("category");
    }

    @Test
    void ingestNormalizesTagsIntoList() {
        VectorStore vectorStore = mock(VectorStore.class);
        RagProperties properties = new RagProperties();
        properties.getChunking().setStrategy(ChunkingStrategy.FIXED);
        RagService service = new RagService(vectorStore, properties, new QueryCircuitBreaker(properties),
                new QdrantProperties(), () -> false, chunkingService(properties),
                mock(DocumentArchive.class), new FakeDocumentPointsPort(), mock(EmbeddingModel.class), new IndexActivityGuard());

        service.ingest("这是一段用于测试的中文文本，内容足够长以便切分。",
                Map.of("tags", "rag,检索", "category", "技术"));

        @SuppressWarnings("unchecked")
        ArgumentCaptor<List<Document>> captor = ArgumentCaptor.forClass(List.class);
        verify(vectorStore).add(captor.capture());
        assertThat(captor.getValue()).isNotEmpty();
        assertThat(captor.getValue().get(0).getMetadata().get("tags"))
                .isEqualTo(List.of("rag", "检索"));
        assertThat(captor.getValue().get(0).getMetadata().get("category")).isEqualTo("技术");
    }

    @Test
    void searchCategoryFilterValueIsLowerCased() {
        VectorStore vectorStore = mock(VectorStore.class);
        RagProperties properties = new RagProperties();
        properties.getChunking().setStrategy(ChunkingStrategy.FIXED);
        when(vectorStore.similaritySearch(any(SearchRequest.class))).thenReturn(List.of());
        RagService service = new RagService(vectorStore, properties, new QueryCircuitBreaker(properties),
                new QdrantProperties(), () -> false, chunkingService(properties),
                mock(DocumentArchive.class), new FakeDocumentPointsPort(), mock(EmbeddingModel.class), new IndexActivityGuard());

        service.search("任意问题", 4, true, null, "Arch");

        ArgumentCaptor<SearchRequest> request = ArgumentCaptor.forClass(SearchRequest.class);
        verify(vectorStore).similaritySearch(request.capture());
        // 存储侧 category 经 DocumentTags 小写化，查询侧必须同步小写才不落空
        assertThat(request.getValue().getFilterExpression().toString())
                .contains("arch").doesNotContain("Arch");
        // 非 Parent-Child 策略也排除父块点（过滤与数据形态绑定）
        assertThat(request.getValue().getFilterExpression().toString()).contains("chunk_type");
    }

    @Test
    void queryReturnsBreakerMessageWhenCircuitOpen() {
        QueryCircuitBreaker breaker = mock(QueryCircuitBreaker.class);
        when(breaker.execute(any())).thenThrow(new QueryUnavailableException(
                "知识库检索暂时不可用（熔断已打开，请稍后重试）", new RuntimeException("call not permitted")));
        RagProperties properties = new RagProperties();
        RagService service = new RagService(mock(VectorStore.class), properties, breaker,
                new QdrantProperties(), () -> false, chunkingService(properties),
                mock(DocumentArchive.class), new FakeDocumentPointsPort(), mock(EmbeddingModel.class), new IndexActivityGuard());

        assertThat(service.query("任意问题", 3))
                .isEqualTo("知识库检索暂时不可用（熔断已打开，请稍后重试）");
    }

    @Test
    void queryFallsBackToEmptyAnswerWhenContextBudgetTooSmall() {
        VectorStore vectorStore = mock(VectorStore.class);
        RagProperties properties = new RagProperties();
        properties.setMaxContextChars(1);
        Document document = Document.builder()
                .id(UUID.randomUUID().toString())
                .text("一段超过预算的正文内容用于触发上下文拼装回退")
                .metadata(Map.of("source", "unit-test"))
                .score(0.9)
                .build();
        when(vectorStore.similaritySearch(any(SearchRequest.class))).thenReturn(List.of(document));
        RagService service = new RagService(vectorStore, properties, new QueryCircuitBreaker(properties),
                new QdrantProperties(), () -> false, chunkingService(properties),
                mock(DocumentArchive.class), new FakeDocumentPointsPort(), mock(EmbeddingModel.class), new IndexActivityGuard());

        assertThat(service.query("任意问题", 3)).isEqualTo(properties.getEmptyContextAnswer());
    }

    @Test
    void reindexRetriesAddOnceWhenFirstWriteFails() {
        VectorStore vectorStore = mock(VectorStore.class);
        RagProperties properties = new RagProperties();
        DocumentArchive archive = mock(DocumentArchive.class);
        when(archive.isEnabled()).thenReturn(true);
        String docId = UUID.randomUUID().toString();
        stubArchive(archive, new ArchivedDocument(docId, "重切正文内容，足够形成分块。", Map.of(), null, "2026-12-11T00:00:00Z"));
        FakeDocumentPointsPort pointsPort = new FakeDocumentPointsPort();
        pointsPort.findPointIdsResult = Optional.of(Set.of());
        doThrow(new IllegalStateException("transient write failure")).doNothing()
                .when(vectorStore).add(anyList());
        RagService service = new RagService(vectorStore, properties, new QueryCircuitBreaker(properties),
                new QdrantProperties(), () -> false, chunkingService(properties),
                archive, pointsPort, mock(EmbeddingModel.class), new IndexActivityGuard());

        RagService.IngestResult result = service.reindexDocument(docId);

        assertThat(result.documentId()).isEqualTo(docId);
        verify(vectorStore, times(2)).add(anyList());
    }

    @Test
    void reindexRetryRespectsRevokedWriteFence() {
        VectorStore vectorStore = mock(VectorStore.class);
        RagProperties properties = new RagProperties();
        DocumentArchive archive = mock(DocumentArchive.class);
        when(archive.isEnabled()).thenReturn(true);
        String docId = UUID.randomUUID().toString();
        stubArchive(archive, new ArchivedDocument(docId, "重切正文内容，足够形成分块。", Map.of(), null, "2026-12-11T00:00:00Z"));
        FakeDocumentPointsPort pointsPort = new FakeDocumentPointsPort();
        pointsPort.findPointIdsResult = Optional.of(Set.of());
        doThrow(new IllegalStateException("transient write failure"))
                .when(vectorStore).add(anyList());
        ReindexListener listener = mock(ReindexListener.class);
        when(listener.isWritable()).thenReturn(true, false);
        RagService service = new RagService(vectorStore, properties, new QueryCircuitBreaker(properties),
                new QdrantProperties(), () -> false, chunkingService(properties),
                archive, pointsPort, mock(EmbeddingModel.class), new IndexActivityGuard());

        // 首次写入前栅栏放行、失败后看门狗撤销：重试必须撞栅栏，不得发出第二次写入
        assertThatThrownBy(() -> service.reindexArchived(false, listener))
                .isInstanceOf(ReindexRevokedException.class);
        verify(vectorStore, times(1)).add(anyList());
    }

    @Test
    void reindexFallbackPathRetriesAddAfterDelete() {
        VectorStore vectorStore = mock(VectorStore.class);
        RagProperties properties = new RagProperties();
        DocumentArchive archive = mock(DocumentArchive.class);
        when(archive.isEnabled()).thenReturn(true);
        String docId = UUID.randomUUID().toString();
        stubArchive(archive, new ArchivedDocument(docId, "回退路径重切正文，足够形成分块。", Map.of(), null, "2026-12-11T00:00:00Z"));
        // FakeDocumentPointsPort 默认 findPointIdsResult=empty → 走先删后写回退路径
        doThrow(new IllegalStateException("transient write failure")).doNothing()
                .when(vectorStore).add(anyList());
        RagService service = new RagService(vectorStore, properties, new QueryCircuitBreaker(properties),
                new QdrantProperties(), () -> false, chunkingService(properties),
                archive, new FakeDocumentPointsPort(), mock(EmbeddingModel.class), new IndexActivityGuard());

        RagService.IngestResult result = service.reindexDocument(docId);

        assertThat(result.documentId()).isEqualTo(docId);
        verify(vectorStore, times(2)).add(anyList());
    }

    @Test
    void invalidParameterValidationPrecedesActivityGate() throws Exception {
        VectorStore vectorStore = mock(VectorStore.class);
        RagProperties properties = new RagProperties();
        IndexActivityGuard guard = new IndexActivityGuard();
        RagService service = new RagService(vectorStore, properties, new QueryCircuitBreaker(properties),
                new QdrantProperties(), () -> false, chunkingService(properties),
                mock(DocumentArchive.class), new FakeDocumentPointsPort(), mock(EmbeddingModel.class), guard);
        IndexActivityGuard.Lease lease = acquireOnAnotherThread(guard, IndexActivityGuard.reindex("task-1"));

        try {
            // 廉价参数校验先于门控：他线程持锁时也返回原校验错误，而不是“索引活动进行中”
            assertThatThrownBy(() -> service.ingest("   ", null))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("text 不能为空");
            assertThatThrownBy(() -> service.delete("not-a-uuid"))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("documentId 必须是 UUID");
            verifyNoInteractions(vectorStore);
        } finally {
            guard.release(lease);
        }
    }

    @Test
    void ingestRejectedWhileActivityLeaseHeldByAnotherThread() throws Exception {
        VectorStore vectorStore = mock(VectorStore.class);
        RagProperties properties = new RagProperties();
        IndexActivityGuard guard = new IndexActivityGuard();
        RagService service = new RagService(vectorStore, properties, new QueryCircuitBreaker(properties),
                new QdrantProperties(), () -> false, chunkingService(properties),
                mock(DocumentArchive.class), new FakeDocumentPointsPort(), mock(EmbeddingModel.class), guard);
        IndexActivityGuard.Lease lease = acquireOnAnotherThread(guard, IndexActivityGuard.reindex("task-1"));

        try {
            assertThatThrownBy(() -> service.ingest("hello", null))
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining("索引活动进行中")
                    .hasMessageContaining("reindex:task-1");
            verifyNoInteractions(vectorStore);
        } finally {
            guard.release(lease);
        }
    }

    @Test
    void updateRejectedWhileActivityLeaseHeldByAnotherThread() throws Exception {
        VectorStore vectorStore = mock(VectorStore.class);
        RagProperties properties = new RagProperties();
        IndexActivityGuard guard = new IndexActivityGuard();
        RagService service = new RagService(vectorStore, properties, new QueryCircuitBreaker(properties),
                new QdrantProperties(), () -> false, chunkingService(properties),
                mock(DocumentArchive.class), new FakeDocumentPointsPort(), mock(EmbeddingModel.class), guard);
        IndexActivityGuard.Lease lease = acquireOnAnotherThread(guard, IndexActivityGuard.reindex("task-1"));
        String documentId = UUID.randomUUID().toString();

        try {
            assertThatThrownBy(() -> service.update(documentId, "新的完整文本", null))
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining("索引活动进行中");
            verifyNoInteractions(vectorStore);
        } finally {
            guard.release(lease);
        }
    }

    @Test
    void deleteRejectedWhileActivityLeaseHeldByAnotherThread() throws Exception {
        VectorStore vectorStore = mock(VectorStore.class);
        RagProperties properties = new RagProperties();
        IndexActivityGuard guard = new IndexActivityGuard();
        RagService service = new RagService(vectorStore, properties, new QueryCircuitBreaker(properties),
                new QdrantProperties(), () -> false, chunkingService(properties),
                mock(DocumentArchive.class), new FakeDocumentPointsPort(), mock(EmbeddingModel.class), guard);
        IndexActivityGuard.Lease lease = acquireOnAnotherThread(guard, IndexActivityGuard.reindex("task-1"));
        String documentId = UUID.randomUUID().toString();

        try {
            assertThatThrownBy(() -> service.delete(documentId))
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining("索引活动进行中");
            verifyNoInteractions(vectorStore);
        } finally {
            guard.release(lease);
        }
    }

    @Test
    void upsertRejectedWhileActivityLeaseHeldByAnotherThread() throws Exception {
        VectorStore vectorStore = mock(VectorStore.class);
        RagProperties properties = new RagProperties();
        IndexActivityGuard guard = new IndexActivityGuard();
        RagService service = new RagService(vectorStore, properties, new QueryCircuitBreaker(properties),
                new QdrantProperties(), () -> false, chunkingService(properties),
                mock(DocumentArchive.class), new FakeDocumentPointsPort(), mock(EmbeddingModel.class), guard);
        IndexActivityGuard.Lease lease = acquireOnAnotherThread(guard, IndexActivityGuard.reindex("task-1"));
        String documentId = UUID.randomUUID().toString();

        try {
            assertThatThrownBy(() -> service.upsert(documentId, "新的完整文本", null))
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining("索引活动进行中");
            verifyNoInteractions(vectorStore);
        } finally {
            guard.release(lease);
        }
    }

    @Test
    void reindexDocumentRejectedWhileActivityLeaseHeldByAnotherThread() throws Exception {
        VectorStore vectorStore = mock(VectorStore.class);
        RagProperties properties = new RagProperties();
        IndexActivityGuard guard = new IndexActivityGuard();
        RagService service = new RagService(vectorStore, properties, new QueryCircuitBreaker(properties),
                new QdrantProperties(), () -> false, chunkingService(properties),
                mock(DocumentArchive.class), new FakeDocumentPointsPort(), mock(EmbeddingModel.class), guard);
        IndexActivityGuard.Lease lease = acquireOnAnotherThread(guard, IndexActivityGuard.reindex("task-1"));
        String documentId = UUID.randomUUID().toString();

        try {
            assertThatThrownBy(() -> service.reindexDocument(documentId))
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining("索引活动进行中");
            verifyNoInteractions(vectorStore);
        } finally {
            guard.release(lease);
        }
    }

    @Test
    void reindexRejectedWhileActivityLeaseHeldByAnotherThread() throws Exception {
        VectorStore vectorStore = mock(VectorStore.class);
        RagProperties properties = new RagProperties();
        IndexActivityGuard guard = new IndexActivityGuard();
        RagService service = new RagService(vectorStore, properties, new QueryCircuitBreaker(properties),
                new QdrantProperties(), () -> false, chunkingService(properties),
                mock(DocumentArchive.class), new FakeDocumentPointsPort(), mock(EmbeddingModel.class), guard);
        IndexActivityGuard.Lease lease = acquireOnAnotherThread(guard, IndexActivityGuard.reindex("task-1"));
        String documentId = UUID.randomUUID().toString();

        try {
            assertThatThrownBy(() -> service.reindex(documentId, "重切正文", null))
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining("索引活动进行中");
            verifyNoInteractions(vectorStore);
        } finally {
            guard.release(lease);
        }
    }

    @Test
    void nestedWriteAllowedWhenCurrentThreadHoldsLease() {
        VectorStore vectorStore = mock(VectorStore.class);
        RagProperties properties = new RagProperties();
        IndexActivityGuard guard = new IndexActivityGuard();
        RagService service = new RagService(vectorStore, properties, new QueryCircuitBreaker(properties),
                new QdrantProperties(), () -> false, chunkingService(properties),
                mock(DocumentArchive.class), new FakeDocumentPointsPort(), mock(EmbeddingModel.class), guard);
        IndexActivityGuard.Lease lease =
                guard.tryAcquire(IndexActivityGuard.reindex("task-1")).orElseThrow();

        try {
            RagService.IngestResult result = service.ingest("hello world", null);

            assertThat(result.chunkCount()).isPositive();
            verify(vectorStore).add(anyList());
            // 嵌套写入不得释放外层租约
            assertThat(guard.isHeldByCurrentThread()).isTrue();
            assertThat(guard.owner()).contains(IndexActivityGuard.reindex("task-1"));
        } finally {
            guard.release(lease);
        }
    }

    @Test
    void serviceWriteHoldsLeaseDuringBodyAndReleasesAfterwards() {
        VectorStore vectorStore = mock(VectorStore.class);
        RagProperties properties = new RagProperties();
        IndexActivityGuard guard = new IndexActivityGuard();
        RagService service = new RagService(vectorStore, properties, new QueryCircuitBreaker(properties),
                new QdrantProperties(), () -> false, chunkingService(properties),
                mock(DocumentArchive.class), new FakeDocumentPointsPort(), mock(EmbeddingModel.class), guard);
        java.util.concurrent.atomic.AtomicBoolean heldDuringWrite = new java.util.concurrent.atomic.AtomicBoolean();
        org.mockito.Mockito.doAnswer(invocation -> {
            heldDuringWrite.set(guard.isHeldByCurrentThread());
            return null;
        }).when(vectorStore).add(anyList());

        service.ingest("hello world", null);

        assertThat(heldDuringWrite).isTrue();
        assertThat(guard.owner()).isEmpty();
    }

    @Test
    void serviceWriteReleasesLeaseWhenBodyFails() {
        VectorStore vectorStore = mock(VectorStore.class);
        RagProperties properties = new RagProperties();
        IndexActivityGuard guard = new IndexActivityGuard();
        RagService service = new RagService(vectorStore, properties, new QueryCircuitBreaker(properties),
                new QdrantProperties(), () -> false, chunkingService(properties),
                mock(DocumentArchive.class), new FakeDocumentPointsPort(), mock(EmbeddingModel.class), guard);
        doThrow(new IllegalStateException("vector write failed")).when(vectorStore).add(anyList());

        assertThatThrownBy(() -> service.ingest("hello world", null))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("vector write failed");
        assertThat(guard.owner()).isEmpty();
    }

    @Test
    void retentionMarkerMetadataIsNotIndexed() {
        VectorStore vectorStore = mock(VectorStore.class);
        RagProperties properties = new RagProperties();
        RagService service = new RagService(vectorStore, properties, new QueryCircuitBreaker(properties),
                new QdrantProperties(), () -> false, chunkingService(properties),
                mock(DocumentArchive.class), new FakeDocumentPointsPort(), mock(EmbeddingModel.class),
                new IndexActivityGuard());

        service.ingest("hello world", Map.of(
                "_retention_vectors_deleted_at", "2026-12-12T00:00:00Z",
                "source", "unit-test"));

        @SuppressWarnings("unchecked")
        ArgumentCaptor<List<Document>> captor = ArgumentCaptor.forClass(List.class);
        verify(vectorStore).add(captor.capture());
        assertThat(captor.getValue().get(0).getMetadata())
                .doesNotContainKey("_retention_vectors_deleted_at")
                .containsEntry("source", "unit-test");
    }

    @Test
    void retentionMarkerKeysAreStrippedFromBusinessMetadata() {
        VectorStore vectorStore = mock(VectorStore.class);
        RagProperties properties = new RagProperties();
        DocumentArchive archive = mock(DocumentArchive.class);
        RagService service = new RagService(vectorStore, properties, new QueryCircuitBreaker(properties),
                new QdrantProperties(), () -> false, chunkingService(properties),
                archive, new FakeDocumentPointsPort(), mock(EmbeddingModel.class),
                new IndexActivityGuard());

        service.ingest("hello world", Map.of(
                "_retention_vectors_deleted_at", "2099-01-01T00:00:00Z",
                "_retention_other", "x",
                "source", "unit-test"));

        // 归档与向量 payload 必须一致：业务 metadata 里的有效期标记被统一剥除
        verify(archive).save(anyString(), eq("hello world"),
                eq(Map.of("source", "unit-test")), isNull());
        @SuppressWarnings("unchecked")
        ArgumentCaptor<List<Document>> captor = ArgumentCaptor.forClass(List.class);
        verify(vectorStore).add(captor.capture());
        assertThat(captor.getValue()).allSatisfy(document ->
                assertThat(document.getMetadata())
                        .doesNotContainKeys("_retention_vectors_deleted_at", "_retention_other")
                        .containsEntry("source", "unit-test"));
    }

    private static IndexActivityGuard.Lease acquireOnAnotherThread(
            IndexActivityGuard guard, String label) throws Exception {
        java.util.concurrent.ExecutorService executor =
                java.util.concurrent.Executors.newSingleThreadExecutor();
        try {
            return executor.submit(() -> guard.tryAcquire(label).orElseThrow())
                    .get(5, java.util.concurrent.TimeUnit.SECONDS);
        } finally {
            executor.shutdownNow();
        }
    }
}
