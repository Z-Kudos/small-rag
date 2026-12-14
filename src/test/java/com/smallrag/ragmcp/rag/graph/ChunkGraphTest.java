package com.smallrag.ragmcp.rag.graph;

import com.smallrag.ragmcp.rag.vectorstore.ChunkCatalog;
import com.smallrag.ragmcp.rag.vectorstore.ChunkSummary;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * {@link ChunkGraph} 的单元测试：建图、子图扩展、种子解析。
 *
 * @author zjk
 */
class ChunkGraphTest {

    private static ChunkSummary chunk(String pointId, String docId, String chunkType,
            String parentId, String parentIndex, String chunkIndex, String text,
            String sourcePath, List<String> links) {
        Map<String, Object> metadata = new java.util.LinkedHashMap<>();
        metadata.put("doc_id", docId);
        metadata.put("chunk_type", chunkType);
        if (parentId != null) {
            metadata.put("parent_id", parentId);
        }
        if (parentIndex != null) {
            metadata.put("parent_index", parentIndex);
        }
        if (chunkIndex != null) {
            metadata.put("chunk_index", chunkIndex);
        }
        metadata.put("source_path", sourcePath);
        if (links != null) {
            metadata.put("links", links);
        }
        return new ChunkSummary(pointId, text, metadata);
    }

    private static List<ChunkSummary> sample() {
        UUID parentPoint = com.smallrag.ragmcp.rag.vectorstore.PointIds.parentPointUuid("docA#p0");
        UUID child1 = UUID.randomUUID();
        UUID child2 = UUID.randomUUID();
        return List.of(
                chunk(parentPoint.toString(), "docA", "parent", "docA#p0", "0", null,
                        "父块正文", "/data/notes/a.md", null),
                chunk(child1.toString(), "docA", "child", "docA#p0", "0", "0",
                        "子块一，参见 [[b.md]]", "/data/notes/a.md", List.of("b.md")),
                chunk(child2.toString(), "docA", "child", "docA#p0", "0", "1",
                        "子块二", "/data/notes/a.md", null),
                chunk(UUID.randomUUID().toString(), "docB", "chunk", null, null, "0",
                        "另一篇文档", "/data/notes/b.md", null));
    }

    @Test
    void buildsDocumentChunkSectionAndParentEdges() {
        ChunkGraph.BuildResult result = ChunkGraph.build(graphSample());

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
        ChunkGraph.BuildResult result = ChunkGraph.build(sample());

        assertThat(result.edges()).filteredOn(edge -> "links_to".equals(edge.type()))
                .hasSize(1);
        assertThat(result.edges().stream()
                .filter(edge -> "links_to".equals(edge.type()))
                .findFirst().orElseThrow().to()).isEqualTo("document:docB");
    }

    @Test
    void resolveSeedFindsDocumentChunkAndSection() {
        ChunkGraph.BuildResult result = ChunkGraph.build(graphSample());

        assertThat(ChunkGraph.resolveSeed(result, "docA")).isEqualTo("document:docA");
        assertThat(ChunkGraph.resolveSeed(result, "doc:docA")).isEqualTo("document:docA");
        assertThat(ChunkGraph.resolveSeed(result, "指南 > 使用"))
                .isEqualTo("section|docA|指南 > 使用");
        // docA/docB 均有“指南 > 安装”：多文档同名标题不猜，返回 null（与 catalog 路径告警一致）
        assertThat(ChunkGraph.resolveSeed(result, "指南 > 安装")).isNull();
        Optional<ChunkGraph.BuildResult> expanded = ChunkGraph.expand(result, "docA", 1, 100);
        assertThat(expanded).isPresent();
        assertThat(expanded.get().nodes()).hasSizeGreaterThan(1);
    }

