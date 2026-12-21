package com.smallrag.ragmcp.rag.graph;

import com.smallrag.ragmcp.rag.vectorstore.ChunkCatalog;
import com.smallrag.ragmcp.rag.vectorstore.ChunkSummary;
import com.smallrag.ragmcp.rag.vectorstore.PointIds;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.function.Supplier;

/**
 * 按需从 catalog 扩展子图：{@link ChunkGraph#expandFromCatalog} 的实现。
 *
 * <p>只向 catalog 查询真正访问到的节点，不预先构建全库图；深度/上限语义与
 * 全量图 oracle（测试源集 FullGraphExpander）一致（depth 钳制 0..2，limit 至少 1）。links_to 只顺正向，
 * 不反向遍历（与全量图的无向扩展的唯一差异）。
 *
 * @author zjk
 */
final class OnDemandGraphExpander {

    private OnDemandGraphExpander() {
    }

    /** 种子解析 + BFS 扩展 + frontier 边补齐；返回与全量图一致的诱导子图。 */
    static Optional<ChunkGraph.BuildResult> expandFromCatalog(ChunkCatalog catalog, String seed,
            int depth, int limit) {
        int effectiveDepth = Math.max(0, Math.min(ChunkGraph.MAX_DEPTH, depth));
        int maxNodes = Math.max(1, limit);
        String trimmed = seed == null ? "" : seed.strip();
        if (trimmed.isEmpty()) {
            return Optional.empty();
        }
        List<String> warnings = new ArrayList<>();
        Map<String, ChunkSummary> summaries = new LinkedHashMap<>();
        Map<String, List<ChunkSummary>> docChunks = new LinkedHashMap<>();
        Map<String, List<ChunkSummary>> sectionChunks = new LinkedHashMap<>();
        ChunkGraph.GraphNode start;
        // F-5-9：前缀语法走 ChunkGraph.parseSeed 单一来源（与 oracle 同一 strip 口径）
        ChunkGraph.ParsedSeed parsedSeed = ChunkGraph.parseSeed(trimmed);
        if (parsedSeed.kind() == ChunkGraph.SeedKind.CHUNK) {
            start = chunkSeed(catalog, summaries, parsedSeed.value());
        } else if (parsedSeed.kind() == ChunkGraph.SeedKind.DOCUMENT) {
            start = documentSeed(catalog, parsedSeed.value(), docChunks);
        } else if (parsedSeed.kind() == ChunkGraph.SeedKind.SECTION) {
            String[] parts = parsedSeed.value().split("\\|", 3);
            start = parts.length == 3
                    ? sectionSeed(catalog, sectionChunks, parts[1], parts[2]) : null;
        } else if (trimmed.contains(ChunkGraph.HEADING_SEPARATOR)) {
            start = bareHeadingSeed(catalog, trimmed, warnings, sectionChunks);
        } else {
            start = chunkSeed(catalog, summaries, trimmed);
            if (start == null) {
                start = documentSeed(catalog, trimmed, docChunks);
            }
            if (start == null) {
                // 单级标题（无 " > "）在 point/document 均未命中后按 heading 兜底
                start = bareHeadingSeed(catalog, trimmed, warnings, sectionChunks);
            }
        }
        if (start == null) {
            return Optional.empty();
        }

        Map<String, ChunkGraph.GraphNode> nodes = new LinkedHashMap<>();
        Set<ChunkGraph.GraphEdge> edges = new LinkedHashSet<>();
        // F-5-11(b)：BFS 已解析过 links 的 chunk，前沿补齐时不再重复解析（避免重复工作与告警）
        Set<String> linksResolvedChunks = new LinkedHashSet<>();
        Deque<Map.Entry<String, Integer>> queue = new ArrayDeque<>();
        Supplier<Map<String, String>> docIdByPath =
                new Lazy<>(() -> sourcePathsByDocId(catalog, warnings));
        nodes.put(start.id(), start);
        queue.add(Map.entry(start.id(), 0));
        while (!queue.isEmpty() && nodes.size() < maxNodes) {
            Map.Entry<String, Integer> head = queue.poll();
            int level = head.getValue();
            if (level >= effectiveDepth) {
                continue;
            }
            ChunkGraph.GraphNode current = nodes.get(head.getKey());
            if (current == null) {
                continue;
            }
            for (Neighbor neighbor : neighbors(current, catalog, summaries, docChunks, sectionChunks,
                    docIdByPath, warnings, linksResolvedChunks)) {
                edges.add(neighbor.edge());
                if (nodes.size() >= maxNodes || nodes.containsKey(neighbor.node().id())) {
                    continue;
                }
                nodes.put(neighbor.node().id(), neighbor.node());
                queue.add(Map.entry(neighbor.node().id(), level + 1));
            }
        }
        // 与 expand() 的诱导子图对齐：补齐已访问节点之间未在 BFS 中走过的边
        addFrontierEdges(edges, nodes, summaries, docIdByPath, warnings, linksResolvedChunks);
        List<ChunkGraph.GraphEdge> keptEdges = edges.stream()
                .filter(edge -> nodes.containsKey(edge.from()) && nodes.containsKey(edge.to()))
                .toList();
        return Optional.of(new ChunkGraph.BuildResult(new ArrayList<>(nodes.values()), keptEdges,
                new ArrayList<>(new LinkedHashSet<>(ChunkGraph.filterWarnings(warnings, nodes.keySet())))));
    }

