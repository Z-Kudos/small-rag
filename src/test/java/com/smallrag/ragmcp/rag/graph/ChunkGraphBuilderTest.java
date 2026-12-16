package com.smallrag.ragmcp.rag.graph;

import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static com.smallrag.ragmcp.rag.graph.GraphTestSupport.chunk;
import static com.smallrag.ragmcp.rag.graph.GraphTestSupport.graphSample;
import static com.smallrag.ragmcp.rag.graph.GraphTestSupport.sample;
import static org.assertj.core.api.Assertions.assertThat;

/**
 * {@link ChunkGraphBuilder} 单元测试：全量建图与检索命中图。
 *
 * @author zjk
 */
class ChunkGraphBuilderTest {

    @Test
    void buildsDocumentChunkSectionAndParentEdges() {
        ChunkGraph.BuildResult result = ChunkGraphBuilder.build(graphSample());

        assertThat(result.nodes()).extracting(ChunkGraph.GraphNode::type)
                .contains("document", "chunk", "section");
        assertThat(result.edges()).extracting(ChunkGraph.GraphEdge::type)
                .contains("contains", "parent_of", "section");
        assertThat(result.warnings()).isEmpty();

        // parent → child edges reference the deterministic parent point id
        String parentPoint = com.smallrag.ragmcp.rag.vectorstore.PointIds.parentPointUuid("docA#p0").toString();
        assertThat(result.edges().stream()
                .filter(edge -> "parent_of".equals(edge.type()))
                .allMatch(edge -> edge.from().equals(parentPoint))).isTrue();
    }

    @Test
    void emitsLinksToEdgesAcrossDocuments() {
        ChunkGraph.BuildResult result = ChunkGraphBuilder.build(sample());

        assertThat(result.edges()).filteredOn(edge -> "links_to".equals(edge.type()))
                .hasSize(1);
        assertThat(result.edges().stream()
                .filter(edge -> "links_to".equals(edge.type()))
                .findFirst().orElseThrow().to()).isEqualTo("document:docB");
    }

    @Test
    void duplicateLinksProduceSingleEdge() {
        ChunkGraph.BuildResult result = ChunkGraphBuilder.build(List.of(
                chunk("c1", "docA", "chunk", null, null, "0", "正文", "/data/notes/a.md",
                        List.of("b.md", "b.md")),
                chunk("c2", "docB", "chunk", null, null, "0", "另一篇", "/data/notes/b.md", null)));

        assertThat(result.edges()).filteredOn(edge -> "links_to".equals(edge.type()))
                .hasSize(1);
    }

    @Test
    void duplicateSourcePathIsReportedAsWarning() {
        ChunkGraph.BuildResult result = ChunkGraphBuilder.build(List.of(
                chunk("c1", "docA", "chunk", null, null, "0", "A 篇", "/data/notes/a.md", null),
                chunk("c2", "docB", "chunk", null, null, "0", "B 篇", "/data/notes/a.md", null)));

        // 精确路径只能指向一个文档：另一个文档的链接会被静默丢失，必须告警
        assertThat(result.warnings()).anySatisfy(warning -> {
            assertThat(warning).startsWith("source_path_duplicate:");
            assertThat(warning).contains("docA").contains("docB");
        });
    }

    @Test
    void fromSearchHitsBuildsChunkDocumentAndSectionNodes() {
        Map<String, Object> hit = new java.util.LinkedHashMap<>();
        hit.put("id", "point-1");
        hit.put("text", "正文片段");
        hit.put("metadata", Map.of("doc_id", "docA", "heading_path", "指南 > 安装", "parent_id", "docA#p0"));

        Map<String, Object> graph = ChunkGraphBuilder.fromSearchHits(List.of(hit));

        assertThat(graph).containsOnlyKeys("nodes", "edges");
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> nodes = (List<Map<String, Object>>) graph.get("nodes");
        assertThat(nodes).extracting(node -> node.get("type"))
                .containsExactly("chunk", "document", "section");
        assertThat(nodes.get(0)).containsEntry("id", "point-1")
                .containsEntry("doc_id", "docA")
                .containsEntry("heading_path", "指南 > 安装")
                .containsEntry("parent_id", "docA#p0")
                .containsEntry("label", "正文片段");
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> edges = (List<Map<String, Object>>) graph.get("edges");
        assertThat(edges).extracting(edge -> edge.get("type"))
                .containsExactly("contains", "section");
    }