    @Test
    void expandFromSeedNeighborhood() {
        ChunkGraph.BuildResult result = ChunkGraph.build(sample());
        String parentPoint = com.smallrag.ragmcp.rag.vectorstore.PointIds.parentPointUuid("docA#p0").toString();

        Optional<ChunkGraph.BuildResult> expanded = ChunkGraph.expand(result, parentPoint, 1, 100);

        assertThat(expanded).isPresent();
        assertThat(expanded.get().nodes()).extracting(ChunkGraph.GraphNode::id)
                .contains(parentPoint);
    }

    @Test
    void bareHeadingPathSeedResolvesToSection() {
        Map<String, Object> metadata = new java.util.LinkedHashMap<>(Map.of(
                "doc_id", "docA",
                "chunk_type", "chunk",
                "chunk_index", 0,
                "heading_path", "指南 > 安装",
                "source_path", "/data/notes/a.md"));
        ChunkGraph.BuildResult result = ChunkGraph.build(List.of(
                new ChunkSummary(UUID.randomUUID().toString(), "正文片段", metadata)));

        assertThat(ChunkGraph.resolveSeed(result, "指南 > 安装"))
                .isEqualTo("section|docA|指南 > 安装");
    }

    @Test
    void duplicateLinksProduceSingleEdge() {
        ChunkGraph.BuildResult result = ChunkGraph.build(List.of(
                chunk("c1", "docA", "chunk", null, null, "0", "正文", "/data/notes/a.md",
                        List.of("b.md", "b.md")),
                chunk("c2", "docB", "chunk", null, null, "0", "另一篇", "/data/notes/b.md", null)));

        assertThat(result.edges()).filteredOn(edge -> "links_to".equals(edge.type()))
                .hasSize(1);
    }

    @Test
    void duplicateSourcePathIsReportedAsWarning() {
        ChunkGraph.BuildResult result = ChunkGraph.build(List.of(
                chunk("c1", "docA", "chunk", null, null, "0", "A 篇", "/data/notes/a.md", null),
                chunk("c2", "docB", "chunk", null, null, "0", "B 篇", "/data/notes/a.md", null)));

        // 精确路径只能指向一个文档：另一个文档的链接会被静默丢失，必须告警
        assertThat(result.warnings()).anySatisfy(warning -> {
            assertThat(warning).startsWith("source_path_duplicate:");
            assertThat(warning).contains("docA").contains("docB");
        });
    }

    @Test
    void expandFiltersWarningsToVisitedChunks() {
        ChunkGraph.BuildResult result = ChunkGraph.build(List.of(
                chunk("x1", "docX", "chunk", null, null, "0", "X 篇", "/x/same.md", null),
                chunk("y1", "docY", "chunk", null, null, "0", "Y 篇", "/y/same.md", null),
                chunk("a1", "docA", "chunk", null, null, "0", "A 篇", "/data/a.md",
                        List.of("same.md"))));
        assertThat(result.warnings()).isNotEmpty();

        Optional<ChunkGraph.BuildResult> expanded = ChunkGraph.expand(result, "doc:docX", 1, 100);

        assertThat(expanded).isPresent();
        assertThat(expanded.get().warnings()).isEmpty();
    }

    @Test
    void expandFromCatalogMatchesFullBuildForDocumentSeed() {
        List<ChunkSummary> chunks = graphSample();
        ChunkGraph.BuildResult full = ChunkGraph.build(chunks);

        ChunkGraph.BuildResult fromFull = ChunkGraph.expand(full, "doc:docA", 2, 100).orElseThrow();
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

        ChunkGraph.BuildResult fromFull = ChunkGraph.expand(full, "doc:docA", 1, 100).orElseThrow();
        ChunkGraph.BuildResult fromCatalog =
                ChunkGraph.expandFromCatalog(catalogOf(chunks), "doc:docA", 1, 100).orElseThrow();

        // a1 在 depth=1 是 frontier 不再展开，但链接两端（a1 与 document:docA）都已访问：
        // 诱导子图有的 links_to 边，按需路径也必须补上
        assertThat(edgesOf(fromFull, "links_to")).hasSize(1);
        assertThat(edgesOf(fromCatalog, "links_to"))
                .containsExactlyInAnyOrderElementsOf(edgesOf(fromFull, "links_to"));
    }