    private static ChunkGraph.GraphNode chunkSeed(ChunkCatalog catalog, Map<String, ChunkSummary> summaries,
            String pointId) {
        if (pointId == null || pointId.isBlank()) {
            return null;
        }
        Optional<ChunkSummary> found = catalog.findByPointId(pointId);
        if (found.isEmpty()) {
            return null;
        }
        ChunkSummary chunk = found.get();
        summaries.put(chunk.pointId(), chunk);
        return ChunkGraph.chunkNode(chunk, ChunkGraph.stringField(chunk.metadata(), "chunk_type"));
    }

    private static ChunkGraph.GraphNode documentSeed(ChunkCatalog catalog, String docId,
            Map<String, List<ChunkSummary>> docChunks) {
        if (docId == null || docId.isBlank()) {
            return null;
        }
        List<ChunkSummary> chunks = ChunkGraph.orderedChunks(catalog.listChunks(docId));
        if (chunks.isEmpty()) {
            return null;
        }
        // 缓存种子查询结果：BFS 展开文档节点时不再重复查询同一文档
        docChunks.put(docId, chunks);
        return ChunkGraph.chunkDocumentNode(docId, chunks.get(0).metadata());
    }

    private static ChunkGraph.GraphNode sectionSeed(ChunkCatalog catalog,
            Map<String, List<ChunkSummary>> sectionChunks, String docId, String headingPath) {
        List<ChunkSummary> chunks = sectionChunks(catalog, sectionChunks, docId, headingPath);
        if (chunks.isEmpty()) {
            return null;
        }
        return ChunkGraph.sectionNode(ChunkGraph.sectionId(docId, headingPath), docId, headingPath,
                chunks.get(0).metadata());
    }

    /** 同一 (docId, headingPath) 的片段在一次 expand 内只查询一次：种子与 BFS 展开共用。 */
    private static List<ChunkSummary> sectionChunks(ChunkCatalog catalog,
            Map<String, List<ChunkSummary>> cache, String docId, String headingPath) {
        return cache.computeIfAbsent(ChunkGraph.sectionId(docId, headingPath),
                id -> ChunkGraph.orderedChunks(catalog.findByHeadingPath(docId, headingPath)));
    }

