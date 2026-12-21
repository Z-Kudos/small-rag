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
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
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
    void linksToDocumentNodeCarriesSourceFromTargetChunk() {
        // F-5-11(a)：links_to 目标文档节点须与全量图一致地带 source（取自目标文档任一 chunk）
        java.util.Map<String, Object> targetMeta = new java.util.LinkedHashMap<>();
        targetMeta.put("doc_id", "docB");
        targetMeta.put("chunk_type", "chunk");
        targetMeta.put("source", "notes-b");
        targetMeta.put("source_path", "/data/notes/b.md");
        List<ChunkSummary> chunks = List.of(
                chunk("c1", "docA", "chunk", null, null, "0", "参见 [[b.md]]",
                        "/data/notes/a.md", List.of("b.md")),
                new ChunkSummary("c2", "另一篇", targetMeta));

        ChunkGraph.BuildResult result = OnDemandGraphExpander.expandFromCatalog(
                catalogOf(chunks), "c1", 1, 100).orElseThrow();

        assertThat(result.nodes()).filteredOn(node -> node.id().equals("document:docB"))
                .singleElement()
                .satisfies(node -> assertThat(node.attrs())
                        .containsEntry("doc_id", "docB")
                        .containsEntry("source", "notes-b"));
    }

    @Test
    void bareHeadingSeedPopulatesSectionChunkCache() {
        // F-5-11(c)：裸 heading 种子解析后须把命中片段写入 sectionChunks 缓存，
        // depth>=1 展开该 section 时不再以 (docId, heading) 再查一次目录
        ChunkCatalog catalog = mock(ChunkCatalog.class);
        ChunkSummary inA = withHeading(chunk("c1", "docA", "chunk", null, null, "0",
                "甲正文", "/data/notes/a.md", null), "指南 > 安装");
        ChunkSummary inB = withHeading(chunk("c2", "docB", "chunk", null, null, "0",
                "乙正文", "/data/notes/b.md", null), "指南 > 安装");
        when(catalog.findByHeadingPath(null, "指南 > 安装")).thenReturn(List.of(inA, inB));
        when(catalog.findByHeadingPath("docA", "指南 > 安装")).thenReturn(List.of(inA));

        ChunkGraph.BuildResult result = OnDemandGraphExpander.expandFromCatalog(
                catalog, "指南 > 安装", 1, 100).orElseThrow();

        assertThat(result.nodes()).extracting(ChunkGraph.GraphNode::id)
                .contains("section|docA|指南 > 安装", "c1");
        verify(catalog, times(1)).findByHeadingPath(null, "指南 > 安装");
        verify(catalog, never()).findByHeadingPath("docA", "指南 > 安装");
    }

    @Test
    void alreadyResolvedChunkLinksAreNotResolvedAgainAtFrontier() {
        // F-5-11(b)：BFS 已解析 links 的 chunk，前沿补齐时不得再解析（重复工作 / 重复 ambiguous 告警）
        ChunkSummary linked = chunk("c1", "docA", "chunk", null, null, "0",
                "参见 [[b.md]]", "/data/notes/a.md", List.of("b.md"));
        ChunkSummary target = chunk("c2", "docB", "chunk", null, null, "0",
                "目标", "/data/notes/b.md", null);
        ChunkCatalog catalog = catalogOf(List.of(linked, target));

        try (org.mockito.MockedStatic<ChunkGraph> graph = org.mockito.Mockito.mockStatic(
                ChunkGraph.class, org.mockito.Mockito.CALLS_REAL_METHODS)) {
            ChunkGraph.BuildResult result = OnDemandGraphExpander.expandFromCatalog(
                    catalog, "c1", 1, 100).orElseThrow();

            assertThat(result.edges()).filteredOn(edge -> "links_to".equals(edge.type()))
                    .containsExactly(new ChunkGraph.GraphEdge("c1", "document:docB", "links_to"));
            // c1 在 BFS 展开时已解析；去掉 linksResolvedChunks 守卫后这里会变成 2
            graph.verify(() -> ChunkGraph.resolveLinks(eq("c1"), any(), any(), any(), any()),
                    times(1));
        }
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