    @Test
    void linksAmbiguousWarningIsIdenticalForBuildAndCatalogExpansion() {
        List<ChunkSummary> chunks = List.of(
                chunk("a1", "docA", "chunk", null, null, "0", "A 篇", "/data/a.md", List.of("same.md")),
                chunk("x1", "docX", "chunk", null, null, "0", "X 篇", "/x/same.md", null),
                chunk("y1", "docY", "chunk", null, null, "0", "Y 篇", "/y/same.md", null));

        ChunkGraph.BuildResult full = ChunkGraph.build(chunks);
        ChunkGraph.BuildResult fromCatalog =
                ChunkGraph.expandFromCatalog(catalogOf(chunks), "doc:docA", 2, 100).orElseThrow();

        // 两个入口共用同一解析助手，warning 文本必须逐字一致（filterWarnings 依赖该格式）
        String expected = "links_ambiguous: chunk=a1 target=same.md candidates=[docX, docY]";
        assertThat(full.warnings()).containsExactly(expected);
        assertThat(fromCatalog.warnings()).containsExactly(expected);
    }

    @Test
    void expandFromCatalogClampsDepthAndRespectsNodeLimit() {
        List<ChunkSummary> chunks = graphSample();

        ChunkGraph.BuildResult depth0 =
                ChunkGraph.expandFromCatalog(catalogOf(chunks), "doc:docA", 0, 100).orElseThrow();
        assertThat(depth0.nodes()).extracting(ChunkGraph.GraphNode::id)
                .containsExactly("document:docA");
        assertThat(depth0.edges()).isEmpty();

        // depth 超出 0..2 时钳制：99 与 2 结果一致
        ChunkGraph.BuildResult depth2 =
                ChunkGraph.expandFromCatalog(catalogOf(chunks), "doc:docA", 2, 100).orElseThrow();
        ChunkGraph.BuildResult depth99 =
                ChunkGraph.expandFromCatalog(catalogOf(chunks), "doc:docA", 99, 100).orElseThrow();
        assertThat(depth99.nodes()).extracting(ChunkGraph.GraphNode::id)
                .containsExactlyElementsOf(
                        depth2.nodes().stream().map(ChunkGraph.GraphNode::id).toList());

        // limit 截断节点，且边不得引用被截掉的节点
        ChunkGraph.BuildResult limited =
                ChunkGraph.expandFromCatalog(catalogOf(chunks), "doc:docA", 2, 2).orElseThrow();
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
        Optional<ChunkGraph.BuildResult> result = ChunkGraph.expandFromCatalog(
                catalogOf(graphSample()), UUID.randomUUID().toString(), 1, 100);

        assertThat(result).isEmpty();
    }

    @Test
    void expandFromCatalogResolvesSectionSeed() {
        String parentPoint = com.smallrag.ragmcp.rag.vectorstore.PointIds.parentPointUuid("docA#p0").toString();

        Optional<ChunkGraph.BuildResult> result = ChunkGraph.expandFromCatalog(
                catalogOf(graphSample()), "section|docA|指南 > 安装", 1, 100);

        assertThat(result).isPresent();
        assertThat(result.get().nodes()).extracting(ChunkGraph.GraphNode::id)
                .contains("section|docA|指南 > 安装", parentPoint);
    }

