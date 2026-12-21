package com.smallrag.ragmcp.rag.graph;

import com.smallrag.ragmcp.rag.vectorstore.ChunkSummary;
import com.smallrag.ragmcp.rag.vectorstore.PointIds;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * 全量建图与检索命中图构造：{@link ChunkGraph#build} / {@link ChunkGraph#fromSearchHits} 的实现。
 *
 * <p>图模型记录与共享辅助方法在 {@link ChunkGraph}。
 *
 * @author zjk
 */
final class ChunkGraphBuilder {

    private ChunkGraphBuilder() {
    }

    /** 构建完整图：节点（文档/章节/chunk）与 contains/section/parent_of/links_to 边。 */
    static ChunkGraph.BuildResult build(List<ChunkSummary> chunks) {
        Map<String, ChunkGraph.GraphNode> nodes = new LinkedHashMap<>();
        List<ChunkGraph.GraphEdge> edges = new ArrayList<>();
        List<String> warnings = new ArrayList<>();

        // 1) 节点与 contains/section 边：文档 + 章节 + chunk
        List<ChunkSummary> ordered = ChunkGraph.orderedChunks(chunks);

        // 文档节点与 source_path → doc_id 映射（links_to 用）
        Map<String, String> docIdByPath = new LinkedHashMap<>();
        for (ChunkSummary chunk : ordered) {
            String docId = ChunkGraph.stringField(chunk.metadata(), "doc_id");
            if (docId == null) {
                continue;
            }
            String sourcePath = ChunkGraph.stringField(chunk.metadata(), "source_path");
            if (sourcePath != null && !sourcePath.isBlank()) {
                String normalizedPath = LinkResolver.normalize(LinkResolver.toPosix(sourcePath));
                String previous = docIdByPath.putIfAbsent(normalizedPath, docId);
                if (previous != null && !previous.equals(docId)) {
                    // 精确路径匹配只会有第一个文档；把冲突显式告警而不是静默丢链接
                    warnings.add("source_path_duplicate: path=" + normalizedPath
                            + " docs=[" + previous + ", " + docId + "]");
                }
            }
            putNode(nodes, ChunkGraph.chunkDocumentNode(docId, chunk.metadata()));
        }

        for (ChunkSummary chunk : ordered) {
            String docId = ChunkGraph.stringField(chunk.metadata(), "doc_id");
            if (docId == null) {
                continue;
            }
            String chunkType = ChunkGraph.stringField(chunk.metadata(), "chunk_type");
            String headingPath = ChunkGraph.stringField(chunk.metadata(), "heading_path");

            putNode(nodes, ChunkGraph.chunkNode(chunk, chunkType));
            edges.add(new ChunkGraph.GraphEdge(ChunkGraph.DOCUMENT_PREFIX + docId,
                    chunk.pointId(), "contains"));
            if (headingPath != null && !headingPath.isBlank()) {
                String sectionId = ChunkGraph.sectionId(docId, headingPath);
                putNode(nodes, ChunkGraph.sectionNode(sectionId, docId, headingPath, chunk.metadata()));
                edges.add(new ChunkGraph.GraphEdge(sectionId, chunk.pointId(), "section"));
            }
        }

        // 2) parent_of：父块 point → 子块 point（两端的节点必须都存在）
        for (ChunkSummary chunk : ordered) {
            String parentId = ChunkGraph.stringField(chunk.metadata(), "parent_id");
            if (parentId == null || parentId.isBlank()) {
                continue;
            }
            String childType = ChunkGraph.stringField(chunk.metadata(), "chunk_type");
            if (!"child".equals(childType) && !"chunk".equals(childType)) {
                continue;
            }
            String parentPointId = PointIds.parentPointUuid(parentId).toString();
            if (nodes.containsKey(parentPointId)) {
                edges.add(new ChunkGraph.GraphEdge(parentPointId, chunk.pointId(), "parent_of"));
            }
        }

        // 3) links_to：links 指向的外部文档（零命中/ambiguous 记入 warnings）
        for (ChunkSummary chunk : ordered) {
            List<String> links = ChunkGraph.linksMeta(chunk.metadata());
            if (links.isEmpty()) {
                continue;
            }
            String currentSource = ChunkGraph.stringField(chunk.metadata(), "source_path");
            for (ChunkGraph.ResolvedLink link : ChunkGraph.resolveLinks(chunk.pointId(), currentSource, links,
                    docIdByPath, warnings)) {
                edges.add(link.edge());
            }
        }

        return new ChunkGraph.BuildResult(nodes.values().stream().toList(),
                new ArrayList<>(new LinkedHashSet<>(edges)),
                new ArrayList<>(new LinkedHashSet<>(warnings)));
    }

    /** 由检索命中构造轻量结构图（节点：chunk/document/section，边：contains/section）。 */
    static Map<String, Object> fromSearchHits(List<Map<String, Object>> hits) {
        Map<String, Object> graph = new LinkedHashMap<>();
        List<Map<String, Object>> nodes = new ArrayList<>();
        List<Map<String, Object>> edges = new ArrayList<>();
        Set<String> seen = new LinkedHashSet<>();
        Set<String> seenEdges = new LinkedHashSet<>();
        for (Map<String, Object> hit : hits) {
            Map<String, Object> metadata = hitMetadata(hit);
            if (metadata == null) {
                continue;
            }
            Object idValue = hit.get("id");
            if (idValue == null) {
                // 无 id 的命中无法建节点：不得落成字面量 "null"
                continue;
            }
            String id = String.valueOf(idValue);
            String docId = Objects.toString(metadata.get("doc_id"), "");
            Map<String, Object> chunkNode = new LinkedHashMap<>();
            chunkNode.put("id", id);
            chunkNode.put("type", "chunk");
            chunkNode.put("doc_id", docId);
            if (metadata.get("heading_path") != null) {
                chunkNode.put("heading_path", metadata.get("heading_path"));
            }
            if (metadata.get("parent_id") != null) {
                chunkNode.put("parent_id", metadata.get("parent_id"));
            }
            Object hitText = hit.get("text");
            // F-5-10：与 chunkNode 同走默认 snippet（统一 MAX_LABEL），不再单独 120
            chunkNode.put("label", ChunkGraph.snippet(hitText == null ? null : hitText.toString()));
            putNode(nodes, seen, chunkNode);
            if (!docId.isBlank()) {
                String docNodeId = ChunkGraph.DOCUMENT_PREFIX + docId;
                putNode(nodes, seen, Map.of("id", docNodeId, "type", "document", "doc_id", docId));
                addEdge(edges, seenEdges, docNodeId, id, "contains");
                String heading = ChunkGraph.stringField(metadata, "heading_path");
                if (heading != null) {
                    String sectionId = ChunkGraph.sectionId(docId, heading);
                    putNode(nodes, seen, Map.of("id", sectionId, "type", "section",
                            "doc_id", docId, "heading_path", heading));
                    addEdge(edges, seenEdges, sectionId, id, "section");
                }
            }
        }
        graph.put("nodes", nodes);
        graph.put("edges", edges);
        return graph;
    }

    private static void putNode(Map<String, ChunkGraph.GraphNode> nodes, ChunkGraph.GraphNode node) {
        nodes.putIfAbsent(node.id(), node);
    }

    private static void putNode(List<Map<String, Object>> nodes, Set<String> seen, Map<String, Object> node) {
        String id = String.valueOf(node.get("id"));
        if (seen.add(id)) {
            nodes.add(node);
        }
    }

    /** 按 from|to|type 去重：重复命中不得让同一条边出现多次。 */
    private static void addEdge(List<Map<String, Object>> edges, Set<String> seenEdges,
            String from, String to, String type) {
        if (seenEdges.add(from + "|" + to + "|" + type)) {
            edges.add(Map.of("from", from, "to", to, "type", type));
        }
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> hitMetadata(Map<String, Object> hit) {
        Object metadata = hit.get("metadata");
        return metadata instanceof Map ? (Map<String, Object>) metadata : null;
    }
}
