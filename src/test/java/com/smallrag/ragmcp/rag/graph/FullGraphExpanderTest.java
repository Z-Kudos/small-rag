package com.smallrag.ragmcp.rag.graph;

import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

import static com.smallrag.ragmcp.rag.graph.GraphTestSupport.chunk;
import static com.smallrag.ragmcp.rag.graph.GraphTestSupport.graphSample;
import static com.smallrag.ragmcp.rag.graph.GraphTestSupport.sample;
import static org.assertj.core.api.Assertions.assertThat;

/**
 * {@link FullGraphExpander} 单元测试：无向子图扩展与种子解析。
 *
 * @author zjk
 */
class FullGraphExpanderTest {

    @Test
    void resolveSeedFindsDocumentChunkAndSection() {
        ChunkGraph.BuildResult result = ChunkGraphBuilder.build(graphSample());

        assertThat(FullGraphExpander.resolveSeed(result, "docA")).isEqualTo("document:docA");
        assertThat(FullGraphExpander.resolveSeed(result, "doc:docA")).isEqualTo("document:docA");
        // F-5-9：前缀后的空白与按需路径同一口径（strip 后再拼接），不得产生 "document: docA"
        assertThat(FullGraphExpander.resolveSeed(result, "doc: docA")).isEqualTo("document:docA");
        assertThat(FullGraphExpander.resolveSeed(result, "指南 > 使用"))
                .isEqualTo("section|docA|指南 > 使用");
        // docA/docB 均有“指南 > 安装”：多文档同名标题不猜，返回 null（与 catalog 路径告警一致）
        assertThat(FullGraphExpander.resolveSeed(result, "指南 > 安装")).isNull();
        Optional<ChunkGraph.BuildResult> expanded = FullGraphExpander.expand(result, "docA", 1, 100);
        assertThat(expanded).isPresent();
        assertThat(expanded.get().nodes()).hasSizeGreaterThan(1);
    }

    @Test
    void expandFromSeedNeighborhood() {
        ChunkGraph.BuildResult result = ChunkGraphBuilder.build(sample());
        String parentPoint = com.smallrag.ragmcp.rag.vectorstore.PointIds.parentPointUuid("docA#p0").toString();

        Optional<ChunkGraph.BuildResult> expanded = FullGraphExpander.expand(result, parentPoint, 1, 100);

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
        ChunkGraph.BuildResult result = ChunkGraphBuilder.build(List.of(
                new com.smallrag.ragmcp.rag.vectorstore.ChunkSummary(UUID.randomUUID().toString(),
                        "正文片段", metadata)));

        assertThat(FullGraphExpander.resolveSeed(result, "指南 > 安装"))
                .isEqualTo("section|docA|指南 > 安装");
    }

    @Test
    void expandFiltersWarningsToVisitedChunks() {
        ChunkGraph.BuildResult result = ChunkGraphBuilder.build(List.of(
                chunk("x1", "docX", "chunk", null, null, "0", "X 篇", "/x/same.md", null),
                chunk("y1", "docY", "chunk", null, null, "0", "Y 篇", "/y/same.md", null),
                chunk("a1", "docA", "chunk", null, null, "0", "A 篇", "/data/a.md",
                        List.of("same.md"))));
        assertThat(result.warnings()).isNotEmpty();

        Optional<ChunkGraph.BuildResult> expanded = FullGraphExpander.expand(result, "doc:docX", 1, 100);

        assertThat(expanded).isPresent();
        assertThat(expanded.get().warnings()).isEmpty();
    }
}
