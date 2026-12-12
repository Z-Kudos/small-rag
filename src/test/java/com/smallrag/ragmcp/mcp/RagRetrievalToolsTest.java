package com.smallrag.ragmcp.mcp;

import com.smallrag.ragmcp.rag.RagService;
import com.smallrag.ragmcp.rag.edit.ChunkEditService;
import com.smallrag.ragmcp.rag.vectorstore.ChunkCatalog;
import com.smallrag.ragmcp.rag.vectorstore.ChunkSummary;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.ObjectMapper;

import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * 检索与 chunk 读写 MCP 工具的单元测试（mock 目录与编辑服务）。
 *
 * @author zjk
 */
class RagRetrievalToolsTest {

    private static final String PARENT_ID = "doc-1#p0";
    private static final String PARENT_POINT =
            com.smallrag.ragmcp.rag.vectorstore.PointIds.parentPointUuid(PARENT_ID).toString();

    private RagService ragService;
    private ChunkEditService chunkEditService;
    private ChunkCatalog chunkCatalog;
    private RagRetrievalTools tools;

    @BeforeEach
    void setUp() {
        ragService = mock(RagService.class);
        chunkEditService = mock(ChunkEditService.class);
        chunkCatalog = mock(ChunkCatalog.class);
        when(chunkCatalog.listChunks(null)).thenReturn(sampleChunks());
        when(chunkCatalog.listChunks("doc-1")).thenReturn(sampleChunks().stream()
                .filter(chunk -> "doc-1".equals(chunk.metadata().get("doc_id"))).toList());
        when(chunkCatalog.findByPointId(PARENT_POINT)).thenReturn(sampleChunks().stream()
                .filter(chunk -> PARENT_POINT.equals(chunk.pointId())).findFirst());
        when(chunkCatalog.findByParentId(PARENT_ID)).thenReturn(sampleChunks().stream()
                .filter(chunk -> PARENT_ID.equals(chunk.metadata().get("parent_id"))).toList());
        when(chunkCatalog.findByHeadingPath("doc-1", "指南 > 安装")).thenReturn(sampleChunks().stream()
                .filter(chunk -> "doc-1".equals(chunk.metadata().get("doc_id"))
                        && "指南 > 安装".equals(chunk.metadata().get("heading_path"))).toList());
        tools = new RagRetrievalTools(ragService, chunkEditService, chunkCatalog, new ObjectMapper());
    }

    private static List<ChunkSummary> sampleChunks() {
        String p = PARENT_POINT;
        return List.of(
                new ChunkSummary(p, "父块正文内容在此", Map.of(
                        "doc_id", "doc-1",
                        "chunk_type", "parent",
                        "parent_id", PARENT_ID,
                        "parent_index", 0,
                        "heading_path", "指南 > 安装",
                        "source_path", "/data/sources/docs/a.md",
                        "links", List.of("b.md"))),
                new ChunkSummary(paul(p, "child-1"), "子块一内容", Map.of(
                        "doc_id", "doc-1",
                        "chunk_type", "child",
                        "parent_id", PARENT_ID,
                        "parent_index", 0,
                        "chunk_index", 0,
                        "heading_path", "指南 > 安装",
                        "source_path", "/data/sources/docs/a.md")),
                new ChunkSummary(paul(p, "child-2"), "子块二内容", Map.of(
                        "doc_id", "doc-1",
                        "chunk_type", "child",
                        "parent_id", PARENT_ID,
                        "parent_index", 0,
                        "chunk_index", 1,
                        "heading_path", "指南 > 安装",
                        "source_path", "/data/sources/docs/a.md")),
                new ChunkSummary(UUID.randomUUID().toString(), "另一篇文档的内容", Map.of(
                        "doc_id", "doc-2",
                        "chunk_type", "chunk",
                        "chunk_index", 0,
                        "source_path", "/data/sources/docs/b.md")));
    }

    private static String paul(String parent, String suffix) {
        return UUID.nameUUIDFromBytes(("child:" + parent + ":" + suffix).getBytes(java.nio.charset.StandardCharsets.UTF_8)).toString();
    }

