package com.smallrag.ragmcp.rag.graph;

import com.smallrag.ragmcp.rag.vectorstore.ChunkCatalog;
import com.smallrag.ragmcp.rag.vectorstore.ChunkSummary;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

/**
 * {@code rag.graph} 测试共用的 chunk / catalog 夹具。
 *
 * @author zjk
 */
final class GraphTestSupport {

    private GraphTestSupport() {
    }

    static ChunkSummary chunk(String pointId, String docId, String chunkType,
            String parentId, String parentIndex, String chunkIndex, String text,
            String sourcePath, List<String> links) {
        Map<String, Object> metadata = new LinkedHashMap<>();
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

    static List<ChunkSummary> sample() {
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

    /** 含标题、父子块与跨文档链接的样例，用于对照全量建图与按需 BFS。 */
    static List<ChunkSummary> graphSample() {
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

    static ChunkSummary withHeading(ChunkSummary chunk, String headingPath) {
        Map<String, Object> metadata = new LinkedHashMap<>(chunk.metadata());
        metadata.put("heading_path", headingPath);
        return new ChunkSummary(chunk.pointId(), chunk.text(), metadata);
    }

    /** 以固定列表模拟目录（findByParentId 与真实后端一致：会返回父块自身）。 */
    static ChunkCatalog catalogOf(List<ChunkSummary> chunks) {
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

    static List<ChunkGraph.GraphEdge> edgesOf(ChunkGraph.BuildResult result, String type) {
        return result.edges().stream().filter(edge -> type.equals(edge.type())).toList();
    }
}
