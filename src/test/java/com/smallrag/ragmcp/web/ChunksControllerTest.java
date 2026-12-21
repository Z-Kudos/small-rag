package com.smallrag.ragmcp.web;

import com.smallrag.ragmcp.rag.edit.ChunkEditService;
import com.smallrag.ragmcp.rag.vectorstore.ChunkCatalog;
import com.smallrag.ragmcp.rag.vectorstore.ChunkSummary;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 切片管理接口：排序、详情映射、编辑 / 删除委托与缺失处理。
 *
 * @author zjk
 */
class ChunksControllerTest {

    private final ChunkCatalog catalog = mock(ChunkCatalog.class);
    private final ChunkEditService editService = mock(ChunkEditService.class);
    private final ChunksController controller = new ChunksController(catalog, editService);

    @Test
    void listsParentsFirstThenChildrenByIndex() {
        when(catalog.listChunks("doc-1")).thenReturn(List.of(
                new ChunkSummary("child-2", "child two", Map.of(
                        "chunk_type", "child", "chunk_index", 2L, "parent_id", "doc-1#p0")),
                new ChunkSummary("parent-1", "parent one", Map.of(
                        "chunk_type", "parent", "parent_index", 1L)),
                new ChunkSummary("child-1", "child one", Map.of(
                        "chunk_type", "child", "chunk_index", 1L, "parent_id", "doc-1#p0")),
                new ChunkSummary("parent-0", "parent zero", Map.of(
                        "chunk_type", "parent", "parent_index", 0L))));

        List<ChunksController.ChunkItem> items = controller.list("doc-1");

        assertThat(items).extracting(ChunksController.ChunkItem::pointId)
                .containsExactly("parent-0", "parent-1", "child-1", "child-2");
    }

    @Test
    void previewCollapsesWhitespaceAndTruncates() {
        String longText = "  第一行\n\n第二行 " + "x".repeat(300);
        when(catalog.listChunks(null)).thenReturn(List.of(
                new ChunkSummary("p1", longText, Map.of("chunk_type", "child"))));

        ChunksController.ChunkItem item = controller.list(null).getFirst();

        assertThat(item.preview()).startsWith("第一行 第二行 x").doesNotContain("\n");
        assertThat(item.preview().length()).isLessThanOrEqualTo(120);
        assertThat(item.textLength()).isEqualTo(longText.length());
    }

    @Test
    void detailMapsMetadataAndRejectsMissingChunk() {
        when(catalog.findByPointId("p1")).thenReturn(Optional.of(new ChunkSummary("p1", "正文",
                Map.of("doc_id", "doc-1", "chunk_type", "child", "heading_path", "指南 > 安装",
                        "chunk_index", 3L, "links", List.of("other")))));

        ChunksController.ChunkDetail detail = controller.detail("p1");

        assertThat(detail.documentId()).isEqualTo("doc-1");
        assertThat(detail.chunkType()).isEqualTo("child");
        assertThat(detail.headingPath()).isEqualTo("指南 > 安装");
        assertThat(detail.chunkIndex()).isEqualTo(3L);
        assertThat(detail.text()).isEqualTo("正文");
        assertThatThrownBy(() -> controller.detail("missing"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("missing");
    }

    @Test
    void editAndDeleteDelegateToEditService() {
        ChunkEditService.ChunkEditReceipt receipt = new ChunkEditService.ChunkEditReceipt(
                "doc-1", "p1", null, 2, 1, "v0.0.7", "note");
        when(editService.editChunkReceipt("p1", "new", "old")).thenReturn(receipt);
        when(editService.deleteChunkReceipt("p1", true, "new")).thenReturn(receipt);

        assertThat(controller.edit("p1", new ChunksController.EditRequest("new", "old")))
                .isSameAs(receipt);
        assertThat(controller.delete("p1", true, "new")).isSameAs(receipt);

        verify(editService).editChunkReceipt("p1", "new", "old");
        verify(editService).deleteChunkReceipt("p1", true, "new");
        assertThatThrownBy(() -> controller.edit("p1", null))
                .isInstanceOf(IllegalArgumentException.class);
    }
}
