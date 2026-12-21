package com.smallrag.ragmcp.rag.edit;

import com.smallrag.ragmcp.config.RagProperties;
import com.smallrag.ragmcp.rag.IndexActivityGuard;
import com.smallrag.ragmcp.rag.RagService;
import com.smallrag.ragmcp.rag.archive.ArchivedDocument;
import com.smallrag.ragmcp.rag.archive.DocumentArchive;
import com.smallrag.ragmcp.rag.chunking.ChunkingService;
import com.smallrag.ragmcp.rag.chunking.ChunkingStrategy;
import com.smallrag.ragmcp.rag.chunking.TextChunk;
import com.smallrag.ragmcp.rag.sources.SourceSyncService;
import com.smallrag.ragmcp.rag.vectorstore.ChunkCatalog;
import com.smallrag.ragmcp.rag.vectorstore.ChunkSummary;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.ArgumentCaptor;
import org.springframework.ai.embedding.EmbeddingModel;
import tools.jackson.databind.ObjectMapper;

import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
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
        // 归档签名必须与当前签名一致才能编辑；各用例按需覆盖
        when(ragService.currentSignature()).thenReturn("v0.0.5");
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
                new ObjectMapper(), sourceSyncService, activity);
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
        verify(ragService).update(eq("doc-1"), text.capture(), eq(Map.of()));
        assertThat(text.getValue()).isEqualTo("0123456789ABCDEFGHIJXYZ");
    }

    @Test
    void editChildChunkUnderDefaultParentChildStrategy() {
        RagProperties parentChild = new RagProperties();
        parentChild.setArchiveDir(tempDir.resolve("archive").toString());
        parentChild.getChunking().setStrategy(ChunkingStrategy.PARENT_CHILD);
        ChunkingService parentChildChunking = new ChunkingService(parentChild, mock(EmbeddingModel.class));
        String text = "第一段内容足够长，用于形成父块与子块。\n\n第二段内容也足够长，用于形成另一个父块。";
        List<TextChunk> chunks = parentChildChunking.chunk(text, "doc-1").chunks();
        TextChunk child = chunks.stream()
                .filter(chunk -> "child".equals(chunk.metadata().get("chunk_type")))
                .findFirst().orElseThrow();
        // 目录 payload 比切分结果多出 doc_id（由入库层补充）
        Map<String, Object> childMetadata = new java.util.LinkedHashMap<>();
        childMetadata.putAll(child.metadata());
        childMetadata.put("doc_id", "doc-1");
        ChunkCatalog catalog = catalogOf(List.of(
                new ChunkSummary("p-child", child.text(), childMetadata)));
        ChunkEditService parentChildService = new ChunkEditService(catalog, archive, ragService,
                parentChildChunking, new ObjectMapper(), sourceSyncService, activity);
        archivedWith(text);

        parentChildService.editChunk("p-child", "替换后的子块", null);

        ArgumentCaptor<String> updated = ArgumentCaptor.forClass(String.class);
        verify(ragService).update(eq("doc-1"), updated.capture(), eq(Map.of()));
        // 默认（parent-child）策略下同样按 tuple 定位到真正的子块区间并只替换该区间
        assertThat(updated.getValue()).contains("替换后的子块").doesNotContain(child.text());
    }

    @Test
    void editReceiptCarriesCurrentSignature() {
        archivedWith("0123456789ABCDEFGHIJKLMNOP", "sig-current");
        when(ragService.currentSignature()).thenReturn("sig-current");

        String json = service.editChunk("p-2", "XYZ", null);

        // 签名只从 RagService 单一入口读取，不在编辑服务里自行计算
        assertThat(json).contains("\"chunkingSignature\":\"sig-current\"");
    }

    @Test
    void editRejectsArchiveWrittenUnderAnotherSignature() {
        archivedWith("0123456789ABCDEFGHIJKLMNOP", "old-signature");

        assertThatThrownBy(() -> service.editChunk("p-2", "XYZ", null))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("签名")
                .hasMessageContaining("rag_update");

        // 定位/写回都不得发生：旧签名下的重切结果与 pointId 不对应
        verify(ragService, never()).update(anyString(), anyString(), any());
    }

    @Test
    void editRejectsArchiveWithMissingSignature() {
        archivedWith("0123456789ABCDEFGHIJKLMNOP", null);

        assertThatThrownBy(() -> service.editChunk("p-2", "XYZ", null))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("签名");
    }

    @Test
    void editPropagatesUpdateFailure() {
        archivedWith("0123456789ABCDEFGHIJKLMNOP");
        when(ragService.update(anyString(), anyString(), any()))
                .thenThrow(new IllegalStateException("embedding down"));

        assertThatThrownBy(() -> service.editChunk("p-2", "XYZ", null))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("embedding down");

        verify(ragService).update(eq("doc-1"), anyString(), any());
        verify(ragService, never()).delete(anyString());
    }

    @Test
    void whitespaceOnlyReplacementDoesNotDeleteWholeDocument() {
        archivedWith("KLMNOP");

        service.editChunk("p-2", " ", null);

        // 只有显式删空（replacement 为空）才整篇删除；替换成空白走普通重切
        verify(ragService, never()).delete(anyString());
        verify(sourceSyncService, never()).removeFromState(anyString());
        verify(ragService).update(eq("doc-1"), eq(" "), anyMap());
    }

    @Test
    void deleteChunkRemovesSecondChunk() {
        archivedWith("0123456789ABCDEFGHIJKLMNOP");

        String json = service.deleteChunk("p-2", true, "KLMNOP");

        assertThat(json).contains("\"documentId\":\"doc-1\"")
                .contains("deleted");
        ArgumentCaptor<String> text = ArgumentCaptor.forClass(String.class);
        verify(ragService).update(eq("doc-1"), text.capture(), anyMap());
        assertThat(text.getValue()).isEqualTo("0123456789ABCDEFGHIJ");
    }

    @Test
    void deleteChunkRequiresConfirmTrue() {
        assertThatThrownBy(() -> service.deleteChunk("p-2", false, null))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("confirm=true");
    }

    @Test
    void editChunkSkipsUnlocatablePrecedingChunkWhenTargetIsUnique() {
        // F-5-6：前置块为纯空白块（findSpan 按定义无法定位）时不应中止编辑；
        // 目标块已由 locate 唯一命中，须用最后有效游标继续定位并只替换目标区间
        ChunkingService stubChunking = mock(ChunkingService.class);
        when(stubChunking.chunk(anyString(), anyString())).thenReturn(
                new ChunkingService.ChunkingResult(List.of(
                        new TextChunk("   ", Map.of("chunk_type", "chunk", "chunk_index", 0)),
                        new TextChunk("TARGET", Map.of("chunk_type", "chunk", "chunk_index", 1))),
                        List.of()));
        ChunkCatalog catalog = catalogOf(List.of(new ChunkSummary("p-target", "TARGET", Map.of(
                "doc_id", "doc-1",
                "chunk_type", "chunk",
                "chunk_index", 1,
                "chunk_count", 2))));
        ChunkEditService editing = new ChunkEditService(catalog, archive, ragService, stubChunking,
                new ObjectMapper(), sourceSyncService, activity);
        archivedWith("前文 TARGET 后文");

        editing.editChunk("p-target", "NEW", null);

        ArgumentCaptor<String> text = ArgumentCaptor.forClass(String.class);
        verify(ragService).update(eq("doc-1"), text.capture(), eq(Map.of()));
        assertThat(text.getValue()).isEqualTo("前文 NEW 后文");
    }

    @Test
    void deleteChunkOfLastChunkDeletesWholeDocumentAndClearsState() {
        archivedWith("KLMNOP");

        String json = service.deleteChunk("p-2", true, "KLMNOP");

        // 删空最后一个片段：与 rag_delete 一致整篇删除并清理导入墓碑
        assertThat(json).contains("\"documentId\":\"doc-1\"");
        verify(ragService).delete("doc-1");
        verify(sourceSyncService).removeFromState("doc-1");
        verify(ragService, never()).update(anyString(), anyString(), anyMap());
    }

    @Test
    void stripHeadingPrefixRemovesOnlyTheHeadingLine() {
        assertThat(ChunkEditService.stripHeadingPrefix("指南 > 安装\n正文", "指南 > 安装"))
                .isEqualTo("正文");
        // heading 只是开头的一部分：不是完整前缀时原样保留
        assertThat(ChunkEditService.stripHeadingPrefix("指南 > 安装\n正文", "指南"))
                .isEqualTo("指南 > 安装\n正文");
        assertThat(ChunkEditService.stripHeadingPrefix("正文", null)).isEqualTo("正文");
        assertThat(ChunkEditService.stripHeadingPrefix(null, "指南")).isEmpty();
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
                chunkingService, new ObjectMapper(), sourceSyncService, activity);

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
                List.of()));
        ChunkCatalog catalog = catalogOf(List.of(new ChunkSummary("p-1", "ab cd", Map.of(
                "doc_id", "doc-1", "chunk_type", "chunk"))));
        ChunkEditService editService = new ChunkEditService(catalog, archive, ragService, normalized,
                new ObjectMapper(), sourceSyncService, activity);
        when(archive.find("doc-1")).thenReturn(Optional.of(
                new ArchivedDocument("doc-1", "ab   cd", Map.of(), "v0.0.5", null)));
        when(ragService.update(anyString(), anyString(), any()))
                .thenReturn(new RagService.IngestResult("doc-1", 1, 0));

        editService.editChunk("p-1", "XY", null);

        ArgumentCaptor<String> text = ArgumentCaptor.forClass(String.class);
        verify(ragService).update(eq("doc-1"), text.capture(), anyMap());
        // 重切结果折叠了空白（"ab cd"），原文是 "ab   cd"：正则回退定位并整体替换
        assertThat(text.getValue()).isEqualTo("XY");
    }

    @Test
    void editRejectsAmbiguousChunkLocation() {
        properties.setChunkSize(5);
        ChunkingService five = new ChunkingService(properties, mock(EmbeddingModel.class));
        String twenty = "A".repeat(20);
        ChunkCatalog catalog = catalogOf(List.of(new ChunkSummary("p-1", twenty, Map.of(
                "doc_id", "doc-1", "chunk_type", "chunk"))));
        ChunkEditService editService = new ChunkEditService(catalog, archive, ragService, five,
                new ObjectMapper(), sourceSyncService, activity);
        // 40 个 A、chunkSize=5（20 个拉丁字符）→ 重切出两个完全相同的 20-A 片段
        when(archive.find("doc-1")).thenReturn(Optional.of(
                new ArchivedDocument("doc-1", twenty + twenty, Map.of(), "v0.0.5", null)));

        // 真正的歧义：两处相同片段，拒绝编辑而不是猜一个
        assertThatThrownBy(() -> editService.editChunk("p-1", "X", null))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("无法定位");
        // 只读取签名做预检，不得发生任何写回
        verify(ragService, never()).update(anyString(), anyString(), any());
    }

    @Test
    void editRejectsOverlapFallbackFullyInsidePreviousChunk() {
        ChunkingService repeated = mock(ChunkingService.class);
        when(repeated.chunk("head dup tail", "doc-1")).thenReturn(new ChunkingService.ChunkingResult(
                List.of(new TextChunk("head dup", Map.of("chunk_type", "chunk")),
                        new TextChunk("dup", Map.of("chunk_type", "chunk"))),
                List.of()));
        ChunkCatalog catalog = catalogOf(List.of(
                new ChunkSummary("p-1", "head dup", Map.of(
                        "doc_id", "doc-1", "chunk_type", "chunk", "chunk_index", 0)),
                new ChunkSummary("p-2", "dup", Map.of(
                        "doc_id", "doc-1", "chunk_type", "chunk", "chunk_index", 1))));
        ChunkEditService editService = new ChunkEditService(catalog, archive, ragService, repeated,
                new ObjectMapper(), sourceSyncService, activity);
        when(archive.find("doc-1")).thenReturn(Optional.of(
                new ArchivedDocument("doc-1", "head dup tail", Map.of(), "v0.0.5", null)));

        // 第二片段正文是重复文本，且只出现在上一片段内部：
        // 重叠回退命中上一片段内部时必须拒绝，而不是改错归档区间
        assertThatThrownBy(() -> editService.editChunk("p-2", "X", null))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("定位 chunk 失败");
        // 只读取签名做预检，不得发生任何写回
        verify(ragService, never()).update(anyString(), anyString(), any());
    }

    @Test
    void editAcceptsOverlapFallbackThatExtendsPastPreviousChunk() {
        ChunkingService overlapping = mock(ChunkingService.class);
        when(overlapping.chunk("ab cd ef gh", "doc-1")).thenReturn(new ChunkingService.ChunkingResult(
                List.of(new TextChunk("ab cd", Map.of("chunk_type", "chunk")),
                        new TextChunk("cd ef", Map.of("chunk_type", "chunk"))),
                List.of()));
        ChunkCatalog catalog = catalogOf(List.of(
                new ChunkSummary("p-1", "ab cd", Map.of("doc_id", "doc-1", "chunk_type", "chunk")),
                new ChunkSummary("p-2", "cd ef", Map.of("doc_id", "doc-1", "chunk_type", "chunk"))));
        ChunkEditService editService = new ChunkEditService(catalog, archive, ragService, overlapping,
                new ObjectMapper(), sourceSyncService, activity);
        when(archive.find("doc-1")).thenReturn(Optional.of(
                new ArchivedDocument("doc-1", "ab cd ef gh", Map.of(), "v0.0.5", null)));
        when(ragService.update(anyString(), anyString(), any()))
                .thenReturn(new RagService.IngestResult("doc-1", 1, 0));

        // 重叠回退命中跨越上一片段边界的文本：是合法的重叠区定位
        editService.editChunk("p-2", "XY", null);

        verify(ragService).update("doc-1", "ab XY gh", Map.of());
    }

    @Test
    void editPrefersLaterOccurrenceOverEarlierDuplicate() {
        ChunkingService repeated = mock(ChunkingService.class);
        when(repeated.chunk("head dup mid dup", "doc-1")).thenReturn(new ChunkingService.ChunkingResult(
                List.of(new TextChunk("head dup", Map.of("chunk_type", "chunk")),
                        new TextChunk("dup", Map.of("chunk_type", "chunk"))),
                List.of()));
        ChunkCatalog catalog = catalogOf(List.of(
                new ChunkSummary("p-1", "head dup", Map.of("doc_id", "doc-1", "chunk_type", "chunk")),
                new ChunkSummary("p-2", "dup", Map.of("doc_id", "doc-1", "chunk_type", "chunk"))));
        ChunkEditService editService = new ChunkEditService(catalog, archive, ragService, repeated,
                new ObjectMapper(), sourceSyncService, activity);
        when(archive.find("doc-1")).thenReturn(Optional.of(
                new ArchivedDocument("doc-1", "head dup mid dup", Map.of(), "v0.0.5", null)));
        when(ragService.update(anyString(), anyString(), any()))
                .thenReturn(new RagService.IngestResult("doc-1", 1, 0));

        // 重复文本：游标必须落在上一片段之后的第二处，而不是上一片段内部
        editService.editChunk("p-2", "X", null);

        verify(ragService).update("doc-1", "head dup mid X", Map.of());
    }

    @Test
    void whitespaceOnlyRechunkedChunkIsNotLocated() {
        ChunkingService whitespace = mock(ChunkingService.class);
        when(whitespace.chunk("abc", "doc-1")).thenReturn(new ChunkingService.ChunkingResult(
                List.of(new TextChunk("   ", Map.of("chunk_type", "chunk"))), List.of()));
        ChunkCatalog catalog = catalogOf(List.of(new ChunkSummary("p-1", "   ", Map.of(
                "doc_id", "doc-1", "chunk_type", "chunk"))));
        ChunkEditService editService = new ChunkEditService(catalog, archive, ragService, whitespace,
                new ObjectMapper(), sourceSyncService, activity);
        when(archive.find("doc-1")).thenReturn(Optional.of(
                new ArchivedDocument("doc-1", "abc", Map.of(), "v0.0.5", null)));
        when(ragService.update(anyString(), anyString(), any()))
                .thenReturn(new RagService.IngestResult("doc-1", 1, 0));

        // 纯空白 needle 不是可定位的片段：不得以零宽 span 静默插入
        assertThatThrownBy(() -> editService.editChunk("p-1", "X", null))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("定位 chunk 失败");
        // 只读取签名做预检，不得发生任何写回
        verify(ragService, never()).update(anyString(), anyString(), any());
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
            // editChunk 从不调用 reindex：必须断言整个 RagService 无交互，否则该用例恒真
            verifyNoInteractions(ragService);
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
            verify(ragService).update("doc-1", "0123456789ABCDEFGHIJXYZ", Map.of());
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
        archivedWith(text, "v0.0.5");
    }

    private void archivedWith(String text, String signature) {
        when(archive.find("doc-1")).thenReturn(Optional.of(
                new ArchivedDocument("doc-1", text, Map.of(), signature, null)));
        when(ragService.update(anyString(), anyString(), any()))
                .thenReturn(new RagService.IngestResult("doc-1", 2, 1));
    }
}
