package com.smallrag.ragmcp.rag;

import com.smallrag.ragmcp.config.QdrantProperties;
import com.smallrag.ragmcp.rag.vectorstore.CleanupResult;
import com.smallrag.ragmcp.rag.vectorstore.DocumentPointsPort;
import com.smallrag.ragmcp.rag.vectorstore.FakeDocumentPointsPort;
import com.smallrag.ragmcp.rag.vectorstore.ParentPoint;
import com.smallrag.ragmcp.rag.archive.ArchivedDocument;
import com.smallrag.ragmcp.rag.archive.ArchivedDocumentSummary;
import com.smallrag.ragmcp.rag.archive.DocumentArchive;
import com.smallrag.ragmcp.rag.chunking.ChunkingService;
import com.smallrag.ragmcp.rag.chunking.ChunkingStrategy;
import com.smallrag.ragmcp.config.RagProperties;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.mockito.InOrder;
import org.springframework.ai.document.Document;
import org.springframework.ai.embedding.EmbeddingModel;
import org.springframework.ai.vectorstore.SearchRequest;
import org.springframework.ai.vectorstore.VectorStore;
import org.springframework.ai.vectorstore.filter.Filter;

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

    /** 测试工厂：默认装配无副作用的协作者，按需覆盖，避免几十处 10 参构造样板。 */
    private static ServiceBuilder newService(VectorStore vectorStore, RagProperties properties) {
        return new ServiceBuilder(vectorStore, properties);
    }

    private static final class ServiceBuilder {

        private final VectorStore vectorStore;
        private final RagProperties properties;
        private QueryCircuitBreaker breaker;
        private KnowledgeBaseProbe probe = () -> false;
        private DocumentArchive archive;
        private DocumentPointsPort pointsPort;
        private EmbeddingModel embeddingModel;
        private IndexActivityGuard guard;

        private ServiceBuilder(VectorStore vectorStore, RagProperties properties) {
            this.vectorStore = vectorStore;
            this.properties = properties;
            this.breaker = new QueryCircuitBreaker(properties);
            this.archive = mock(DocumentArchive.class);
            this.pointsPort = new FakeDocumentPointsPort();
            this.embeddingModel = mock(EmbeddingModel.class);
            this.guard = new IndexActivityGuard();
        }

        ServiceBuilder breaker(QueryCircuitBreaker breaker) {
            this.breaker = breaker;
            return this;
        }

        ServiceBuilder probe(KnowledgeBaseProbe probe) {
            this.probe = probe;
            return this;
        }

        ServiceBuilder archive(DocumentArchive archive) {
            this.archive = archive;
            return this;
        }

        ServiceBuilder pointsPort(DocumentPointsPort pointsPort) {
            this.pointsPort = pointsPort;
            return this;
        }

        ServiceBuilder guard(IndexActivityGuard guard) {
            this.guard = guard;
            return this;
        }

        EmbeddingModel embeddingModel() {
            return embeddingModel;
        }

        RagService build() {
            return new RagService(vectorStore, properties, breaker, new QdrantProperties(), probe,
                    chunkingService(properties), archive, pointsPort, embeddingModel, guard);
        }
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
        properties.setMmrLambda(0.5);
        // 若探活没有短路，MMR 会对这组候选真实调用 Embedding：让 embedding 断言具备区分度
        when(vectorStore.similaritySearch(any(SearchRequest.class))).thenReturn(List.of(
                plainHit("甲", 0.9), plainHit("乙", 0.8), plainHit("丙", 0.7), plainHit("丁", 0.6)));

        ServiceBuilder builder = newService(vectorStore, properties).probe(() -> true);
        RagService service = builder.build();

        assertThat(service.query("项目支持哪些向量数据库？", 3, null, null))
                .isEqualTo(properties.getEmptyContextAnswer());
        // 短路必须同时跳过向量库与 Embedding：只断言前者无法发现“探活失效后仍去嵌入”
        verifyNoInteractions(vectorStore, builder.embeddingModel());
    }

    @Test
    void noHitsReturnsFriendlyMessage() {
        VectorStore vectorStore = mock(VectorStore.class);
        RagProperties properties = new RagProperties();
        when(vectorStore.similaritySearch(any(SearchRequest.class))).thenReturn(List.of());

        RagService service = newService(vectorStore, properties).build();

        assertThat(service.query("任意问题", 3, null, null)).isEqualTo(properties.getEmptyContextAnswer());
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

        RagService service = newService(vectorStore, properties).build();

        assertThat(service.query("向量库是什么？", 3, null, null))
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
        // 显式固定窗口：块数与重叠断言不随默认值调整而变化
        properties.setChunkSize(800);
        properties.setChunkOverlap(100);
        RagService service = newService(vectorStore, properties).build();

        @SuppressWarnings("unchecked")
        ArgumentCaptor<List<Document>> captor = ArgumentCaptor.forClass(List.class);

        RagService.IngestResult result = service.ingest("字".repeat(2000), Map.of("source", "unit-test"));

        verify(vectorStore).add(captor.capture());
        List<Document> documents = captor.getValue();
        assertThat(documents).hasSize(3);
        // 真正的“重叠”断言：后一块以前一块末尾 100 字开头
        String first = documents.get(0).getText();
        String second = documents.get(1).getText();
        assertThat(first).hasSize(800);
        assertThat(second).startsWith(first.substring(700));
        assertThat(documents.get(2).getText()).startsWith(second.substring(700));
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
        RagService service = newService(mock(VectorStore.class), properties).build();

        assertThatThrownBy(() -> service.ingest("  ", null))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("不能为空");
    }

    @Test
    void parentChildSearchFiltersChildrenAndExpandsParentText() {
        VectorStore vectorStore = mock(VectorStore.class);
        FakeDocumentPointsPort pointsPort = new FakeDocumentPointsPort();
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
        pointsPort.parents = Map.ofEntries(parent("doc-1#p0", "父块正文包含完整上下文"));

        RagService service = newService(vectorStore, properties).pointsPort(pointsPort).build();

        ArgumentCaptor<SearchRequest> requestCaptor = ArgumentCaptor.forClass(SearchRequest.class);
        String context = service.query("上下文是什么？", 2, null, null);

        verify(vectorStore).similaritySearch(requestCaptor.capture());
        Filter.Expression filter = requestCaptor.getValue().getFilterExpression();
        assertThat(filter).isNotNull();
        // Parent-Child 只召回子块：断言表达式本身，而不是“有没有过滤”
        assertLeaf(filter, Filter.ExpressionType.EQ, "chunk_type", "child");
        assertThat(context)
                .contains("父块正文包含完整上下文")
                .contains("source=handbook")
                .doesNotContain("命中的子块");
    }

    @Test
    void parentChildSearchDeduplicatesHitsFromSameParent() {
        VectorStore vectorStore = mock(VectorStore.class);
        FakeDocumentPointsPort pointsPort = new FakeDocumentPointsPort();
        RagProperties properties = new RagProperties();
        properties.getChunking().setStrategy(ChunkingStrategy.PARENT_CHILD);

        Document first = childHit("doc-1#p0", "子块一", 0.9);
        Document second = childHit("doc-1#p0", "子块二", 0.85);
        Document third = childHit("doc-1#p1", "子块三", 0.7);
        when(vectorStore.similaritySearch(any(SearchRequest.class)))
                .thenReturn(List.of(first, second, third));
        pointsPort.parents = Map.ofEntries(
                parent("doc-1#p0", "第一个父块的正文"),
                parent("doc-1#p1", "第二个父块的正文"));

        RagService service = newService(vectorStore, properties).pointsPort(pointsPort).build();

        String context = service.query("问题", 2, null, null);

        // 同一父块的两次命中只保留一条，topK=2 返回两个不同父块
        assertThat(context).contains("第一个父块的正文").contains("第二个父块的正文");
        assertThat(context.indexOf("第一个父块的正文")).isEqualTo(context.lastIndexOf("第一个父块的正文"));
    }

    @Test
    void contextTruncatesAroundMatchedChildInsteadOfHead() {
        VectorStore vectorStore = mock(VectorStore.class);
        FakeDocumentPointsPort pointsPort = new FakeDocumentPointsPort();
        RagProperties properties = new RagProperties();
        properties.getChunking().setStrategy(ChunkingStrategy.PARENT_CHILD);
        properties.setMaxChunkChars(50);

        String parentText = "前导内容。".repeat(20) + "命中的关键内容。" + "后续内容。".repeat(20);
        when(vectorStore.similaritySearch(any(SearchRequest.class)))
                .thenReturn(List.of(childHit("doc-1#p0", "命中的关键内容。", 0.9)));
        pointsPort.parents = Map.ofEntries(parent("doc-1#p0", parentText));

        RagService service = newService(vectorStore, properties).pointsPort(pointsPort).build();

        String context = service.query("问题", 1, null, null);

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

        RagService service = newService(vectorStore, properties).build();

        String context = service.query("问题", 1, null, null);

        assertThat(context).contains("H".repeat(10)).doesNotContain("ZZ");
    }

    @Test
    void parentChildIngestStoresParentsAsIndependentPoints() {
        VectorStore vectorStore = mock(VectorStore.class);
        RagProperties properties = new RagProperties();

        RagService service = newService(vectorStore, properties).build();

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
            assertThat(d.getId()).isEqualTo(com.smallrag.ragmcp.rag.vectorstore.PointIds.parentPointUuid(parentId).toString());
            assertThat(d.getText()).isNotBlank();
        });
        assertThat(result.chunkCount()).isEqualTo(children.size());
    }

    @Test
    void parentFetchFailureFallsBackToChildHits() {
        VectorStore vectorStore = mock(VectorStore.class);
        FakeDocumentPointsPort pointsPort = new FakeDocumentPointsPort();
        RagProperties properties = new RagProperties();
        properties.getChunking().setStrategy(ChunkingStrategy.PARENT_CHILD);

        when(vectorStore.similaritySearch(any(SearchRequest.class)))
                .thenReturn(List.of(childHit("doc-1#p0", "命中的子块", 0.9)));
        // 默认 parents 为空 map，即取回失败后的回退路径

        RagService service = newService(vectorStore, properties).pointsPort(pointsPort).build();

        String context = service.query("问题", 2, null, null);

        // 父块取回失败不中断检索：回退为子块原文
        assertThat(context).contains("命中的子块");
    }

    private static Document plainHit(String text, double score) {
        return Document.builder()
                .id(UUID.randomUUID().toString())
                .text(text)
                .score(score)
                .build();
    }

    private static Document childHit(String parentId, String text, double score) {
        return Document.builder()
                .id(UUID.randomUUID().toString())
                .text(text)
                .metadata(Map.of("chunk_type", "child", "parent_id", parentId))
                .score(score)
                .build();
    }

    private static Map.Entry<String, ParentPoint> parent(String parentId, String text) {
        return Map.entry(parentId, new ParentPoint(parentId, parentId, text, null));
    }

    @Test
    void ingestArchivesOriginalDocumentForAutomaticRechunk() {
        VectorStore vectorStore = mock(VectorStore.class);
        RagProperties properties = new RagProperties();
        DocumentArchive archive = mock(DocumentArchive.class);
        RagService service = newService(vectorStore, properties).archive(archive).build();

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
        RagService service = newService(vectorStore, properties).archive(archive).build();

        assertThatThrownBy(() -> service.ingest("hello", null))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("qdrant down");
        // 入库可能已部分写入：回滚必须同时清理该文档的残留向量，而不只是删归档
        ArgumentCaptor<Filter.Expression> filter = ArgumentCaptor.forClass(Filter.Expression.class);
        verify(vectorStore).delete(filter.capture());
        ArgumentCaptor<String> archivedId = ArgumentCaptor.forClass(String.class);
        verify(archive).delete(archivedId.capture());
        // 清理范围必须是刚写入的那篇文档，而不是任意过滤条件
        assertLeaf(filter.getValue(), Filter.ExpressionType.EQ, "doc_id", archivedId.getValue());
    }

    @Test
    void ingestKeepsArchiveWhenRollbackCleanupFails() {
        VectorStore vectorStore = mock(VectorStore.class);
        doThrow(new IllegalStateException("qdrant down")).when(vectorStore).add(anyList());
        doThrow(new IllegalStateException("delete down")).when(vectorStore)
                .delete(any(Filter.Expression.class));
        RagProperties properties = new RagProperties();
        DocumentArchive archive = mock(DocumentArchive.class);
        RagService service = newService(vectorStore, properties).archive(archive).build();

        assertThatThrownBy(() -> service.ingest("hello", null))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("qdrant down");
        // 残留片段清不掉时不得删除归档：它是启动自愈对账的唯一来源
        verify(archive, never()).delete(anyString());
    }

    @Test
    void ingestRollbackKeepsOriginalFailureWhenArchiveDeleteThrows() {
        VectorStore vectorStore = mock(VectorStore.class);
        doThrow(new IllegalStateException("qdrant down")).when(vectorStore).add(anyList());
        RagProperties properties = new RagProperties();
        DocumentArchive archive = mock(DocumentArchive.class);
        doThrow(new IllegalStateException("archive delete down")).when(archive).delete(anyString());
        RagService service = newService(vectorStore, properties).archive(archive).build();

        // 归档删除失败不能覆盖真正的入库异常：调用方必须看到 qdrant down，归档错误作为 suppressed
        assertThatThrownBy(() -> service.ingest("hello", null))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("qdrant down")
                .satisfies(error -> assertThat(error.getSuppressed())
                        .hasSize(1)
                        .allSatisfy(suppressed -> assertThat(suppressed)
                                .isInstanceOf(IllegalStateException.class)
                                .hasMessageContaining("archive delete down")));
    }

    @Test
    void reindexDocumentInvalidatesSignatureBeforeReindexingEvenOnError() {
        VectorStore vectorStore = mock(VectorStore.class);
        RagProperties properties = new RagProperties();
        DocumentArchive archive = mock(DocumentArchive.class);
        when(archive.isEnabled()).thenReturn(true);
        String docId = UUID.randomUUID().toString();
        String text = "重切失败的正文内容，足够形成分块。";
        Map<String, String> metadata = Map.of("source", "handbook");
        stubArchive(archive, new ArchivedDocument(docId, text, metadata, "old-signature", "2026-12-11T00:00:00Z"));
        // Error 不走 catch(RuntimeException)：只有“重切前先失效签名”能覆盖崩溃窗口
        doThrow(new OutOfMemoryError("heap exhausted")).when(vectorStore).add(anyList());
        RagService service = newService(vectorStore, properties).archive(archive).build();

        assertThatThrownBy(() -> service.reindexDocument(docId))
                .isInstanceOf(OutOfMemoryError.class);
        verify(archive).save(docId, text, metadata, null);
    }

    @Test
    void reindexDeletesOldChunksBeforeAddingNewOnes() {
        VectorStore vectorStore = mock(VectorStore.class);
        RagProperties properties = new RagProperties();
        RagService service = newService(vectorStore, properties).build();
        String documentId = UUID.randomUUID().toString();

        service.reindex(documentId, "a".repeat(2000), Map.of());

        var ordered = inOrder(vectorStore);
        ArgumentCaptor<Filter.Expression> filter = ArgumentCaptor.forClass(Filter.Expression.class);
        ordered.verify(vectorStore).delete(filter.capture());
        assertLeaf(filter.getValue(), Filter.ExpressionType.EQ, "doc_id", documentId);
        ordered.verify(vectorStore).add(anyList());
    }

    @Test
    void reindexWritesNewChunksBeforeDeletingOldOnesWhenIdsAreKnown() throws Exception {
        VectorStore vectorStore = mock(VectorStore.class);
        DocumentPointsPort pointsPort = mock(DocumentPointsPort.class);
        String oldPointId = UUID.randomUUID().toString();
        when(pointsPort.findPointIds(anyString())).thenReturn(Optional.of(Set.of(oldPointId)));
        RagProperties properties = new RagProperties();
        RagService service = newService(vectorStore, properties).pointsPort(pointsPort).build();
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
        RagService service = newService(vectorStore, properties).build();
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
        pointsPort.cleanupResult = new CleanupResult(2, 1, 0);
        RagProperties properties = new RagProperties();
        RagService service = newService(mock(VectorStore.class), properties).pointsPort(pointsPort).build();

        CleanupResult result = service.cleanupOrphans();

        assertThat(result.parentPoints()).isEqualTo(2);
        assertThat(result.orphanParents()).isEqualTo(1);
        assertThat(pointsPort.cleanupCalls).isEqualTo(1);
    }

    @Test
    void manualRebuildEntriesRespectIndexActivityLock() throws Exception {
        IndexActivityGuard guard = new IndexActivityGuard();
        // 在另一线程持有租约：同线程会被当作嵌套写入放行，必须模拟外部索引活动
        java.util.concurrent.CountDownLatch acquired = new java.util.concurrent.CountDownLatch(1);
        java.util.concurrent.CountDownLatch release = new java.util.concurrent.CountDownLatch(1);
        Thread holder = new Thread(() -> {
            IndexActivityGuard.Lease lease = guard.tryAcquire(IndexActivityGuard.SOURCES).orElseThrow();
            acquired.countDown();
            try {
                release.await(5, java.util.concurrent.TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            } finally {
                guard.release(lease);
            }
        });
        holder.start();
        assertThat(acquired.await(5, java.util.concurrent.TimeUnit.SECONDS)).isTrue();
        try {
            RagService service = newService(mock(VectorStore.class), new RagProperties()).guard(guard).build();

            // 公共写入口必须与单篇写入一致地尊重活动锁，不能绕过门控并发写
            // （原 reindexAll/rebuild 门面已删：分别等价于 reindexArchived(false/true, NOOP)，下方两条覆盖）
            assertThatThrownBy(service::cleanupOrphans).isInstanceOf(IllegalStateException.class);
            // 归档重建同样是复合写入入口：不能绕过活动锁直接并发写（clearFirst true/false 两条路径）
            assertThatThrownBy(() -> service.reindexArchived(false, null))
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining(IndexActivityGuard.SOURCES);
            assertThatThrownBy(() -> service.reindexArchived(true, null))
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining(IndexActivityGuard.SOURCES);
        } finally {
            release.countDown();
            holder.join(5000);
        }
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
        RagService service = newService(vectorStore, properties).archive(archive).build();

        RagService.IngestResult result = service.update(documentId, "新的完整文本", null);

        verify(archive).save(documentId, "新的完整文本", Map.of("source", "handbook"), null);
        ArgumentCaptor<Filter.Expression> filter = ArgumentCaptor.forClass(Filter.Expression.class);
        verify(vectorStore).delete(filter.capture());
        assertLeaf(filter.getValue(), Filter.ExpressionType.EQ, "doc_id", documentId);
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
        RagService service = newService(vectorStore, properties).archive(archive).build();

        RagService.IngestResult result = service.upsert(
                documentId, "目录导入的完整文本", Map.of("source", "notes/a.md"));

        verify(archive).save(documentId, "目录导入的完整文本", Map.of("source", "notes/a.md"), null);
        ArgumentCaptor<Filter.Expression> filter = ArgumentCaptor.forClass(Filter.Expression.class);
        verify(vectorStore).delete(filter.capture());
        assertLeaf(filter.getValue(), Filter.ExpressionType.EQ, "doc_id", documentId);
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
        RagService service = newService(vectorStore, properties).archive(archive).build();

        service.upsert(documentId, "新的完整文本", null);

        verify(archive).save(documentId, "新的完整文本", Map.of("source", "handbook"), null);
    }

    @Test
    void deleteRemovesChunksAndArchive() {
        VectorStore vectorStore = mock(VectorStore.class);
        RagProperties properties = new RagProperties();
        DocumentArchive archive = mock(DocumentArchive.class);
        when(archive.isEnabled()).thenReturn(true);
        RagService service = newService(vectorStore, properties).archive(archive).build();
        String documentId = UUID.randomUUID().toString();
        when(archive.find(documentId)).thenReturn(Optional.of(new ArchivedDocument(
                documentId, "旧文本", Map.of("source", "handbook"), "sig", "t1")));
        when(archive.delete(documentId)).thenReturn(true);

        RagService.DeleteResult result = service.delete(documentId);

        ArgumentCaptor<Filter.Expression> filter = ArgumentCaptor.forClass(Filter.Expression.class);
        verify(vectorStore).delete(filter.capture());
        assertLeaf(filter.getValue(), Filter.ExpressionType.EQ, "doc_id", documentId);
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
        RagService service = newService(vectorStore, properties).archive(archive).build();

        RagService.DeleteResult result = service.delete("11111111-1111-1111-1111-111111111111");

        assertThat(result.documentExisted()).isFalse();
        assertThat(result.archiveStatus()).isEqualTo(RagService.ArchiveStatus.NOT_FOUND);
    }

    @Test
    void deleteReportsDisabledWhenArchiveDisabled() {
        VectorStore vectorStore = mock(VectorStore.class);
        RagProperties properties = new RagProperties();
        DocumentArchive archive = mock(DocumentArchive.class);
        RagService service = newService(vectorStore, properties).archive(archive).build();

        RagService.DeleteResult result = service.delete("22222222-2222-2222-2222-222222222222");

        assertThat(result.documentExisted()).isFalse();
        assertThat(result.archiveStatus()).isEqualTo(RagService.ArchiveStatus.DISABLED);
        verify(archive, never()).delete(anyString());
    }

    @Test
    void deleteReportsFailedAndResetsSignatureWhenArchiveDeleteFails() {
        VectorStore vectorStore = mock(VectorStore.class);
        RagProperties properties = new RagProperties();
        DocumentArchive archive = mock(DocumentArchive.class);
        String documentId = "33333333-3333-3333-3333-333333333333";
        when(archive.isEnabled()).thenReturn(true);
        when(archive.find(documentId)).thenReturn(Optional.of(new ArchivedDocument(
                documentId, "待恢复的原文", Map.of("source", "handbook"), "old-signature", "t1")));
        when(archive.delete(documentId)).thenReturn(false);
        RagService service = newService(vectorStore, properties).archive(archive).build();

        RagService.DeleteResult result = service.delete(documentId);

        assertThat(result.documentExisted()).isTrue();
        assertThat(result.archiveStatus()).isEqualTo(RagService.ArchiveStatus.FAILED);
        // 签名复位为 null：下次启动自动重切会选中该文档并恢复向量
        verify(archive).save(documentId, "待恢复的原文", Map.of("source", "handbook"), null);
    }

    @Test
    void deletePreResetsSignatureBeforeDeletingVectorsWhenArchiveDeleteThrows() {
        VectorStore vectorStore = mock(VectorStore.class);
        RagProperties properties = new RagProperties();
        DocumentArchive archive = mock(DocumentArchive.class);
        String documentId = "55555555-5555-4555-8555-555555555555";
        when(archive.isEnabled()).thenReturn(true);
        when(archive.find(documentId)).thenReturn(Optional.of(new ArchivedDocument(
                documentId, "待恢复的原文", Map.of("source", "handbook"), "old-signature", "t1")));
        when(archive.delete(documentId)).thenThrow(new IllegalStateException("索引枚举失败"));
        RagService service = newService(vectorStore, properties).archive(archive).build();

        assertThatThrownBy(() -> service.delete(documentId))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("索引枚举失败");

        // 向量已删、归档仍在：签名必须已在删向量之前预复位，启动自愈才会重切恢复
        InOrder ordered = inOrder(archive, vectorStore);
        ordered.verify(archive).save(documentId, "待恢复的原文", Map.of("source", "handbook"), null);
        ordered.verify(vectorStore).delete(any(Filter.Expression.class));
    }

    @Test
    void deleteAbortsBeforeVectorDeleteWhenSignaturePreResetFails() {
        VectorStore vectorStore = mock(VectorStore.class);
        RagProperties properties = new RagProperties();
        DocumentArchive archive = mock(DocumentArchive.class);
        String documentId = "66666666-6666-4666-8666-666666666666";
        when(archive.isEnabled()).thenReturn(true);
        when(archive.find(documentId)).thenReturn(Optional.of(new ArchivedDocument(
                documentId, "保留的原文", Map.of(), "old-signature", "t1")));
        doThrow(new IllegalStateException("归档不可写"))
                .when(archive).save(documentId, "保留的原文", Map.of(), null);
        RagService service = newService(vectorStore, properties).archive(archive).build();

        RagService.DeleteResult result = service.delete(documentId);

        // 预复位失败必须中止：向量与归档原样保留，可重试；MCP 层据 FAILED 输出 deleted=false
        assertThat(result.documentExisted()).isTrue();
        assertThat(result.archiveStatus()).isEqualTo(RagService.ArchiveStatus.FAILED);
        verify(vectorStore, never()).delete(any(Filter.Expression.class));
        verify(archive, never()).delete(anyString());
    }

    @Test
    void deleteStillReportsFailedWhenSignatureResetFails() {
        VectorStore vectorStore = mock(VectorStore.class);
        RagProperties properties = new RagProperties();
        DocumentArchive archive = mock(DocumentArchive.class);
        String documentId = "33333333-3333-3333-3333-333333333333";
        when(archive.isEnabled()).thenReturn(true);
        when(archive.find(documentId)).thenReturn(Optional.of(new ArchivedDocument(
                documentId, "待恢复的原文", Map.of(), "old-signature", "t1")));
        when(archive.delete(documentId)).thenReturn(false);
        doThrow(new IllegalStateException("归档不可写"))
                .when(archive).save(documentId, "待恢复的原文", Map.of(), null);
        RagService service = newService(vectorStore, properties).archive(archive).build();

        RagService.DeleteResult result = service.delete(documentId);

        assertThat(result.archiveStatus()).isEqualTo(RagService.ArchiveStatus.FAILED);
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

        RagService service = newService(mock(VectorStore.class), properties).archive(archive).build();

        RagService.DocumentPage page = service.listDocuments(2, 1);

        assertThat(page.total()).isEqualTo(3);
        assertThat(page.offset()).isEqualTo(1);
        assertThat(page.limit()).isEqualTo(2);
        assertThat(page.documents()).hasSize(2);
        assertThat(page.documents().get(0).documentId()).isEqualTo(secondId);
        assertThat(page.documents().get(0).textLength()).isEqualTo(2);
    }

    @Test
    void ingestNormalizesTagsIntoList() {
        VectorStore vectorStore = mock(VectorStore.class);
        RagProperties properties = new RagProperties();
        properties.getChunking().setStrategy(ChunkingStrategy.FIXED);
        RagService service = newService(vectorStore, properties).build();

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
    void queryReturnsBreakerMessageWhenCircuitOpen() {
        QueryCircuitBreaker breaker = mock(QueryCircuitBreaker.class);
        when(breaker.execute(any())).thenThrow(new QueryUnavailableException(
                "知识库检索暂时不可用（熔断已打开，请稍后重试）", new RuntimeException("call not permitted")));
        RagProperties properties = new RagProperties();
        RagService service = newService(mock(VectorStore.class), properties).breaker(breaker).build();

        assertThat(service.query("任意问题", 3, null, null))
                .isEqualTo("知识库检索暂时不可用（熔断已打开，请稍后重试）");
    }

    @Test
    void queryConvergesUnexpectedSearchFailureToPlainText() {
        VectorStore vectorStore = mock(VectorStore.class);
        when(vectorStore.similaritySearch(any(SearchRequest.class))).thenThrow(
                new RuntimeException("检索后端不可用", new IllegalStateException("collection missing")));
        RagService service = newService(vectorStore, new RagProperties()).build();

        // 非熔断异常：返回可读提示并带最内层根因，而不是把英文堆栈透给用户
        assertThat(service.query("任意问题", 3, null, null))
                .isEqualTo("知识库检索失败，请确认向量库与 Embedding 模型可用：collection missing");
    }

    @Test
    void queryReturnsBudgetExceededAnswerWhenContextBudgetTooSmall() {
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
        RagService service = newService(vectorStore, properties).build();

        assertThat(service.query("任意问题", 3, null, null)).isEqualTo(ContextAssembler.BUDGET_EXCEEDED_ANSWER);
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
        RagService service = newService(vectorStore, properties).archive(archive).pointsPort(pointsPort).build();

        RagService.IngestResult result = service.reindexDocument(docId);

        assertThat(result.documentId()).isEqualTo(docId);
        verify(vectorStore, times(2)).add(anyList());
    }

    @Test
    void reindexDocumentResetsArchiveSignatureWhenReindexFails() {
        VectorStore vectorStore = mock(VectorStore.class);
        RagProperties properties = new RagProperties();
        DocumentArchive archive = mock(DocumentArchive.class);
        when(archive.isEnabled()).thenReturn(true);
        String docId = UUID.randomUUID().toString();
        String text = "重切失败的正文内容，足够形成分块。";
        Map<String, String> metadata = Map.of("source", "handbook");
        stubArchive(archive, new ArchivedDocument(docId, text, metadata, "old-signature", "2026-12-11T00:00:00Z"));
        // 回退路径（旧 id 不可枚举）先删后写：两次写入都失败
        doThrow(new IllegalStateException("embedding down")).when(vectorStore).add(anyList());
        RagService service = newService(vectorStore, properties).archive(archive).build();

        assertThatThrownBy(() -> service.reindexDocument(docId))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("embedding down");

        // 旧片段可能已删除：归档签名必须复位为 null，启动自动重切才会按原文重建
        verify(archive).save(docId, text, metadata, null);
        verify(archive, never()).markIndexed(eq(docId), anyString());
    }

    @Test
    void reindexDocumentKeepsOriginalFailureWhenSignatureResetFails() {
        VectorStore vectorStore = mock(VectorStore.class);
        RagProperties properties = new RagProperties();
        DocumentArchive archive = mock(DocumentArchive.class);
        when(archive.isEnabled()).thenReturn(true);
        String docId = UUID.randomUUID().toString();
        String text = "重切失败的正文内容，足够形成分块。";
        Map<String, String> metadata = Map.of("source", "handbook");
        stubArchive(archive, new ArchivedDocument(docId, text, metadata, "old-signature", "2026-12-11T00:00:00Z"));
        doThrow(new IllegalStateException("embedding down")).when(vectorStore).add(anyList());
        doThrow(new IllegalStateException("archive down")).when(archive)
                .save(docId, text, metadata, null);
        RagService service = newService(vectorStore, properties).archive(archive).build();

        // 复位签名失败只告警：原始重切异常必须继续传播，不能被归档异常覆盖
        assertThatThrownBy(() -> service.reindexDocument(docId))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("embedding down")
                .hasMessageNotContaining("archive down");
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
        RagService service = newService(vectorStore, properties).archive(archive).build();

        RagService.IngestResult result = service.reindexDocument(docId);

        assertThat(result.documentId()).isEqualTo(docId);
        // 回退路径必须严格“先删旧、再写、失败后重试写”，顺序错乱会留下新旧混合态
        var ordered = inOrder(vectorStore);
        ArgumentCaptor<Filter.Expression> filter = ArgumentCaptor.forClass(Filter.Expression.class);
        ordered.verify(vectorStore).delete(filter.capture());
        assertLeaf(filter.getValue(), Filter.ExpressionType.EQ, "doc_id", docId);
        ordered.verify(vectorStore, times(2)).add(anyList());
    }

    @Test
    void emptyChunkingResultReportsChunkingCauseInsteadOfBlankText() {
        DocumentReindexer reindexer = new DocumentReindexer(mock(VectorStore.class),
                chunkingService(new RagProperties()), new FakeDocumentPointsPort(), () -> "sig",
                new IndexActivityGuard());

        // 文本已通过 requireText：切分结果为空是切分器/配置问题，不能再报“text 不能为空”
        assertThatThrownBy(() -> reindexer.buildDocuments(UUID.randomUUID().toString(), Map.of(),
                new ChunkingService.ChunkingResult(List.of(), List.of())))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("切分结果为空")
                .hasMessageNotContaining("text 不能为空");
    }

    @Test
    void nonCanonicalUuidIsRejectedLikePointIds() {
        RagService service = newService(mock(VectorStore.class), new RagProperties()).build();

        // UUID.fromString 是宽松解析（"1-1-1-1-1" 也会成功），但 point id 只接受规范形式；
        // 入口若放行，Qdrant 宽松解析与 SQLite 字面量查询会得到不同结果
        assertThatThrownBy(() -> service.delete("1-1-1-1-1"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("规范的 UUID");
    }

    @Test
    void uppercaseUuidIsRejectedToKeepArchiveAndPointIdsConsistent() {
        RagService service = newService(mock(VectorStore.class), new RagProperties()).build();
        String uppercase = UUID.randomUUID().toString().toUpperCase(java.util.Locale.ROOT);

        // point 级工具解析 UUID 后统一为小写；文档入口若放行大写，
        // 同一实体在归档/payload 与 point id 之间会出现两个身份
        assertThatThrownBy(() -> service.delete(uppercase))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("规范的 UUID");
    }

    @Test
    void invalidParameterValidationPrecedesActivityGate() throws Exception {
        VectorStore vectorStore = mock(VectorStore.class);
        RagProperties properties = new RagProperties();
        IndexActivityGuard guard = new IndexActivityGuard();
        RagService service = newService(vectorStore, properties).guard(guard).build();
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
        RagService service = newService(vectorStore, properties).guard(guard).build();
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
        RagService service = newService(vectorStore, properties).guard(guard).build();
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
        RagService service = newService(vectorStore, properties).guard(guard).build();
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
        RagService service = newService(vectorStore, properties).guard(guard).build();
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
        RagService service = newService(vectorStore, properties).guard(guard).build();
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
        RagService service = newService(vectorStore, properties).guard(guard).build();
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
        RagService service = newService(vectorStore, properties).guard(guard).build();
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
        RagService service = newService(vectorStore, properties).guard(guard).build();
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
        RagService service = newService(vectorStore, properties).guard(guard).build();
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
        RagService service = newService(vectorStore, properties).build();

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
        RagService service = newService(vectorStore, properties).archive(archive).build();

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

    private static void assertLeaf(Filter.Expression expression,
            Filter.ExpressionType type, String key, Object value) {
        assertThat(expression.type()).isEqualTo(type);
        assertThat(expression.left()).isEqualTo(new Filter.Key(key));
        assertThat(expression.right()).isEqualTo(new Filter.Value(value));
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