    /**
     * 裸 heading_path：经跨文档 heading 查询解析（{@code findByHeadingPath(null, ...)}）；
     * 多文档命中时取首个文档并记 warning。
     */
    private static ChunkGraph.GraphNode bareHeadingSeed(ChunkCatalog catalog, String headingPath,
            List<String> warnings, Map<String, List<ChunkSummary>> sectionChunks) {
        if (headingPath == null || headingPath.isBlank()) {
            return null;
        }
        Map<String, ChunkSummary> firstByDoc = new LinkedHashMap<>();
        List<ChunkSummary> hits = catalog.findByHeadingPath(null, headingPath);
        for (ChunkSummary chunk : hits) {
            String docId = ChunkGraph.stringField(chunk.metadata(), "doc_id");
            if (docId != null) {
                firstByDoc.putIfAbsent(docId, chunk);
            }
        }
        if (firstByDoc.isEmpty()) {
            return null;
        }
        if (firstByDoc.size() > 1) {
            warnings.add("heading_ambiguous: heading=" + headingPath
                    + " candidates=" + firstByDoc.keySet());
        }
        Map.Entry<String, ChunkSummary> first = firstByDoc.entrySet().iterator().next();
        // F-5-11(c)：已查到的命中按文档过滤后写入 sectionChunks 缓存，depth>=1 展开该
        // section 时直接复用，不再以 (docId, headingPath) 重复查询目录
        String firstDocId = first.getKey();
        List<ChunkSummary> firstDocChunks = hits.stream()
                .filter(chunk -> firstDocId.equals(ChunkGraph.stringField(chunk.metadata(), "doc_id")))
                .toList();
        sectionChunks.putIfAbsent(ChunkGraph.sectionId(firstDocId, headingPath),
                ChunkGraph.orderedChunks(firstDocChunks));
        return ChunkGraph.sectionNode(ChunkGraph.sectionId(firstDocId, headingPath), firstDocId,
                headingPath, first.getValue().metadata());
    }

    /** BFS 单步邻接：返回邻居节点与其规范化边（from 固定为图语义上的起点）。 */
    private static List<Neighbor> neighbors(ChunkGraph.GraphNode node, ChunkCatalog catalog,
            Map<String, ChunkSummary> summaries, Map<String, List<ChunkSummary>> docChunks,
            Map<String, List<ChunkSummary>> sectionChunks,
            Supplier<Map<String, String>> docIdByPath, List<String> warnings,
            Set<String> linksResolvedChunks) {
        return switch (node.type()) {
            case "document" -> documentNeighbors(node, catalog, summaries, docChunks);
            case "section" -> sectionNeighbors(node, catalog, summaries, sectionChunks);
            case "chunk" -> chunkNeighbors(node, catalog, summaries, docChunks, docIdByPath,
                    warnings, linksResolvedChunks);
            default -> List.of();
        };
    }

    private static List<Neighbor> documentNeighbors(ChunkGraph.GraphNode node, ChunkCatalog catalog,
            Map<String, ChunkSummary> summaries, Map<String, List<ChunkSummary>> docChunks) {
        List<Neighbor> neighbors = new ArrayList<>();
        String docId = ChunkGraph.stringField(node.attrs(), "doc_id");
        if (docId == null) {
            return neighbors;
        }
        List<ChunkSummary> chunks = docChunks.computeIfAbsent(docId,
                id -> ChunkGraph.orderedChunks(catalog.listChunks(id)));
        for (ChunkSummary chunk : chunks) {
            ChunkGraph.GraphNode chunkNode = ChunkGraph.chunkNode(chunk,
                    ChunkGraph.stringField(chunk.metadata(), "chunk_type"));
            summaries.putIfAbsent(chunk.pointId(), chunk);
            neighbors.add(new Neighbor(chunkNode, new ChunkGraph.GraphEdge(node.id(), chunkNode.id(),
                    "contains")));
        }
        return neighbors;
    }

    private static List<Neighbor> sectionNeighbors(ChunkGraph.GraphNode node, ChunkCatalog catalog,
            Map<String, ChunkSummary> summaries, Map<String, List<ChunkSummary>> sectionChunks) {
        List<Neighbor> neighbors = new ArrayList<>();
        String docId = ChunkGraph.stringField(node.attrs(), "doc_id");
        String headingPath = ChunkGraph.stringField(node.attrs(), "heading_path");
        if (docId == null || headingPath == null) {
            return neighbors;
        }
        for (ChunkSummary chunk : sectionChunks(catalog, sectionChunks, docId, headingPath)) {
            ChunkGraph.GraphNode chunkNode = ChunkGraph.chunkNode(chunk,
                    ChunkGraph.stringField(chunk.metadata(), "chunk_type"));
            summaries.putIfAbsent(chunk.pointId(), chunk);
            neighbors.add(new Neighbor(chunkNode, new ChunkGraph.GraphEdge(node.id(), chunkNode.id(),
                    "section")));
        }
        return neighbors;
    }

