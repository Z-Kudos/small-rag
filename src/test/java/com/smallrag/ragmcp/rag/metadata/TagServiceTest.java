package com.smallrag.ragmcp.rag.metadata;

import com.smallrag.ragmcp.rag.RagService;
import com.smallrag.ragmcp.rag.archive.ArchivedDocument;
import com.smallrag.ragmcp.rag.archive.ArchivedDocumentSummary;
import com.smallrag.ragmcp.rag.archive.DocumentArchive;
import com.smallrag.ragmcp.rag.vectorstore.ChunkCatalog;
import com.smallrag.ragmcp.rag.vectorstore.ChunkSummary;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class TagServiceTest {

    private RagService ragService;
    private DocumentArchive archive;
    private ChunkCatalog chunkCatalog;
    private TagService service;

    @BeforeEach
    void setUp() {
        ragService = mock(RagService.class);
        archive = mock(DocumentArchive.class);
        chunkCatalog = mock(ChunkCatalog.class);
        service = new TagService(ragService, archive, chunkCatalog);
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
