package com.smallrag.ragmcp.mcp;

import com.smallrag.ragmcp.rag.RagService;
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
 * 切片图 MCP 工具的单元测试（mock 目录与知识库状态）。
 *
 * @author zjk
 */
class RagGraphToolsTest {

    private static final String PARENT_ID = "doc-1#p0";
    private static final String PARENT_POINT =
            com.smallrag.ragmcp.rag.vectorstore.PointIds.parentPointUuid(PARENT_ID).toString();

    private RagService ragService;
    private ChunkCatalog chunkCatalog;
    private RagGraphTools tools;

    @BeforeEach
    void setUp() {
        ragService = mock(RagService.class);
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
        tools = new RagGraphTools(ragService, chunkCatalog, new ObjectMapper());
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
    void ragGraphExpandsFromDocumentSeed() {
        // links_to 距离 seed 为 2（chunk → document），depth=1 只看本层
        String json = tools.ragGraph("doc:doc-1", 2, null);

        assertThat(json).contains("\"edges\"")
                .contains("contains")
                .contains("parent_of")
                .contains("links_to");
    }

    @Test
    void ragGraphExportRespectsNodeLimit() throws Exception {
        var root = new ObjectMapper().readTree(tools.ragGraphExport(3));

        assertThat(root.path("truncated").booleanValue()).isTrue();
        var nodes = root.path("nodes");
        // 全图 7 个节点，limit=3 必须恰好截断为 3 个
        assertThat(nodes.size()).isEqualTo(3);
        var nodeIds = new java.util.HashSet<String>();
        nodes.forEach(node -> nodeIds.add(node.path("id").stringValue()));
        // 边必须两端都在截断后的节点集合内，不能引用被截掉的节点
        assertThat(root.path("edges").size()).isPositive();
        root.path("edges").forEach(edge -> {
            assertThat(nodeIds).contains(edge.path("from").stringValue());
            assertThat(nodeIds).contains(edge.path("to").stringValue());
        });
    }

    @Test
    void ragGraphSeedMissReturnsParseableErrorJson() throws Exception {
        String json = tools.ragGraph("doc:不存在的文档-id", 1, null);

        // seed 未命中必须返回合法 JSON 且带回 seed（此前返回未拼接的字面量文本）
        var node = new tools.jackson.databind.ObjectMapper().readTree(json);
        assertThat(node.path("error").stringValue()).contains("不存在的文档-id");
    }

    @Test
    void ragGraphEmptyKnowledgeBaseReturnsNoteForUnknownSeed() {
        when(ragService.isKnowledgeBaseEmpty()).thenReturn(true);

        assertThat(tools.ragGraph("doc:missing", 1, null))
                .contains("\"note\":\"知识库为空\"")
                .doesNotContain("\"error\"");
    }

    @Test
    void ragGraphUnknownSeedOnNonEmptyKnowledgeBaseKeepsErrorShape() {
        when(ragService.isKnowledgeBaseEmpty()).thenReturn(false);

        assertThat(tools.ragGraph("doc:missing", 1, null))
                .contains("\"error\"")
                .contains("seed 不匹配任何节点: doc:missing");
    }
}