    private static List<Neighbor> chunkNeighbors(ChunkGraph.GraphNode node, ChunkCatalog catalog,
            Map<String, ChunkSummary> summaries, Map<String, List<ChunkSummary>> docChunks,
            Supplier<Map<String, String>> docIdByPath, List<String> warnings,
            Set<String> linksResolvedChunks) {
        List<Neighbor> neighbors = new ArrayList<>();
        ChunkSummary chunk = summaries.get(node.id());
        if (chunk == null) {
            return neighbors;
        }
        Map<String, Object> metadata = chunk.metadata();
        String docId = ChunkGraph.stringField(metadata, "doc_id");
        if (docId != null) {
            ChunkGraph.GraphNode document = ChunkGraph.chunkDocumentNode(docId, metadata);
            neighbors.add(new Neighbor(document,
                    new ChunkGraph.GraphEdge(document.id(), node.id(), "contains")));
        }
        String headingPath = ChunkGraph.stringField(metadata, "heading_path");
        if (docId != null && headingPath != null) {
            String sectionId = ChunkGraph.sectionId(docId, headingPath);
            ChunkGraph.GraphNode section = ChunkGraph.sectionNode(sectionId, docId, headingPath, metadata);
            neighbors.add(new Neighbor(section,
                    new ChunkGraph.GraphEdge(sectionId, node.id(), "section")));
        }
        String chunkType = ChunkGraph.stringField(metadata, "chunk_type");
        String parentId = ChunkGraph.stringField(metadata, "parent_id");
        if (parentId != null && ("child".equals(chunkType) || "chunk".equals(chunkType))) {
            String parentPointId = PointIds.parentPointUuid(parentId).toString();
            if (!parentPointId.equals(node.id())) {
                catalog.findByPointId(parentPointId).ifPresent(parent -> {
                    ChunkGraph.GraphNode parentNode = ChunkGraph.chunkNode(parent,
                            ChunkGraph.stringField(parent.metadata(), "chunk_type"));
                    summaries.putIfAbsent(parent.pointId(), parent);
                    neighbors.add(new Neighbor(parentNode,
                            new ChunkGraph.GraphEdge(parentNode.id(), node.id(), "parent_of")));
                });
            }
        }
        if (parentId != null && "parent".equals(chunkType)) {
            for (ChunkSummary child : ChunkGraph.orderedChunks(catalog.findByParentId(parentId))) {
                String childType = ChunkGraph.stringField(child.metadata(), "chunk_type");
                if (child.pointId().equals(node.id())
                        || (!"child".equals(childType) && !"chunk".equals(childType))) {
                    continue;
                }
                ChunkGraph.GraphNode childNode = ChunkGraph.chunkNode(child, childType);
                summaries.putIfAbsent(child.pointId(), child);
                neighbors.add(new Neighbor(childNode,
                        new ChunkGraph.GraphEdge(node.id(), childNode.id(), "parent_of")));
            }
        }
        List<String> links = ChunkGraph.linksMeta(metadata);
        if (!links.isEmpty()) {
            // F-5-11(b)：记录已解析集合，前沿补齐时跳过这些 chunk 的重复解析
            linksResolvedChunks.add(node.id());
            String currentSource = ChunkGraph.stringField(metadata, "source_path");
            for (ChunkGraph.ResolvedLink link : ChunkGraph.resolveLinks(node.id(), currentSource, links,
                    docIdByPath.get(), warnings)) {
                // F-5-11(a)：目标文档节点与全量图一致——用目标文档任一 chunk 的 metadata
                // 构造（带 source），而不是只有 doc_id 的最小节点；目录查询走 docChunks 缓存
                List<ChunkSummary> targetChunks = docChunks.computeIfAbsent(link.docId(), id -> {
                    List<ChunkSummary> found = catalog.listChunks(id);
                    return ChunkGraph.orderedChunks(found == null ? List.of() : found);
                });
                Map<String, Object> targetMetadata = targetChunks.isEmpty()
                        ? Map.of("doc_id", link.docId())
                        : targetChunks.get(0).metadata();
                ChunkGraph.GraphNode document = ChunkGraph.chunkDocumentNode(link.docId(), targetMetadata);
                neighbors.add(new Neighbor(document, link.edge()));
            }
        }
        return neighbors;
    }

