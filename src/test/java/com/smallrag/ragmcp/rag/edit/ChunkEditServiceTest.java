package com.smallrag.ragmcp.rag.edit;

import com.smallrag.ragmcp.config.QdrantProperties;
import com.smallrag.ragmcp.config.RagProperties;
import com.smallrag.ragmcp.rag.IndexActivityGuard;
import com.smallrag.ragmcp.rag.RagService;
import com.smallrag.ragmcp.rag.archive.ArchivedDocument;
import com.smallrag.ragmcp.rag.archive.DocumentArchive;
import com.smallrag.ragmcp.rag.chunking.ChunkingService;
import com.smallrag.ragmcp.rag.chunking.ChunkingSignature;
import com.smallrag.ragmcp.rag.chunking.ChunkingStrategy;
import com.smallrag.ragmcp.rag.chunking.TextChunk;
import com.smallrag.ragmcp.rag.sources.SourceSyncService;
import com.smallrag.ragmcp.rag.vectorstore.ChunkCatalog;
import com.smallrag.ragmcp.rag.vectorstore.ChunkSummary;
import com.smallrag.ragmcp.rag.vectorstore.IndexNamespaces;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.ArgumentCaptor;
import org.mockito.InOrder;
import org.springframework.ai.embedding.EmbeddingModel;
import tools.jackson.databind.ObjectMapper;

import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/**
 * {@link ChunkEditService} 的单元测试：pointId 读取、expectedText 校验、编辑与删除回写。
 *
 * @author zjk
 */
class ChunkEditServiceTest {

    @TempDir
    Path tempDir;

    private RagProperties properties;
    private ChunkingService chunkingService;
    private DocumentArchive archive;
    private RagService ragService;
    private SourceSyncService sourceSyncService;
    private IndexActivityGuard activity;
    private ChunkEditService service;

    @BeforeEach
    void setUp() {
        properties = new RagProperties();
        properties.setArchiveDir(tempDir.resolve("archive").toString());
        properties.getChunking().setStrategy(ChunkingStrategy.FIXED);
        properties.setChunkSize(5);
        properties.setChunkOverlap(0);
        chunkingService = new ChunkingService(properties, mock(EmbeddingModel.class));
        archive = mock(DocumentArchive.class);
        ragService = mock(RagService.class);
        sourceSyncService = mock(SourceSyncService.class);
        activity = new IndexActivityGuard();
        ChunkCatalog catalog = catalogOf(List.of(
                new ChunkSummary("p-1", "0123456789ABCDEFGHIJ", Map.of(
                        "doc_id", "doc-1",
                        "chunk_type", "chunk",
                        "chunk_index", 0,
                        "chunk_count", 2)),
                new ChunkSummary("p-2", "KLMNOP", Map.of(
                        "doc_id", "doc-1",
                        "chunk_type", "chunk",
                        "chunk_index", 1,
                        "chunk_count", 2))));
        service = new ChunkEditService(catalog, archive, ragService, chunkingService,
                properties, new QdrantProperties(), new ObjectMapper(), sourceSyncService, activity);
    }

    @Test
    void getChunkReturnsJson() {
        String json = service.getChunk("p-2");

        assertThat(json).contains("\"pointId\":\"p-2\"")
                .contains("\"docId\":\"doc-1\"")
                .contains("KLMNOP");
    }

