package com.smallrag.ragmcp.rag.graph;

import com.smallrag.ragmcp.rag.vectorstore.ChunkSummary;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static com.smallrag.ragmcp.rag.graph.GraphTestSupport.catalogOf;
import static com.smallrag.ragmcp.rag.graph.GraphTestSupport.chunk;
import static com.smallrag.ragmcp.rag.graph.GraphTestSupport.edgesOf;
import static com.smallrag.ragmcp.rag.graph.GraphTestSupport.graphSample;
import static org.assertj.core.api.Assertions.assertThat;

/**
 * {@link ChunkGraph} 门面组合测试：全量建图 / 无向扩展 / 按需扩展三条路径的等价性。
 *
 * @author zjk
 */
class ChunkGraphTest {

    @Test
    void expandFromCatalogMatchesFullBuildForDocumentSeed() {
        List<ChunkSummary> chunks = graphSample();
        ChunkGraph.BuildResult full = ChunkGraph.build(chunks);

        ChunkGraph.BuildResult fromFull = FullGraphExpander.expand(full, "doc:docA", 2, 100).orElseThrow();
        ChunkGraph.BuildResult fromCatalog =
                ChunkGraph.expandFromCatalog(catalogOf(chunks), "doc:docA", 2, 100).orElseThrow();

        assertThat(fromCatalog.nodes()).extracting(ChunkGraph.GraphNode::id)
                .containsExactlyInAnyOrderElementsOf(
                        fromFull.nodes().stream().map(ChunkGraph.GraphNode::id).toList());
        // 正向 links_to 也参与等价：懒建 source_path 索引后两条路径必须给出同一批边
        for (String type : List.of("contains", "section", "parent_of", "links_to")) {
            assertThat(edgesOf(fromCatalog, type))
                    .containsExactlyInAnyOrderElementsOf(edgesOf(fromFull, type));
        }
    }

    @Test
    void expandFromCatalogKeepsFrontierLinksToEdgesAtDepthOne() {
        List<ChunkSummary> chunks = List.of(
                chunk("a1", "docA", "chunk", null, null, "0", "A 篇",
                        "/data/notes/a.md", List.of("a.md")));
        ChunkGraph.BuildResult full = ChunkGraph.build(chunks);

        ChunkGraph.BuildResult fromFull = FullGraphExpander.expand(full, "doc:docA", 1, 100).orElseThrow();
        ChunkGraph.BuildResult fromCatalog =
                ChunkGraph.expandFromCatalog(catalogOf(chunks), "doc:docA", 1, 100).orElseThrow();

        // a1 在 depth=1 是 frontier 不再展开，但链接两端（a1 与 document:docA）都已访问：
        // 诱导子图有的 links_to 边，按需路径也必须补上
        assertThat(edgesOf(fromFull, "links_to")).hasSize(1);
        assertThat(edgesOf(fromCatalog, "links_to"))
                .containsExactlyInAnyOrderElementsOf(edgesOf(fromFull, "links_to"));
    }

    @Test
    void chunkTreeOrderPlacesParentBeforeItsChildren() {
        // 父块没有 chunk_index：若 chunk_index 是首键，父块会永远排在子块之后
        List<ChunkSummary> chunks = List.of(
                chunk("child", "docA", "child", "docA#p0", "0", "0",
                        "子块", "/data/a.md", null),
                chunk("parent", "docA", "parent", "docA#p0", "0", null,
                        "父块", "/data/a.md", null));

        assertThat(ChunkGraph.orderedChunks(chunks))
                .extracting(ChunkSummary::pointId)
                .containsExactly("parent", "child");
    }

    @Test
    void linksAmbiguousWarningIsIdenticalForBuildAndCatalogExpansion() {
        List<ChunkSummary> chunks = List.of(
                chunk("a1", "docA", "chunk", null, null, "0", "A 篇",
                        "/data/a.md", List.of("same.md")),
                chunk("x1", "docX", "chunk", null, null, "0", "X 篇",
                        "/x/same.md", null),
                chunk("y1", "docY", "chunk", null, null, "0", "Y 篇",
                        "/y/same.md", null));

        ChunkGraph.BuildResult full = ChunkGraph.build(chunks);
        ChunkGraph.BuildResult fromCatalog =
                ChunkGraph.expandFromCatalog(catalogOf(chunks), "doc:docA", 2, 100).orElseThrow();

        // 两个入口共用同一解析助手，warning 文本必须逐字一致（filterWarnings 依赖该格式）
        String expected = "links_ambiguous: chunk=a1 target=same.md candidates=[docX, docY]";
        assertThat(full.warnings()).containsExactly(expected);
        assertThat(fromCatalog.warnings()).containsExactly(expected);
    }