    /**
     * 补齐已访问节点之间未在 BFS 中走过的边（与全量图 oracle 的诱导子图一致）：
     * 只从已缓存的 chunk 摘要推导 document/section/parent 边，不再发起目录查询。
     */
    private static void addFrontierEdges(Set<ChunkGraph.GraphEdge> edges,
            Map<String, ChunkGraph.GraphNode> nodes, Map<String, ChunkSummary> summaries,
            Supplier<Map<String, String>> docIdByPath, List<String> warnings,
            Set<String> linksResolvedChunks) {
        for (Map.Entry<String, ChunkSummary> entry : summaries.entrySet()) {
            String pointId = entry.getKey();
            ChunkGraph.GraphNode node = nodes.get(pointId);
            if (node == null || !"chunk".equals(node.type())) {
                continue;
            }
            Map<String, Object> metadata = entry.getValue().metadata();
            String docId = ChunkGraph.stringField(metadata, "doc_id");
            if (docId != null && nodes.containsKey(ChunkGraph.DOCUMENT_PREFIX + docId)) {
                edges.add(new ChunkGraph.GraphEdge(ChunkGraph.DOCUMENT_PREFIX + docId, pointId, "contains"));
            }
            String headingPath = ChunkGraph.stringField(metadata, "heading_path");
            if (docId != null && headingPath != null) {
                String sectionId = ChunkGraph.sectionId(docId, headingPath);
                if (nodes.containsKey(sectionId)) {
                    edges.add(new ChunkGraph.GraphEdge(sectionId, pointId, "section"));
                }
            }
            String chunkType = ChunkGraph.stringField(metadata, "chunk_type");
            String parentId = ChunkGraph.stringField(metadata, "parent_id");
            if (parentId != null && ("child".equals(chunkType) || "chunk".equals(chunkType))) {
                String parentPointId = PointIds.parentPointUuid(parentId).toString();
                if (!parentPointId.equals(pointId) && nodes.containsKey(parentPointId)) {
                    edges.add(new ChunkGraph.GraphEdge(parentPointId, pointId, "parent_of"));
                }
            }
            // links_to 前沿边：两端都已访问、但源 chunk 因 maxNodes/深度未展开时补齐；
            // BFS 已解析过的 chunk 跳过（边已在 BFS 中加入），避免重复解析与告警重复产生
            List<String> links = ChunkGraph.linksMeta(metadata);
            if (!links.isEmpty() && !linksResolvedChunks.contains(pointId)) {
                String currentSource = ChunkGraph.stringField(metadata, "source_path");
                for (ChunkGraph.ResolvedLink link : ChunkGraph.resolveLinks(pointId, currentSource, links,
                        docIdByPath.get(), warnings)) {
                    if (nodes.containsKey(link.edge().to())) {
                        edges.add(link.edge());
                    }
                }
            }
        }
    }

    /** source_path（POSIX 归一化）→ doc_id 索引，仅在 links_to 解析需要时构建一次。 */
    private static Map<String, String> sourcePathsByDocId(ChunkCatalog catalog, List<String> warnings) {
        Map<String, String> paths = new LinkedHashMap<>();
        for (ChunkSummary chunk : catalog.listChunks(null)) {
            String docId = ChunkGraph.stringField(chunk.metadata(), "doc_id");
            String sourcePath = ChunkGraph.stringField(chunk.metadata(), "source_path");
            if (docId != null && sourcePath != null) {
                String normalizedPath = LinkResolver.normalize(LinkResolver.toPosix(sourcePath));
                String previous = paths.putIfAbsent(normalizedPath, docId);
                if (previous != null && !previous.equals(docId)) {
                    // 与全量建图同一诊断：精确路径匹配只会有第一个文档，冲突必须显式告警
                    warnings.add("source_path_duplicate: path=" + normalizedPath
                            + " docs=[" + previous + ", " + docId + "]");
                }
            }
        }
        return paths;
    }

    private record Neighbor(ChunkGraph.GraphNode node, ChunkGraph.GraphEdge edge) {
    }

    /** 线程内单次求值的懒 Supplier（一次 expand 调用内复用）。 */
    private static final class Lazy<T> implements Supplier<T> {
        private final Supplier<T> supplier;
        private T value;
        private boolean resolved;

        private Lazy(Supplier<T> supplier) {
            this.supplier = supplier;
        }

        @Override
        public T get() {
            if (!resolved) {
                value = supplier.get();
                resolved = true;
            }
            return value;
        }
    }
}