    @Test
    void editChunkRejectsMismatchedExpectedText() {
        assertThatThrownBy(() -> service.editChunk("p-2", "NEW", "WRONG"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("expectedText");
    }

    @Test
    void editChunkReplacesSecondChunkAndReindexes() {
        archivedWith("0123456789ABCDEFGHIJKLMNOP");

        String json = service.editChunk("p-2", "XYZ", null);

        assertThat(json).contains("\"documentId\":\"doc-1\"")
                .contains("\"chunkCount\":2");
        ArgumentCaptor<String> text = ArgumentCaptor.forClass(String.class);
        verify(archive).save(anyString(), text.capture(), anyMap(), any());
        assertThat(text.getValue()).isEqualTo("0123456789ABCDEFGHIJXYZ");
        verify(ragService).reindex("doc-1", "0123456789ABCDEFGHIJXYZ", Map.of());
    }

    @Test
    void editWritesCurrentChunkSignatureToArchive() {
        archivedWith("0123456789ABCDEFGHIJKLMNOP");

        service.editChunk("p-2", "XYZ", null);

        String expected = ChunkingSignature.of(properties,
                IndexNamespaces.of(properties, new QdrantProperties()));
        // 先以 null 签名保存原文（失败时启动自愈可重切），重切成功后才标记当前签名
        InOrder inOrder = inOrder(archive, ragService);
        inOrder.verify(archive).save(eq("doc-1"), anyString(), anyMap(), isNull());
        inOrder.verify(ragService).reindex(eq("doc-1"), anyString(), anyMap());
        inOrder.verify(archive).markIndexed("doc-1", expected);
    }

    @Test
    void editLeavesSignaturePendingWhenReindexFails() {
        archivedWith("0123456789ABCDEFGHIJKLMNOP");
        when(ragService.reindex(anyString(), anyString(), any()))
                .thenThrow(new IllegalStateException("embedding down"));

        assertThatThrownBy(() -> service.editChunk("p-2", "XYZ", null))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("embedding down");

        verify(archive).save(anyString(), anyString(), anyMap(), isNull());
        verify(archive, never()).markIndexed(anyString(), anyString());
    }

    @Test
    void deleteChunkRemovesSecondChunk() {
        archivedWith("0123456789ABCDEFGHIJKLMNOP");

        String json = service.deleteChunk("p-2", true, "KLMNOP");

        assertThat(json).contains("\"documentId\":\"doc-1\"")
                .contains("deleted");
        ArgumentCaptor<String> text = ArgumentCaptor.forClass(String.class);
        verify(archive).save(anyString(), text.capture(), anyMap(), any());
        assertThat(text.getValue()).isEqualTo("0123456789ABCDEFGHIJ");
    }

    @Test
    void deleteChunkRequiresConfirmTrue() {
        assertThatThrownBy(() -> service.deleteChunk("p-2", false, null))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("confirm=true");
    }

    @Test
    void unknownPointIdIsRejected() {
        assertThatThrownBy(() -> service.getChunk("no-such-point"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("chunk 不存在");
    }

    @Test
    void editParentChunkIsRejectedWithClearMessage() {
        ChunkCatalog parentCatalog = catalogOf(List.of(
                new ChunkSummary("pp-1", "父块正文", Map.of(
                        "doc_id", "doc-1",
                        "chunk_type", "parent",
                        "parent_id", "doc-1#p0",
                        "parent_index", 0))));
        ChunkEditService parentService = new ChunkEditService(parentCatalog, archive, ragService,
                chunkingService, properties, new QdrantProperties(), new ObjectMapper(), sourceSyncService, activity);

        assertThatThrownBy(() -> parentService.editChunk("pp-1", "改写", null))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("父块");
    }

    @Test
    void editToEmptyDeletesWholeDocumentAndLeavesTombstone() {
        archivedWith("KLMNOP");

        String json = service.editChunk("p-2", "", null);

        assertThat(json).contains("\"documentId\":\"doc-1\"");
        verify(ragService).delete("doc-1");
        verify(sourceSyncService).removeFromState("doc-1");
    }

    @Test
    void editFallsBackToWhitespaceNormalizedSpan() {
        ChunkingService normalized = mock(ChunkingService.class);
        when(normalized.chunk("ab   cd", "doc-1")).thenReturn(new ChunkingService.ChunkingResult(
                List.of(new TextChunk("ab cd", Map.of("chunk_type", "chunk"))),
                List.of(), 0));
        ChunkCatalog catalog = catalogOf(List.of(new ChunkSummary("p-1", "ab cd", Map.of(
                "doc_id", "doc-1", "chunk_type", "chunk"))));
        ChunkEditService editService = new ChunkEditService(catalog, archive, ragService, normalized,
                properties, new QdrantProperties(), new ObjectMapper(), sourceSyncService, activity);
        when(archive.find("doc-1")).thenReturn(Optional.of(
                new ArchivedDocument("doc-1", "ab   cd", Map.of(), "v0.0.5", null)));
        when(ragService.reindex(anyString(), anyString(), any()))
                .thenReturn(new RagService.IngestResult("doc-1", 1, 0));

        editService.editChunk("p-1", "XY", null);

        ArgumentCaptor<String> text = ArgumentCaptor.forClass(String.class);
        verify(archive).save(anyString(), text.capture(), anyMap(), any());
        // 重切结果折叠了空白（"ab cd"），原文是 "ab   cd"：正则回退定位并整体替换
        assertThat(text.getValue()).isEqualTo("XY");
    }

    @Test
    void editRejectsAmbiguousChunkLocation() {
        properties.setChunkSize(5);
        ChunkingService five = new ChunkingService(properties, mock(EmbeddingModel.class));
        ChunkCatalog catalog = catalogOf(List.of(new ChunkSummary("p-1", "AAAAA", Map.of(
                "doc_id", "doc-1", "chunk_type", "chunk"))));
        ChunkEditService editService = new ChunkEditService(catalog, archive, ragService, five,
                properties, new QdrantProperties(), new ObjectMapper(), sourceSyncService, activity);
        when(archive.find("doc-1")).thenReturn(Optional.of(
                new ArchivedDocument("doc-1", "AAAAAAAAAA", Map.of(), "v0.0.5", null)));

        // 重切结果里有两处相同片段：拒绝编辑而不是猜一个
        assertThatThrownBy(() -> editService.editChunk("p-1", "X", null))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("无法定位");
        verifyNoInteractions(ragService);
    }

    @Test
    void validationPrecedesActivityGateForChunkEdits() throws Exception {
        IndexActivityGuard.Lease lease = acquireOnAnotherThread(IndexActivityGuard.reindex("task-1"));
        try {
            assertThatThrownBy(() -> service.editChunk("p-2", null, null))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("newText 不能为空");
            assertThatThrownBy(() -> service.deleteChunk("p-2", false, null))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("confirm=true");
            verifyNoInteractions(archive);
            verifyNoInteractions(ragService);
        } finally {
            activity.release(lease);
        }
    }

    @Test
    void editChunkRejectedWhileAnotherThreadHoldsActivityLease() throws Exception {
        IndexActivityGuard.Lease lease = acquireOnAnotherThread(IndexActivityGuard.reindex("task-1"));
        try {
            assertThatThrownBy(() -> service.editChunk("p-2", "NEW", null))
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining("索引活动进行中");
            verifyNoInteractions(archive);
            verify(ragService, org.mockito.Mockito.never())
                    .reindex(anyString(), anyString(), any());
        } finally {
            activity.release(lease);
        }
    }

    @Test
    void editChunkAllowedWhenCurrentThreadHoldsActivityLease() {
        archivedWith("0123456789ABCDEFGHIJKLMNOP");
        IndexActivityGuard.Lease lease =
                activity.tryAcquire(IndexActivityGuard.reindex("task-1")).orElseThrow();
        try {
            String json = service.editChunk("p-2", "XYZ", null);

            assertThat(json).contains("\"documentId\":\"doc-1\"");
            // 嵌套调用复用外层租约，不得被内层释放
            assertThat(activity.isHeldByCurrentThread()).isTrue();
            verify(ragService).reindex("doc-1", "0123456789ABCDEFGHIJXYZ", Map.of());
        } finally {
            activity.release(lease);
        }
    }

    private IndexActivityGuard.Lease acquireOnAnotherThread(String label) throws Exception {
        java.util.concurrent.ExecutorService executor =
                java.util.concurrent.Executors.newSingleThreadExecutor();
        try {
            return executor.submit(() -> activity.tryAcquire(label).orElseThrow())
                    .get(5, java.util.concurrent.TimeUnit.SECONDS);
        } finally {
            executor.shutdownNow();
        }
    }

    private static ChunkCatalog catalogOf(List<ChunkSummary> chunks) {
        return new ChunkCatalog() {
            @Override
            public List<ChunkSummary> listChunks(String docId) {
                return chunks;
            }

            @Override
            public Optional<ChunkSummary> findByPointId(String pointId) {
                return chunks.stream().filter(chunk -> chunk.pointId().equals(pointId)).findFirst();
            }

            @Override
            public List<ChunkSummary> findByParentId(String parentId) {
                return List.of();
            }

            @Override
            public List<ChunkSummary> findByHeadingPath(String docId, String headingPath) {
                return List.of();
            }
        };
    }

    private void archivedWith(String text) {
        when(archive.find("doc-1")).thenReturn(Optional.of(
                new ArchivedDocument("doc-1", text, Map.of(), "v0.0.5", null)));
        when(ragService.reindex(anyString(), anyString(), any()))
                .thenReturn(new RagService.IngestResult("doc-1", 2, 1));
    }
}