    @Test
    void ragChunksListsDocumentChunks() {
        String json = tools.ragChunks("doc-1", null);

        assertThat(json).contains("\"documentId\":\"doc-1\"")
                .contains("\"count\":3")
                .contains(PARENT_POINT);
        // 顶层字段顺序稳定（LinkedHashMap），便于客户端/快照依赖
        assertThat(json).startsWith("{\"documentId\":\"doc-1\",\"count\":");
    }

    @Test
    void ragGetChunkDelegatesToEditService() {
        when(chunkEditService.getChunk(PARENT_POINT)).thenReturn("{\"pointId\":\"" + PARENT_POINT + "\"}");

        String json = tools.ragGetChunk(PARENT_POINT);

        assertThat(json).contains(PARENT_POINT);
    }

    @Test
    void ragEditChunkSurfacesExpectedTextMismatch() {
        org.mockito.Mockito.doThrow(new IllegalArgumentException(
                        "expectedText 与当前 chunk 内容不一致，请先 rag_get_chunk 确认当前内容"))
                .when(chunkEditService).editChunk(PARENT_POINT, "new", "old");

        String json = tools.ragEditChunk(PARENT_POINT, "new", "old");

        assertThat(json).contains("expectedText 与当前 chunk 内容不一致");
    }

    @Test
    void ragDeleteChunkRequiresConfirm() {
        org.mockito.Mockito.doThrow(new IllegalArgumentException("删除 chunk 需要显式 confirm=true"))
                .when(chunkEditService).deleteChunk(PARENT_POINT, false, null);

        String json = tools.ragDeleteChunk(PARENT_POINT, false, null);

        assertThat(json).contains("confirm=true");
    }

    @Test
    void ragSearchExpandGraphToleratesMissingHeadingMetadata() {
        var hit = org.springframework.ai.document.Document.builder()
                .id("point-1").text("正文片段")
                .metadata(Map.of("doc_id", "doc-1")).build();
        when(ragService.search("q", 4, true, null, null)).thenReturn(List.of(hit));

        String json = tools.ragSearch("q", 4, true, true, null, null);

        assertThat(json).contains("\"graph\"").contains("\"hitCount\":1")
                .doesNotContain("\"error\"");
    }

    @Test
    void ragChunksBlankDocumentIdRejected() {
        String json = tools.ragChunks(" ", null);

        assertThat(json).contains("documentId 不能为空");
    }

    @Test
    void ragQueryReturnsServiceContextVerbatim() {
        when(ragService.query("q", 2, List.of("rag"), "运维")).thenReturn("[1] 来源: handbook\n正文");

        // 委托：工具不得改写、截断或重新编号服务层拼装的上下文
        assertThat(tools.ragQuery("q", 2, List.of("rag"), "运维"))
                .isEqualTo("[1] 来源: handbook\n正文");
    }

    @Test
    void queryConvergesContextFailureToPlainText() {
        when(ragService.query("q", null, null, null)).thenThrow(
                new RuntimeException("上下文拼装失败", new IllegalStateException("metadata 为空")));

        String result = tools.ragQuery("q", null, null, null);

        assertThat(result)
                .contains("查询失败")
                .contains("metadata 为空")
                .doesNotContain("\"error\"");
    }

    @Test
    void editChunkDescriptionRejectsNull() throws Exception {
        java.lang.reflect.Method method = RagRetrievalTools.class.getMethod(
                "ragEditChunk", String.class, String.class, String.class);

        assertThat(method.getAnnotation(org.springframework.ai.mcp.annotation.McpTool.class).description())
                .contains("空串清空、null 拒绝");
    }

    @Test
    void searchBreakerOpenReturnsFriendlyMessageWithoutRootCause() {
        when(ragService.search("q", 4, true, null, null)).thenThrow(
                new com.smallrag.ragmcp.rag.QueryUnavailableException(
                        "知识库检索暂时不可用（熔断已打开，请稍后重试）",
                        new RuntimeException("call not permitted in breaker")));

        assertThat(tools.ragSearch("q", 4, true, null, null, null))
                .contains("熔断已打开")
                .doesNotContain("call not permitted");
    }
}
