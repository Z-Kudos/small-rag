package com.smallrag.ragmcp.rag.metadata;

import com.smallrag.ragmcp.rag.IndexActivityGuard;
import com.smallrag.ragmcp.rag.RagService;
import com.smallrag.ragmcp.rag.archive.ArchivedDocument;
import com.smallrag.ragmcp.rag.archive.ArchivedDocumentSummary;
import com.smallrag.ragmcp.rag.archive.DocumentArchive;
import com.smallrag.ragmcp.rag.vectorstore.ChunkCatalog;
import com.smallrag.ragmcp.rag.vectorstore.ChunkSummary;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class TagServiceTest {

    private RagService ragService;
    private DocumentArchive archive;
    private ChunkCatalog chunkCatalog;
    private IndexActivityGuard guard;
    private TagService service;

    @BeforeEach
    void setUp() {
        ragService = mock(RagService.class);
        archive = mock(DocumentArchive.class);
        chunkCatalog = mock(ChunkCatalog.class);
        guard = new IndexActivityGuard();
        service = new TagService(ragService, archive, chunkCatalog, guard);
        when(ragService.update(anyString(), anyString(), any()))
                .thenReturn(new RagService.IngestResult("doc-1", 3, 1));
    }

    @Test
    void setTagsMergesExistingMetadataAndReindexes() {
        when(archive.find("doc-1")).thenReturn(Optional.of(new ArchivedDocument(
                "doc-1", "原文", Map.of("source", "manual", "tags", "旧标签"), null, null)));

        service.setTags("doc-1", "架构,部署", "运维");

        @SuppressWarnings("unchecked")
        ArgumentCaptor<Map<String, String>> metadata = ArgumentCaptor.forClass(Map.class);
        verify(ragService).update(anyString(), anyString(), metadata.capture());
        assertThat(metadata.getValue())
                .containsEntry("source", "manual")
                .containsEntry("tags", "架构,部署")
                .containsEntry("category", "运维");
    }

    @Test
    void emptyTagsAndCategoryClearThem() {
        when(archive.find("doc-1")).thenReturn(Optional.of(new ArchivedDocument(
                "doc-1", "原文", Map.of("tags", "旧标签", "category", "旧分类"), null, null)));

        service.setTags("doc-1", "", "");

        @SuppressWarnings("unchecked")
        ArgumentCaptor<Map<String, String>> metadata = ArgumentCaptor.forClass(Map.class);
        verify(ragService).update(anyString(), anyString(), metadata.capture());
        assertThat(metadata.getValue()).doesNotContainKey("tags");
        assertThat(metadata.getValue()).doesNotContainKey("category");
    }

    @Test
    void categoryIsStoredCanonicalLowercase() {
        when(archive.find("doc-1")).thenReturn(Optional.of(new ArchivedDocument(
                "doc-1", "原文", Map.of(), null, null)));

        service.setTags("doc-1", null, "  Ops  ");

        @SuppressWarnings("unchecked")
        ArgumentCaptor<Map<String, String>> metadata = ArgumentCaptor.forClass(Map.class);
        verify(ragService).update(anyString(), anyString(), metadata.capture());
        // 归档与检索 payload / 统计使用同一规范形态
        assertThat(metadata.getValue()).containsEntry("category", "ops");
    }

    @Test
    void categoryCaseOnlyChangeDoesNotTriggerReindex() {
        when(archive.find("doc-1")).thenReturn(Optional.of(new ArchivedDocument(
                "doc-1", "原文", Map.of("category", "ops"), null, null)));
        when(chunkCatalog.listChunks("doc-1")).thenReturn(List.of(
                new ChunkSummary("c1", "子块", Map.of("chunk_type", "child"))));

        RagService.IngestResult result = service.setTags("doc-1", null, "OPS");

        // 归档已是规范形态：大小写不同的同义调用不得触发整篇重切
        verify(ragService, never()).update(anyString(), anyString(), any());
        assertThat(result.chunkCount()).isEqualTo(1);
    }

    @Test
    void unchangedTagsDoNotTriggerReindex() {
        when(archive.find("doc-1")).thenReturn(Optional.of(new ArchivedDocument(
                "doc-1", "原文", Map.of("tags", "rag", "category", "ops"), null, null)));
        when(chunkCatalog.listChunks("doc-1")).thenReturn(List.of(
                new ChunkSummary("c1", "子块", Map.of("chunk_type", "child")),
                new ChunkSummary("p1", "父块", Map.of("chunk_type", "parent"))));

        RagService.IngestResult result = service.setTags("doc-1", "rag", "ops");

        verify(ragService, never()).update(anyString(), anyString(), any());
        assertThat(result.chunkCount()).isEqualTo(1);
        assertThat(result.parentCount()).isEqualTo(1);
    }

    @Test
    void tagFormattingOnlyChangeDoesNotTriggerReindex() {
        when(archive.find("doc-1")).thenReturn(Optional.of(new ArchivedDocument(
                "doc-1", "原文", Map.of("tags", "A, B"), null, null)));

        // 同一集合的不同字符串形态（空格差异）不得触发归档重写与全量 Embedding
        service.setTags("doc-1", "A,B", null);

        verify(ragService, never()).update(anyString(), anyString(), any());
    }

    @Test
    void noOpSetTagsDoesNotReindexWhenCatalogFails() {
        when(archive.find("doc-1")).thenReturn(Optional.of(new ArchivedDocument(
                "doc-1", "原文", Map.of("tags", "A"), null, null)));
        when(chunkCatalog.listChunks("doc-1")).thenThrow(new IllegalStateException("catalog down"));

        RagService.IngestResult result = service.setTags("doc-1", null, null);

        // 没有任何字段变化：统计失败只能降级为 0 计数，不能升级成整篇重切
        verify(ragService, never()).update(anyString(), anyString(), any());
        assertThat(result.chunkCount()).isZero();
        assertThat(result.parentCount()).isZero();
    }

    @Test
    void setTagsHoldsWriteLeaseForTheWholeReadModifyWrite() {
        when(archive.find("doc-1")).thenReturn(Optional.of(new ArchivedDocument(
                "doc-1", "原文", Map.of(), null, null)));
        when(ragService.update(anyString(), anyString(), any())).thenAnswer(invocation -> {
            assertThat(guard.isHeldByCurrentThread()).isTrue();
            assertThat(guard.owner()).contains("service-write:set-tags");
            return new RagService.IngestResult("doc-1", 1, 0);
        });

        service.setTags("doc-1", "A", null);

        assertThat(guard.owner()).isEmpty();
        assertThat(guard.isHeldByCurrentThread()).isFalse();
    }

    @Test
    void setTagsReleasesWriteLeaseWhenArchivedDocumentIsMissing() {
        when(archive.find("missing")).thenReturn(Optional.empty());

        assertThatThrownBy(() -> service.setTags("missing", "A", null))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("归档文档不存在");

        assertThat(guard.owner()).isEmpty();
        assertThat(guard.isHeldByCurrentThread()).isFalse();
    }

    @Test
    void concurrentSetTagsDoNotLoseMetadataUpdates() throws Exception {
        AtomicReference<Map<String, String>> stored = new AtomicReference<>(Map.of());
        when(archive.find("doc-1")).thenAnswer(invocation -> Optional.of(
                new ArchivedDocument("doc-1", "原文", stored.get(), null, null)));
        CountDownLatch firstUpdateEntered = new CountDownLatch(1);
        CountDownLatch releaseFirstUpdate = new CountDownLatch(1);
        when(ragService.update(anyString(), anyString(), any())).thenAnswer(invocation -> {
            @SuppressWarnings("unchecked")
            Map<String, String> metadata = invocation.getArgument(2);
            if ("A".equals(metadata.get("tags"))) {
                firstUpdateEntered.countDown();
                assertThat(releaseFirstUpdate.await(5, TimeUnit.SECONDS)).isTrue();
            }
            stored.set(new LinkedHashMap<>(metadata));
            return new RagService.IngestResult("doc-1", 1, 0);
        });

        ExecutorService executor = Executors.newSingleThreadExecutor();
        try {
            Future<?> first = executor.submit(() -> service.setTags("doc-1", "A", null));
            assertThat(firstUpdateEntered.await(5, TimeUnit.SECONDS)).isTrue();

            // 租约被第一个请求持有：第二个请求必须快速失败，而不是用旧快照覆盖
            assertThatThrownBy(() -> service.setTags("doc-1", null, "ops"))
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining("索引活动进行中");

            releaseFirstUpdate.countDown();
            first.get(5, TimeUnit.SECONDS);
        } finally {
            releaseFirstUpdate.countDown();
            executor.shutdownNow();
        }

        // 租约释放后串行重试：基于第一次写入后的最新归档合并，而不是丢失先写者
        service.setTags("doc-1", null, "ops");
        assertThat(stored.get())
                .as("并发写入必须串行合并，而不是后写者覆盖先写者")
                .containsEntry("tags", "A")
                .containsEntry("category", "ops");
    }

    @Test
    void chunkStatsFailureFallsBackToFullReindex() {
        when(archive.find("doc-1")).thenReturn(Optional.of(new ArchivedDocument(
                "doc-1", "原文", Map.of(), null, null)));
        when(chunkCatalog.listChunks("doc-1")).thenThrow(new IllegalStateException("catalog down"));

        RagService.IngestResult result = service.setTags("doc-1", "A", null);

        // 统计失败不能阻止一次合法更新：退回整篇重切并返回其结果
        verify(ragService).update(eq("doc-1"), eq("原文"), any());
        assertThat(result.chunkCount()).isEqualTo(3);
    }

    @Test
    void listTagsOrdersTagsAndCategoriesTheSameWay() {
        when(archive.listSummaries()).thenReturn(List.of(
                new ArchivedDocumentSummary("a", Map.of("tags", "rare", "category", "zeta"),
                        null, null, 1),
                new ArchivedDocumentSummary("b", Map.of("tags", "common", "category", "zeta"),
                        null, null, 1),
                new ArchivedDocumentSummary("c", Map.of("tags", "common", "category", "alpha"),
                        null, null, 1)));

        Map<String, Object> result = service.listTags();

        // 两个列表同一口径：使用量降序，其次名称升序
        assertThat(names(result.get("tags"))).containsExactly("common", "rare");
        assertThat(names(result.get("categories"))).containsExactly("zeta", "alpha");
    }

    @SuppressWarnings("unchecked")
    private static List<String> names(Object items) {
        return ((List<Map<String, Object>>) items).stream()
                .map(item -> String.valueOf(item.get("name")))
                .toList();
    }

    @Test
    void listTagsCountsTagsAndCategoriesFromSummaries() {
        when(archive.listSummaries()).thenReturn(List.of(
                new ArchivedDocumentSummary("a", Map.of("tags", "rag,检索", "category", "技术"), null, null, 1),
                new ArchivedDocumentSummary("b", Map.of("frontmatter_tags", "rag", "category", "技术"), null, null, 1),
                new ArchivedDocumentSummary("c", Map.of(), null, null, 1)));

        Map<String, Object> result = service.listTags();

        @SuppressWarnings("unchecked")
        List<Map<String, Object>> tags = (List<Map<String, Object>>) result.get("tags");
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> categories = (List<Map<String, Object>>) result.get("categories");
        assertThat(tags).anySatisfy(item -> {
            assertThat(item.get("name")).isEqualTo("rag");
            assertThat(item.get("count")).isEqualTo(2);
        });
        assertThat(categories).containsExactly(Map.of("name", "技术", "count", 2));
    }
}