    @Test
    void fromSearchHitsRendersNullTextAsEmptyLabel() {
        Map<String, Object> hit = new java.util.LinkedHashMap<>();
        hit.put("id", "point-1");
        hit.put("text", null);
        hit.put("metadata", Map.of("doc_id", "docA"));

        Map<String, Object> graph = ChunkGraphBuilder.fromSearchHits(List.of(hit));

        @SuppressWarnings("unchecked")
        List<Map<String, Object>> nodes = (List<Map<String, Object>>) graph.get("nodes");
        // String.valueOf(null) 会得到字面量 "null"
        assertThat(nodes.get(0)).containsEntry("label", "");
    }

    @Test
    void fromSearchHitsDeduplicatesRepeatedNodesAndEdges() {
        Map<String, Object> metadata = Map.of("doc_id", "docA");
        Map<String, Object> hit1 = Map.of("id", "p1", "text", "一", "metadata", metadata);
        Map<String, Object> hit2 = Map.of("id", "p2", "text", "二", "metadata", metadata);

        Map<String, Object> graph = ChunkGraphBuilder.fromSearchHits(List.of(hit1, hit1, hit2));

        @SuppressWarnings("unchecked")
        List<Map<String, Object>> nodes = (List<Map<String, Object>>) graph.get("nodes");
        assertThat(nodes).extracting(node -> node.get("id"))
                .containsExactly("p1", "document:docA", "p2");
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> edges = (List<Map<String, Object>>) graph.get("edges");
        // 重复 hit 不得让 contains 边出现两次
        assertThat(edges).extracting(edge -> edge.get("from") + "->" + edge.get("to"))
                .containsExactly("document:docA->p1", "document:docA->p2");
    }

    @Test
    void fromSearchHitsNormalizesBeforeTruncating() {
        // 前 300 个字符全是空白：先按 2×80 截断再归一化会得到空 label 并丢掉后续正文
        String text = " ".repeat(300) + "正文";
        Map<String, Object> hit = Map.of("id", "p1", "text", text,
                "metadata", Map.of("doc_id", "docA"));

        Map<String, Object> graph = ChunkGraphBuilder.fromSearchHits(List.of(hit));

        @SuppressWarnings("unchecked")
        List<Map<String, Object>> nodes = (List<Map<String, Object>>) graph.get("nodes");
        assertThat(nodes.get(0)).containsEntry("label", "正文");
    }

    @Test
    void fromSearchHitsSnippetDoesNotSplitSurrogatePair() {
        // F-5-10：检索命中图与全量图共用同一 label 截断常量（80）：
        // 第 80 个 UTF-16 单元正好落在 emoji 的低代理上（79 个 a + emoji 占 80/81）
        String text = "a".repeat(79) + "😀" + "tail";
        Map<String, Object> hit = Map.of("id", "p1", "text", text,
                "metadata", Map.of("doc_id", "docA"));

        Map<String, Object> graph = ChunkGraphBuilder.fromSearchHits(List.of(hit));

        @SuppressWarnings("unchecked")
        List<Map<String, Object>> nodes = (List<Map<String, Object>>) graph.get("nodes");
        String label = String.valueOf(nodes.get(0).get("label"));
        assertThat(label).isEqualTo("a".repeat(79) + "…");
        assertThat(label).doesNotContain("\uD83D");
    }

    @Test
    void fromSearchHitsSkipsMissingIdsAndNullDocId() {
        Map<String, Object> noId = new java.util.LinkedHashMap<>();
        noId.put("id", null);
        noId.put("text", "没有 id");
        noId.put("metadata", Map.of("doc_id", "docA"));
        Map<String, Object> nullDocIdMetadata = new java.util.LinkedHashMap<>();
        nullDocIdMetadata.put("doc_id", null);
        Map<String, Object> nullDocId = new java.util.LinkedHashMap<>();
        nullDocId.put("id", "p1");
        nullDocId.put("text", "doc_id 为 null");
        nullDocId.put("metadata", nullDocIdMetadata);

        Map<String, Object> graph = ChunkGraphBuilder.fromSearchHits(List.of(noId, nullDocId));

        @SuppressWarnings("unchecked")
        List<Map<String, Object>> nodes = (List<Map<String, Object>>) graph.get("nodes");
        // null 不得变成字面量 "null" 节点：无 id 的命中直接跳过，doc_id 为 null 时不建文档节点
        assertThat(nodes).extracting(node -> node.get("id")).containsExactly("p1");
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> edges = (List<Map<String, Object>>) graph.get("edges");
        assertThat(edges).isEmpty();
    }
}