    @Test
    void expandFromCatalogResolvesBareHeadingAndWarnsWhenAmbiguous() {
        Optional<ChunkGraph.BuildResult> result = ChunkGraph.expandFromCatalog(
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
                ChunkGraph.expandFromCatalog(catalogOf(chunks), "安装", 0, 100);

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

        Optional<ChunkGraph.BuildResult> result = ChunkGraph.expandFromCatalog(catalog, "c1", 2, 100);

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
                ChunkGraph.expandFromCatalog(catalog, "doc:docA", 2, 100);

        assertThat(result).isPresent();
        verify(catalog, org.mockito.Mockito.times(1)).listChunks("docA");
    }

    @Test
    void expandFromCatalogKeepsFrontierParentEdgesAtDepthOne() {
        List<ChunkSummary> chunks = graphSample();
        ChunkGraph.BuildResult full = ChunkGraph.build(chunks);

        ChunkGraph.BuildResult fromFull = ChunkGraph.expand(full, "doc:docA", 1, 100).orElseThrow();
        ChunkGraph.BuildResult fromCatalog =
                ChunkGraph.expandFromCatalog(catalogOf(chunks), "doc:docA", 1, 100).orElseThrow();

        // depth=1 时 chunk 处于 frontier 不再展开，父块 ↔ 子块的边仍需与诱导子图一致
        assertThat(edgesOf(fromCatalog, "parent_of"))
                .containsExactlyInAnyOrderElementsOf(edgesOf(fromFull, "parent_of"));
    }

    @Test
    void fromSearchHitsBuildsChunkDocumentAndSectionNodes() {
        Map<String, Object> hit = new java.util.LinkedHashMap<>();
        hit.put("id", "point-1");
        hit.put("text", "正文片段");
        hit.put("metadata", Map.of("doc_id", "docA", "heading_path", "指南 > 安装", "parent_id", "docA#p0"));

        Map<String, Object> graph = ChunkGraph.fromSearchHits(List.of(hit));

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

        Map<String, Object> graph = ChunkGraph.fromSearchHits(List.of(hit));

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

        Map<String, Object> graph = ChunkGraph.fromSearchHits(List.of(hit1, hit1, hit2));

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
        // 前 240 个字符全是空白：先按 2×120 截断再归一化会得到空 label 并丢掉后续正文
        String text = " ".repeat(300) + "正文";
        Map<String, Object> hit = Map.of("id", "p1", "text", text,
                "metadata", Map.of("doc_id", "docA"));

        Map<String, Object> graph = ChunkGraph.fromSearchHits(List.of(hit));

        @SuppressWarnings("unchecked")
        List<Map<String, Object>> nodes = (List<Map<String, Object>>) graph.get("nodes");
        assertThat(nodes.get(0)).containsEntry("label", "正文");
    }

    @Test
    void fromSearchHitsSnippetDoesNotSplitSurrogatePair() {
        // 第 120 个 UTF-16 单元正好落在 emoji 的低代理上
        String text = "a".repeat(119) + "😀" + "tail";
        Map<String, Object> hit = Map.of("id", "p1", "text", text,
                "metadata", Map.of("doc_id", "docA"));

        Map<String, Object> graph = ChunkGraph.fromSearchHits(List.of(hit));

        @SuppressWarnings("unchecked")
        List<Map<String, Object>> nodes = (List<Map<String, Object>>) graph.get("nodes");
        String label = String.valueOf(nodes.get(0).get("label"));
        assertThat(label).isEqualTo("a".repeat(119) + "…");
        assertThat(label).doesNotContain("\uD83D");
    }

    @Test
    void expandFromCatalogMatchesFullBuildExceptReverseLinksTo() {
        List<ChunkSummary> chunks = graphSample();
        ChunkGraph.BuildResult full = ChunkGraph.build(chunks);
        String docBChunk = chunks.get(3).pointId();
        String docAChildWithLink = chunks.get(1).pointId();

        // 以链接目标文档的 chunk 为种子：只有全量 expand 的无向邻接能反向到达链接源 chunk
        ChunkGraph.BuildResult fromFull =
                ChunkGraph.expand(full, "chunk:" + docBChunk, 2, 100).orElseThrow();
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

    @Test
    void expandFromCatalogQueriesSectionChunksOnce() {
        ChunkCatalog catalog = mock(ChunkCatalog.class);
        ChunkSummary chunk = withHeading(chunk("c1", "docA", "chunk", null, null, "0",
                "正文", "/data/notes/a.md", null), "安装");
        when(catalog.findByHeadingPath("docA", "安装")).thenReturn(List.of(chunk));

        Optional<ChunkGraph.BuildResult> result =
                ChunkGraph.expandFromCatalog(catalog, "section|docA|安装", 1, 100);

        // 种子已取过的标题片段在 BFS 展开 section 节点时必须复用，不再查一次目录
        assertThat(result).isPresent();
        verify(catalog, org.mockito.Mockito.times(1)).findByHeadingPath("docA", "安装");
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

        Map<String, Object> graph = ChunkGraph.fromSearchHits(List.of(noId, nullDocId));

        @SuppressWarnings("unchecked")
        List<Map<String, Object>> nodes = (List<Map<String, Object>>) graph.get("nodes");
        // null 不得变成字面量 "null" 节点：无 id 的命中直接跳过，doc_id 为 null 时不建文档节点
        assertThat(nodes).extracting(node -> node.get("id")).containsExactly("p1");
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> edges = (List<Map<String, Object>>) graph.get("edges");
        assertThat(edges).isEmpty();
    }

    private static List<ChunkGraph.GraphEdge> edgesOf(ChunkGraph.BuildResult result, String type) {
        return result.edges().stream().filter(edge -> type.equals(edge.type())).toList();
    }

    private static ChunkSummary withHeading(ChunkSummary chunk, String headingPath) {
        Map<String, Object> metadata = new java.util.LinkedHashMap<>(chunk.metadata());
        metadata.put("heading_path", headingPath);
        return new ChunkSummary(chunk.pointId(), chunk.text(), metadata);
    }

    /** 含标题、父子块与跨文档链接的样例，用于对照全量建图与按需 BFS。 */
    private static List<ChunkSummary> graphSample() {
        String parentPoint = com.smallrag.ragmcp.rag.vectorstore.PointIds.parentPointUuid("docA#p0").toString();
        return List.of(
                withHeading(chunk(parentPoint, "docA", "parent", "docA#p0", "0", null,
                        "父块正文", "/data/notes/a.md", null), "指南 > 安装"),
                withHeading(chunk(UUID.randomUUID().toString(), "docA", "child", "docA#p0", "0", "0",
                        "子块一，参见 [[b.md]]", "/data/notes/a.md", List.of("b.md")), "指南 > 安装"),
                withHeading(chunk(UUID.randomUUID().toString(), "docA", "child", "docA#p0", "0", "1",
                        "子块二", "/data/notes/a.md", null), "指南 > 使用"),
                withHeading(chunk(UUID.randomUUID().toString(), "docB", "chunk", null, null, "0",
                        "另一篇文档", "/data/notes/b.md", null), "指南 > 安装"));
    }

    /** 以固定列表模拟目录（findByParentId 与真实后端一致：会返回父块自身）。 */
    private static ChunkCatalog catalogOf(List<ChunkSummary> chunks) {
        return new ChunkCatalog() {
            @Override
            public List<ChunkSummary> listChunks(String docId) {
                if (docId == null || docId.isBlank()) {
                    return chunks;
                }
                return chunks.stream()
                        .filter(chunk -> docId.equals(chunk.metadata().get("doc_id")))
                        .toList();
            }

            @Override
            public Optional<ChunkSummary> findByPointId(String pointId) {
                return chunks.stream().filter(chunk -> chunk.pointId().equals(pointId)).findFirst();
            }

            @Override
            public List<ChunkSummary> findByParentId(String parentId) {
                return chunks.stream()
                        .filter(chunk -> parentId.equals(chunk.metadata().get("parent_id")))
                        .toList();
            }

            @Override
            public List<ChunkSummary> findByHeadingPath(String docId, String headingPath) {
                return chunks.stream()
                        .filter(chunk -> (docId == null || docId.equals(chunk.metadata().get("doc_id")))
                                && headingPath.equals(chunk.metadata().get("heading_path")))
                        .toList();
            }
        };
    }
}
