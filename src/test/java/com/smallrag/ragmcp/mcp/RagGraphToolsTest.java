package com.smallrag.ragmcp.mcp;

import com.smallrag.ragmcp.rag.RagService;
import com.smallrag.ragmcp.rag.vectorstore.ChunkCatalog;
import com.smallrag.ragmcp.rag.vectorstore.ChunkSummary;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.stream.IntStream;

import static com.smallrag.ragmcp.mcp.ChunkCatalogFixture.CHILD_1_POINT;
import static com.smallrag.ragmcp.mcp.ChunkCatalogFixture.CHILD_2_POINT;
import static com.smallrag.ragmcp.mcp.ChunkCatalogFixture.PARENT_POINT;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * 切片图 MCP 工具的单元测试（mock 目录与知识库状态）。
 *
 * @author zjk
 */
class RagGraphToolsTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    private RagService ragService;
    private RagGraphTools tools;

    @BeforeEach
    void setUp() {
        ragService = mock(RagService.class);
        ChunkCatalog chunkCatalog = ChunkCatalogFixture.stub(mock(ChunkCatalog.class));
        tools = new RagGraphTools(ragService, chunkCatalog, MAPPER);
    }

    @Test
    void ragGraphDepthControlsExpansionFrontier() throws Exception {
        // doc:doc-1 种子：depth=0 只有种子节点；depth=1 展开该文档的 chunk；
        // depth=2 才能经父块的 links_to 到达另一篇文档、并出现 section 节点
        JsonNode depth0 = MAPPER.readTree(tools.ragGraph("doc:doc-1", 0, null));
        assertThat(nodeIds(depth0)).containsExactly("document:doc-1");
        assertThat(depth0.path("edges").size()).isZero();

        JsonNode depth1 = MAPPER.readTree(tools.ragGraph("doc:doc-1", 1, null));
        assertThat(nodeIds(depth1)).containsExactlyInAnyOrder(
                "document:doc-1", PARENT_POINT, CHILD_1_POINT, CHILD_2_POINT);
        assertThat(edgeTypes(depth1)).contains("contains", "parent_of").doesNotContain("links_to");

        JsonNode depth2 = MAPPER.readTree(tools.ragGraph("doc:doc-1", 2, null));
        assertThat(edgeTypes(depth2)).contains("contains", "parent_of", "links_to", "section");
        assertThat(nodeIds(depth2)).contains("document:doc-2");

        // 越界 depth 由 ChunkGraph 钳制到 0..2
        assertThat(MAPPER.readTree(tools.ragGraph("doc:doc-1", -1, null))).isEqualTo(depth0);
        assertThat(MAPPER.readTree(tools.ragGraph("doc:doc-1", 99, null))).isEqualTo(depth2);
    }

    @Test
    void ragGraphExportRespectsNodeLimit() throws Exception {
        JsonNode root = MAPPER.readTree(tools.ragGraphExport(3));

        assertThat(root.path("truncated").booleanValue()).isTrue();
        JsonNode nodes = root.path("nodes");
        // 夹具的全图节点数大于 3：limit=3 必须恰好截断为 3 个
        assertThat(nodes.size()).isEqualTo(3);
        Set<String> nodeIds = nodeIds(root);
        // 边必须两端都在截断后的节点集合内，不能引用被截掉的节点
        assertThat(root.path("edges").size()).isPositive();
        root.path("edges").forEach(edge -> {
            assertThat(nodeIds).contains(edge.path("from").stringValue());
            assertThat(nodeIds).contains(edge.path("to").stringValue());
        });
    }

    @Test
    void ragGraphExportKeepsUsableEdgesWhenDocumentsOutnumberLimit() throws Exception {
        // 夹具含 2 篇文档：limit=2 时旧的“按插入序截节点再筛边”只剩文档节点、零条边
        JsonNode root = MAPPER.readTree(tools.ragGraphExport(2));

        assertThat(root.path("truncated").booleanValue()).isTrue();
        assertThat(root.path("nodes").size()).isLessThanOrEqualTo(2);
        assertThat(root.path("edges").size()).isPositive();
        Set<String> nodeIds = nodeIds(root);
        root.path("edges").forEach(edge -> {
            assertThat(nodeIds).contains(edge.path("from").stringValue());
            assertThat(nodeIds).contains(edge.path("to").stringValue());
        });
    }

    @Test
    void ragGraphClampsNodeLimit() throws Exception {
        JsonNode full = MAPPER.readTree(tools.ragGraph("doc:doc-1", 2, Integer.MAX_VALUE));
        assertThat(full.path("nodes").size()).isGreaterThan(1);

        // 非正数钳到 1，而不是返回空图
        assertThat(MAPPER.readTree(tools.ragGraph("doc:doc-1", 2, 0)).path("nodes").size())
                .isEqualTo(1);
        assertThat(MAPPER.readTree(tools.ragGraph("doc:doc-1", 2, -5)).path("nodes").size())
                .isEqualTo(1);
    }

    @Test
    void ragGraphClampsNodeLimitAtHardMaximum() throws Exception {
        // 夹具只有个位数节点，远小于硬上限；要区分“是否真的截到 5000”必须超过上限
        ChunkCatalog bigCatalog = mock(ChunkCatalog.class);
        List<ChunkSummary> many = IntStream.range(0, RagGraphTools.MAX_GRAPH_LIMIT + 1)
                .mapToObj(i -> new ChunkSummary(UUID.randomUUID().toString(), "片段" + i,
                        Map.of("doc_id", "doc-1", "chunk_type", "chunk", "chunk_index", i)))
                .toList();
        when(bigCatalog.listChunks(null)).thenReturn(many);
        when(bigCatalog.listChunks("doc-1")).thenReturn(many);
        RagGraphTools bigTools = new RagGraphTools(ragService, bigCatalog, MAPPER);

        JsonNode graph = MAPPER.readTree(bigTools.ragGraph("doc:doc-1", 2, Integer.MAX_VALUE));

        // 区分度：删掉 Math.min(MAX_GRAPH_LIMIT, limit) 时节点数会是 5002
        assertThat(graph.path("nodes").size()).isEqualTo(RagGraphTools.MAX_GRAPH_LIMIT);
    }

    @Test
    void ragGraphExportClampsNodeLimitAtHardMaximum() throws Exception {
        // F-2-5 锁定用例：导出硬上限分支须与 rag_graph 同样被覆盖（删 Math.min(MAX_GRAPH_LIMIT, limit) 即红）
        ChunkCatalog bigCatalog = mock(ChunkCatalog.class);
        List<ChunkSummary> many = IntStream.range(0, RagGraphTools.MAX_GRAPH_LIMIT + 1)
                .mapToObj(i -> new ChunkSummary(UUID.randomUUID().toString(), "片段" + i,
                        Map.of("doc_id", "doc-1", "chunk_type", "chunk", "chunk_index", i)))
                .toList();
        when(bigCatalog.listChunks(null)).thenReturn(many);
        RagGraphTools bigTools = new RagGraphTools(ragService, bigCatalog, MAPPER);

        JsonNode graph = MAPPER.readTree(bigTools.ragGraphExport(Integer.MAX_VALUE));

        assertThat(graph.path("nodes").size()).isEqualTo(RagGraphTools.MAX_GRAPH_LIMIT);
        assertThat(graph.path("truncated").booleanValue()).isTrue();
    }

    @Test
    void ragGraphExportDefaultsToFullGraphForSmallFixture() throws Exception {
        JsonNode full = MAPPER.readTree(tools.ragGraphExport(Integer.MAX_VALUE));
        JsonNode defaulted = MAPPER.readTree(tools.ragGraphExport(null));

        // 夹具远小于默认上限：默认参数不得截断
        assertThat(defaulted.path("truncated").booleanValue()).isFalse();
        assertThat(defaulted.path("nodes").size()).isEqualTo(full.path("nodes").size());
    }

    @Test
    void ragGraphSeedMissReturnsParseableErrorJson() throws Exception {
        String json = tools.ragGraph("doc:不存在的文档-id", 1, null);

        // seed 未命中必须返回合法 JSON 且带回 seed（此前返回未拼接的字面量文本）
        JsonNode node = MAPPER.readTree(json);
        assertThat(node.path("error").stringValue()).contains("不存在的文档-id");
    }

    @Test
    void ragGraphBlankSeedIsRejectedAsMissingParameter() {
        // 参数缺失与“seed 不匹配任何节点”必须可区分：不得先查目录再报 miss
        assertThat(tools.ragGraph(" ", 1, null))
                .contains("seed 不能为空")
                .doesNotContain("不匹配");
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

    private static Set<String> nodeIds(JsonNode graph) {
        Set<String> ids = new HashSet<>();
        graph.path("nodes").forEach(node -> ids.add(node.path("id").stringValue()));
        return ids;
    }

    private static Set<String> edgeTypes(JsonNode graph) {
        Set<String> types = new HashSet<>();
        graph.path("edges").forEach(edge -> types.add(edge.path("type").stringValue()));
        return types;
    }
}
