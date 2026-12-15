package com.smallrag.ragmcp.rag.graph;

import com.smallrag.ragmcp.rag.vectorstore.ChunkCatalog;
import com.smallrag.ragmcp.rag.vectorstore.ChunkSummary;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Optional;
import java.util.UUID;

import static com.smallrag.ragmcp.rag.graph.GraphTestSupport.catalogOf;
import static com.smallrag.ragmcp.rag.graph.GraphTestSupport.chunk;
import static com.smallrag.ragmcp.rag.graph.GraphTestSupport.graphSample;
import static com.smallrag.ragmcp.rag.graph.GraphTestSupport.withHeading;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * {@link OnDemandGraphExpander} 单元测试：按需 BFS 扩展。
 *
 * @author zjk
 */
class OnDemandGraphExpanderTest {

    @Test
    void expandFromCatalogClampsDepthAndRespectsNodeLimit() {
        List<ChunkSummary> chunks = graphSample();

        ChunkGraph.BuildResult depth0 =
                OnDemandGraphExpander.expandFromCatalog(catalogOf(chunks),
                        "doc:docA", 0, 100).orElseThrow();
        assertThat(depth0.nodes()).extracting(ChunkGraph.GraphNode::id)
                .containsExactly("document:docA");
        assertThat(depth0.edges()).isEmpty();

        // depth 超出 0..2 时钳制：99 与 2 结果一致
        ChunkGraph.BuildResult depth2 =
                OnDemandGraphExpander.expandFromCatalog(catalogOf(chunks),
                        "doc:docA", 2, 100).orElseThrow();
        ChunkGraph.BuildResult depth99 =
                OnDemandGraphExpander.expandFromCatalog(catalogOf(chunks),
                        "doc:docA", 99, 100).orElseThrow();
        assertThat(depth99.nodes()).extracting(ChunkGraph.GraphNode::id)
                .containsExactlyElementsOf(
                        depth2.nodes().stream().map(ChunkGraph.GraphNode::id).toList());

        // limit 截断节点，且边不得引用被截掉的节点
        ChunkGraph.BuildResult limited =
                OnDemandGraphExpander.expandFromCatalog(catalogOf(chunks),
                        "doc:docA", 2, 2).orElseThrow();
        assertThat(limited.nodes()).hasSize(2);
        java.util.Set<String> kept = limited.nodes().stream()
                .map(ChunkGraph.GraphNode::id).collect(java.util.stream.Collectors.toSet());
        assertThat(limited.edges()).allSatisfy(edge -> {
            assertThat(kept).contains(edge.from());
            assertThat(kept).contains(edge.to());
        });
    }

    @Test
    void expandFromCatalogRejectsUnknownSeed() {
        Optional<ChunkGraph.BuildResult> result = OnDemandGraphExpander.expandFromCatalog(
                catalogOf(graphSample()), UUID.randomUUID().toString(), 1, 100);

        assertThat(result).isEmpty();
    }

    @Test
    void expandFromCatalogResolvesSectionSeed() {
        String parentPoint = com.smallrag.ragmcp.rag.vectorstore.PointIds.parentPointUuid("docA#p0").toString();

        Optional<ChunkGraph.BuildResult> result = OnDemandGraphExpander.expandFromCatalog(
                catalogOf(graphSample()), "section|docA|指南 > 安装", 1, 100);

        assertThat(result).isPresent();
        assertThat(result.get().nodes()).extracting(ChunkGraph.GraphNode::id)
                .contains("section|docA|指南 > 安装", parentPoint);
    }

    @Test
    void expandFromCatalogResolvesBareHeadingAndWarnsWhenAmbiguous() {
        Optional<ChunkGraph.BuildResult> result = OnDemandGraphExpander.expandFromCatalog(
                catalogOf(graphSample()), "指南 > 安装", 0, 100);

        assertThat(result).isPresent();
        assertThat(result.get().nodes()).extracting(ChunkGraph.GraphNode::id)
                .containsExactly("section|docA|指南 > 安装");
        assertThat(result.get().warnings())
                .anySatisfy(warning -> assertThat(warning).contains("heading_ambiguous"));
    }

    @Test
    void expandFromCatalogFallsBackToSingleLevelBareHeading() {
        List<ChunkSummary> chunks = List.of(withHeading(
                chunk(UUID.randomUUID().toString(), "docA", "chunk", null, null, "0",
                        "正文", "/data/notes/a.md", null), "安装"));

        Optional<ChunkGraph.BuildResult> result =
                OnDemandGraphExpander.expandFromCatalog(catalogOf(chunks), "安装", 0, 100);

        // point/document 均未命中后按 heading 兜底（无 " > " 的单级标题）
        assertThat(result).isPresent();
        assertThat(result.get().nodes()).extracting(ChunkGraph.GraphNode::id)
                .containsExactly("section|docA|安装");
    }

    @Test
    void expandFromCatalogDoesNotEnumerateCatalogForLinksFreeSeed() {
        ChunkCatalog catalog = mock(ChunkCatalog.class);
        ChunkSummary chunk = chunk("c1", "docA", "chunk", null, null, "0",
                "正文", "/data/notes/a.md", null);
        when(catalog.findByPointId("c1")).thenReturn(Optional.of(chunk));
        when(catalog.listChunks("docA")).thenReturn(List.of(chunk));

        Optional<ChunkGraph.BuildResult> result =
                OnDemandGraphExpander.expandFromCatalog(catalog, "c1", 2, 100);

        assertThat(result).isPresent();
        // 无 links 的种子不得触发全量枚举（防回归为 expand(build(listChunks(null)))）
        verify(catalog, never()).listChunks(null);
    }

    @Test
    void expandFromCatalogQueriesDocumentChunksOnce() {
        ChunkCatalog catalog = mock(ChunkCatalog.class);
        ChunkSummary chunk = chunk("c1", "docA", "chunk", null, null, "0",
                "正文", "/data/notes/a.md", null);
        when(catalog.listChunks("docA")).thenReturn(List.of(chunk));

        Optional<ChunkGraph.BuildResult> result =
                OnDemandGraphExpander.expandFromCatalog(catalog, "doc:docA", 2, 100);

        assertThat(result).isPresent();
        verify(catalog, org.mockito.Mockito.times(1)).listChunks("docA");
    }

    @Test
    void expandFromCatalogQueriesSectionChunksOnce() {
        ChunkCatalog catalog = mock(ChunkCatalog.class);
        ChunkSummary chunk = withHeading(chunk("c1", "docA", "chunk", null, null, "0",
                "正文", "/data/notes/a.md", null), "安装");
        when(catalog.findByHeadingPath("docA", "安装")).thenReturn(List.of(chunk));

        Optional<ChunkGraph.BuildResult> result =
                OnDemandGraphExpander.expandFromCatalog(catalog, "section|docA|安装", 1, 100);

        // 种子已取过的标题片段在 BFS 展开 section 节点时必须复用，不再查一次目录
        assertThat(result).isPresent();
        verify(catalog, org.mockito.Mockito.times(1)).findByHeadingPath("docA", "安装");
    }
}