    @Test
    void expandFromCatalogKeepsFrontierParentEdgesAtDepthOne() {
        List<ChunkSummary> chunks = graphSample();
        ChunkGraph.BuildResult full = ChunkGraph.build(chunks);

        ChunkGraph.BuildResult fromFull = FullGraphExpander.expand(full, "doc:docA", 1, 100).orElseThrow();
        ChunkGraph.BuildResult fromCatalog =
                ChunkGraph.expandFromCatalog(catalogOf(chunks), "doc:docA", 1, 100).orElseThrow();

        // depth=1 时 chunk 处于 frontier 不再展开，父块 ↔ 子块的边仍需与诱导子图一致
        assertThat(edgesOf(fromCatalog, "parent_of"))
                .containsExactlyInAnyOrderElementsOf(edgesOf(fromFull, "parent_of"));
    }

    @Test
    void linksMetaAcceptsListAndLegacyCommaString() {
        // 旧 payload 的字符串形态：逗号拆分、strip、丢弃空项
        assertThat(ChunkGraph.linksMeta(Map.of("links", " b.md ,, c.md ")))
                .containsExactly("b.md", "c.md");
        // 已知限制（Javadoc 已记录）：目标本身含逗号时无法与多项区分
        assertThat(ChunkGraph.linksMeta(Map.of("links", "a,b.md"))).containsExactly("a", "b.md");
        // 新写入的列表形态原样使用
        assertThat(ChunkGraph.linksMeta(Map.of("links", List.of("a.md")))).containsExactly("a.md");
        assertThat(ChunkGraph.linksMeta(Map.of())).isEmpty();
        assertThat(ChunkGraph.linksMeta(Map.of("links", "   "))).isEmpty();
    }

    @Test
    void expandFromCatalogMatchesFullBuildExceptReverseLinksTo() {
        List<ChunkSummary> chunks = graphSample();
        ChunkGraph.BuildResult full = ChunkGraph.build(chunks);
        String docBChunk = chunks.get(3).pointId();
        String docAChildWithLink = chunks.get(1).pointId();

        // 以链接目标文档的 chunk 为种子：只有全量 expand 的无向邻接能反向到达链接源 chunk
        ChunkGraph.BuildResult fromFull =
                FullGraphExpander.expand(full, "chunk:" + docBChunk, 2, 100).orElseThrow();
        ChunkGraph.BuildResult fromCatalog =
                ChunkGraph.expandFromCatalog(catalogOf(chunks), "chunk:" + docBChunk, 2, 100).orElseThrow();

        java.util.Set<String> fullIds = fromFull.nodes().stream()
                .map(ChunkGraph.GraphNode::id).collect(java.util.stream.Collectors.toSet());
        java.util.Set<String> catalogIds = fromCatalog.nodes().stream()
                .map(ChunkGraph.GraphNode::id).collect(java.util.stream.Collectors.toSet());
        // 差异方向固定且只由反向 links_to 造成：按需路径不多出任何节点
        assertThat(catalogIds).isSubsetOf(fullIds);
        assertThat(fullIds).contains(docAChildWithLink);
        assertThat(catalogIds).doesNotContain(docAChildWithLink);
        java.util.Set<String> onlyInFull = new java.util.HashSet<>(fullIds);
        onlyInFull.removeAll(catalogIds);
        assertThat(onlyInFull).containsExactly(docAChildWithLink);
        // 边同理：除反向 links_to 边外逐项一致
        assertThat(fromFull.edges()).containsAll(fromCatalog.edges());
        List<ChunkGraph.GraphEdge> onlyInFullEdges = new java.util.ArrayList<>(fromFull.edges());
        onlyInFullEdges.removeAll(fromCatalog.edges());
        assertThat(onlyInFullEdges).containsExactly(new ChunkGraph.GraphEdge(
                docAChildWithLink, "document:docB", "links_to"));
    }
}
