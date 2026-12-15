package com.smallrag.ragmcp.rag.graph;

import com.smallrag.ragmcp.rag.chunking.TextTruncation;
import com.smallrag.ragmcp.rag.vectorstore.ChunkCatalog;
import com.smallrag.ragmcp.rag.vectorstore.ChunkSummary;
import com.smallrag.ragmcp.rag.vectorstore.PointIds;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.Deque;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.function.Supplier;

/**
 * 从 chunk metadata 构建切片图：节点（document / section / chunk）、
 * 边（contains / section / parent_of / links_to）。
 *
 * <p>图不落库：邻接只在回答一个请求的时间段内构建。边类型：
 * <ul>
 *   <li>{@code contains}：文档 → 其下的 chunk</li>
 *   <li>{@code section}：章节（heading_path 的同一文档内节点）→ 其下的 chunk</li>
 *   <li>{@code parent_of}：父块 chunk point → 子块 chunk point</li>
 *   <li>{@code links_to}：chunk → 链接目标的文档（target=document 节点），
 *       重名跨目录时标记 {@code ambiguous}，见 {@link #warnings}</li>
 * </ul>
 *
 * @author zjk
 */
public final class ChunkGraph {

    /** 节点类型。 */
    public record GraphNode(String id, String type, Map<String, Object> attrs) {
    }

    /** 边。from/to 指向节点 id。 */
    public record GraphEdge(String from, String to, String type) {
    }

    /** 建图结果。{@code warnings} 收集无法决断的 links_to（ambiguous 列表等）。 */
    public record BuildResult(List<GraphNode> nodes, List<GraphEdge> edges, List<String> warnings) {
    }

    private static final int MAX_LABEL = 80;

    /** 子图最大扩展步数：MCP 层钳制与内部展开共用同一来源。 */
    public static final int MAX_DEPTH = 2;

    /** 节点 / 边 / 告警文本的格式常量：只在建图时拼一次，filterWarnings 复用同一标记。 */
    private static final String DOCUMENT_PREFIX = "document:";
    private static final String SECTION_PREFIX = "section|";
    private static final String HEADING_SEPARATOR = " > ";
    private static final String WARNING_CHUNK_MARKER = "chunk=";
    private static final String AMBIGUOUS_WARNING_FORMAT =
            "links_ambiguous: chunk=%s target=%s candidates=%s";

    private ChunkGraph() {
    }

    /**
     * 构建完整图。
     *
     * @param chunks chunk 目录（顺序不要求，内部排序）
     */
    public static BuildResult build(List<ChunkSummary> chunks) {
        Map<String, GraphNode> nodes = new LinkedHashMap<>();
        List<GraphEdge> edges = new ArrayList<>();
        List<String> warnings = new ArrayList<>();

        // 1) 节点与 contains/section 边：文档 + 章节 + chunk
        List<ChunkSummary> ordered = orderedChunks(chunks);

        // 文档节点与 source_path → doc_id 映射（links_to 用）
        Map<String, String> docIdByPath = new LinkedHashMap<>();
        for (ChunkSummary chunk : ordered) {
            String docId = stringField(chunk.metadata(), "doc_id");
            if (docId == null) {
                continue;
            }
            String sourcePath = stringField(chunk.metadata(), "source_path");
            if (sourcePath != null && !sourcePath.isBlank()) {
                String normalizedPath = LinkResolver.normalize(LinkResolver.toPosix(sourcePath));
                String previous = docIdByPath.putIfAbsent(normalizedPath, docId);
                if (previous != null && !previous.equals(docId)) {
                    // 精确路径匹配只会有第一个文档；把冲突显式告警而不是静默丢链接
                    warnings.add("source_path_duplicate: path=" + normalizedPath
                            + " docs=[" + previous + ", " + docId + "]");
                }
            }
            putNode(nodes, chunkDocumentNode(docId, chunk.metadata()));
        }

        for (ChunkSummary chunk : ordered) {
            String docId = stringField(chunk.metadata(), "doc_id");
            if (docId == null) {
                continue;
            }
            String chunkType = stringField(chunk.metadata(), "chunk_type");
            String headingPath = stringField(chunk.metadata(), "heading_path");

            putNode(nodes, chunkNode(chunk, chunkType));
            edges.add(new GraphEdge(DOCUMENT_PREFIX + docId, chunk.pointId(), "contains"));
            if (headingPath != null && !headingPath.isBlank()) {
                String sectionId = sectionId(docId, headingPath);
                putNode(nodes, sectionNode(sectionId, docId, headingPath, chunk.metadata()));
                edges.add(new GraphEdge(sectionId, chunk.pointId(), "section"));
            }
        }

        // 2) parent_of：父块 point → 子块 point（两端的节点必须都存在）
        for (ChunkSummary chunk : ordered) {
            String parentId = stringField(chunk.metadata(), "parent_id");
            if (parentId == null || parentId.isBlank()) {
                continue;
            }
            String childType = stringField(chunk.metadata(), "chunk_type");
            if (!"child".equals(childType) && !"chunk".equals(childType)) {
                continue;
            }
            String parentPointId = PointIds.parentPointUuid(parentId).toString();
            if (nodes.containsKey(parentPointId)) {
                edges.add(new GraphEdge(parentPointId, chunk.pointId(), "parent_of"));
            }
        }

        // 3) links_to：links 指向的外部文档（零命中/ambiguous 记入 warnings）
        for (ChunkSummary chunk : ordered) {
            List<String> links = linksMeta(chunk.metadata());
            if (links.isEmpty()) {
                continue;
            }
            String currentSource = stringField(chunk.metadata(), "source_path");
            for (ResolvedLink link : resolveLinks(chunk.pointId(), currentSource, links,
                    docIdByPath, warnings)) {
                edges.add(link.edge());
            }
        }

        return new BuildResult(nodes.values().stream().toList(),
                new ArrayList<>(new LinkedHashSet<>(edges)),
                new ArrayList<>(new LinkedHashSet<>(warnings)));
    }

    /**
     * 由检索命中（id/text/metadata）构造轻量结构图：命中 chunk 节点 + 所属文档节点
     * + 章节节点，边为 contains / section。
     *
     * <p>与 {@link #build} 的全库图不同，这里只反映一次检索结果，不产生
     * parent_of / links_to 边。节点字段：id/type/doc_id/heading_path/parent_id/label；
     * 边字段：from/to/type。重复节点按首次出现去重。
     *
     * @param hits 检索命中，每项包含 id、text、metadata
     * @return {"nodes": [...], "edges": [...]}
     */
    public static Map<String, Object> fromSearchHits(List<Map<String, Object>> hits) {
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
            chunkNode.put("label", snippet(hitText == null ? null : hitText.toString(), 120));
            putNode(nodes, seen, chunkNode);
            if (!docId.isBlank()) {
                String docNodeId = DOCUMENT_PREFIX + docId;
                putNode(nodes, seen, Map.of("id", docNodeId, "type", "document", "doc_id", docId));
                addEdge(edges, seenEdges, docNodeId, id, "contains");
                String heading = stringField(metadata, "heading_path");
                if (heading != null) {
                    String sectionId = sectionId(docId, heading);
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

    /**
     * 从 seed 出发扩展至多 depth 跳（无向邻接扩展），最多 maxNodes 个节点。
     *
     * <p><b>所有边都按无向邻接</b>：{@code contains} / {@code section} / {@code parent_of}
     * 与 {@code links_to} 一视同仁，因此可以从链接目标文档反查到链接源 chunk。
     * 按需路径 {@link #expandFromCatalog} 的 {@code links_to} 只顺正向（见其 Javadoc），
     * 两者除“反向 links_to”外等价。
     *
     * @return 子图；seed 找不到时返回 empty
     */
    public static Optional<BuildResult> expand(BuildResult full, String seed, int depth, int maxNodes) {
        int effectiveDepth = Math.max(0, Math.min(MAX_DEPTH, depth));
        List<GraphNode> fullNodes = full.nodes();
        Map<String, GraphNode> byId = new LinkedHashMap<>();
        for (GraphNode node : fullNodes) {
            byId.put(node.id(), node);
        }
        String start = resolveSeed(full, seed);
        if (start == null || !byId.containsKey(start)) {
            return Optional.empty();
        }
        Map<String, Set<String>> adjacency = new LinkedHashMap<>();
        for (GraphEdge edge : full.edges()) {
            adjacency.computeIfAbsent(edge.from(), k -> new LinkedHashSet<>()).add(edge.to());
            adjacency.computeIfAbsent(edge.to(), k -> new LinkedHashSet<>()).add(edge.from());
        }
        Set<String> visited = new LinkedHashSet<>();
        Deque<Map.Entry<String, Integer>> queue = new ArrayDeque<>();
        queue.add(Map.entry(start, 0));
        visited.add(start);
        while (!queue.isEmpty() && visited.size() < Math.max(1, maxNodes)) {
            Map.Entry<String, Integer> head = queue.poll();
            int level = head.getValue();
            if (level >= effectiveDepth) {
                continue;
            }
            for (String neighbor : adjacency.getOrDefault(head.getKey(), Set.of())) {
                if (visited.size() >= Math.max(1, maxNodes)) {
                    break;
                }
                if (visited.add(neighbor)) {
                    queue.add(Map.entry(neighbor, level + 1));
                }
            }
        }
        List<GraphNode> nodes = visited.stream().map(byId::get).filter(n -> n != null).toList();
        List<GraphEdge> edges = full.edges().stream()
                .filter(e -> visited.contains(e.from()) && visited.contains(e.to()))
                .toList();
        // warnings 只保留访问到 chunk 的（格式 links_ambiguous: chunk=<id> ...），无关文档的不带出
        List<String> warnings = filterWarnings(full.warnings(), visited);
        return Optional.of(new BuildResult(nodes, edges, warnings));
    }

    /**
     * 按需从 seed 出发 BFS 扩展子图：只向 catalog 查询真正访问到的节点，
     * 不预先构建全库图（与 {@link #expand} 的深度/上限语义一致：depth 钳制 0..2，
     * limit 至少 1）。
     *
     * <p>种子形式：
     * <ul>
     *   <li>{@code chunk:<pointId>} / 裸 pointId → {@link ChunkCatalog#findByPointId}</li>
     *   <li>{@code doc:<docId>} / 裸 docId → {@link ChunkCatalog#listChunks(String)} 取文档节点</li>
     *   <li>{@code section|<docId>|<headingPath>} → {@link ChunkCatalog#findByHeadingPath}</li>
     *   <li>裸 heading_path（含 {@code " > "} 时直接解析，否则在 point/document 均未命中后兜底）
     *       → {@link ChunkCatalog#findByHeadingPath}（docId 为 null，跨文档）；
     *       多文档命中时取首个文档并记 {@code heading_ambiguous} warning</li>
     * </ul>
     *
     * <p>邻接：chunk → 文档 / 章节 / 父块（{@code findByPointId(parentPointUuid)}）；
     * 父块 chunk → 子块（{@link ChunkCatalog#findByParentId}）；文档 → 其 chunk；
     * 章节 → 同标题路径的 chunk；links_to → 目标文档节点。
     *
     * <p><b>links_to 只顺正向</b>（链接源 chunk → 目标文档），不反向遍历。这与
     * {@link #expand} 的“所有边无向”不同：以链接目标为种子时，{@code expand} 能经反向
     * links_to 到达链接源 chunk，本方法不能；除此之外两者的深度/上限与诱导子图一致。
     *
     * <p><b>残余全量扫描</b>：仅当访问到带 {@code links} 的 chunk 时，才懒构建一次
     * {@code source_path→docId} 索引（调用 {@code catalog.listChunks(null)} 全量枚举元数据，
     * 不构建节点/边）；其余扩展路径不再全库建图。
     *
     * <p>空知识库：旧实现在此返回 {@code note} 提示；按需路径无法在不全量扫描的前提下
     * 判空，现与未知 seed 一样返回错误 JSON（空-KB 提示行为变更，已接受）。
     *
     * @param catalog chunk 目录
     * @param seed    种子字符串
     * @param depth   扩展步数（0..2）
     * @param limit   节点数上限（至少 1）
     * @return 子图；seed 不匹配任何节点时返回 empty
     */
    public static Optional<BuildResult> expandFromCatalog(ChunkCatalog catalog, String seed,
            int depth, int limit) {
        int effectiveDepth = Math.max(0, Math.min(MAX_DEPTH, depth));
        int maxNodes = Math.max(1, limit);
        String trimmed = seed == null ? "" : seed.strip();
        if (trimmed.isEmpty()) {
            return Optional.empty();
        }
        List<String> warnings = new ArrayList<>();
        Map<String, ChunkSummary> summaries = new LinkedHashMap<>();
        Map<String, List<ChunkSummary>> docChunks = new LinkedHashMap<>();
        Map<String, List<ChunkSummary>> sectionChunks = new LinkedHashMap<>();
        GraphNode start;
        if (trimmed.startsWith("chunk:")) {
            start = chunkSeed(catalog, summaries, trimmed.substring("chunk:".length()).strip());
        } else if (trimmed.startsWith("doc:")) {
            start = documentSeed(catalog, trimmed.substring("doc:".length()).strip(), docChunks);
        } else if (trimmed.startsWith(SECTION_PREFIX)) {
            String[] parts = trimmed.split("\\|", 3);
            start = parts.length == 3
                    ? sectionSeed(catalog, sectionChunks, parts[1], parts[2]) : null;
        } else if (trimmed.contains(HEADING_SEPARATOR)) {
            start = bareHeadingSeed(catalog, trimmed, warnings);
        } else {
            start = chunkSeed(catalog, summaries, trimmed);
            if (start == null) {
                start = documentSeed(catalog, trimmed, docChunks);
            }
            if (start == null) {
                // 单级标题（无 " > "）在 point/document 均未命中后按 heading 兜底
                start = bareHeadingSeed(catalog, trimmed, warnings);
            }
        }
        if (start == null) {
            return Optional.empty();
        }

        Map<String, GraphNode> nodes = new LinkedHashMap<>();
        Set<GraphEdge> edges = new LinkedHashSet<>();
        Deque<Map.Entry<String, Integer>> queue = new ArrayDeque<>();
        Supplier<Map<String, String>> docIdByPath = new Lazy<>(() -> sourcePathsByDocId(catalog));
        nodes.put(start.id(), start);
        queue.add(Map.entry(start.id(), 0));
        while (!queue.isEmpty() && nodes.size() < maxNodes) {
            Map.Entry<String, Integer> head = queue.poll();
            int level = head.getValue();
            if (level >= effectiveDepth) {
                continue;
            }
            GraphNode current = nodes.get(head.getKey());
            if (current == null) {
                continue;
            }
            for (Neighbor neighbor : neighbors(current, catalog, summaries, docChunks, sectionChunks,
                    docIdByPath, warnings)) {
                edges.add(neighbor.edge());
                if (nodes.size() >= maxNodes || nodes.containsKey(neighbor.node().id())) {
                    continue;
                }
                nodes.put(neighbor.node().id(), neighbor.node());
                queue.add(Map.entry(neighbor.node().id(), level + 1));
            }
        }
        // 与 expand() 的诱导子图对齐：补齐已访问节点之间未在 BFS 中走过的边
        addFrontierEdges(edges, nodes, summaries, docIdByPath, warnings);
        List<GraphEdge> keptEdges = edges.stream()
                .filter(edge -> nodes.containsKey(edge.from()) && nodes.containsKey(edge.to()))
                .toList();
        return Optional.of(new BuildResult(new ArrayList<>(nodes.values()), keptEdges,
                new ArrayList<>(new LinkedHashSet<>(filterWarnings(warnings, nodes.keySet())))));
    }

    /**
     * 为导出截断全图：按边顺序收集两端节点直到 {@code limit}（保证保留的子图有边可用），
     * 剩余额度再按原节点顺序补齐孤立节点；最后只保留两端都被选中的边。
     *
     * <p>旧的“按插入序截节点再筛边”在文档数 ≥ limit 时只剩文档节点、零条边：
     * 建图先插入全部文档节点，而所有边至少一端是 chunk/section 节点。
     *
     * @param full  全图
     * @param limit 节点数上限（至少 1）
     * @return 截断后的图，warnings 原样保留；未超限时返回原图
     */
    public static BuildResult truncateForExport(BuildResult full, int limit) {
        int maxNodes = Math.max(1, limit);
        if (full.nodes().size() <= maxNodes) {
            return full;
        }
        Map<String, GraphNode> byId = new LinkedHashMap<>();
        for (GraphNode node : full.nodes()) {
            byId.put(node.id(), node);
        }
        Set<String> selected = new LinkedHashSet<>();
        for (GraphEdge edge : full.edges()) {
            if (selected.size() >= maxNodes) {
                break;
            }
            boolean fromSelected = selected.contains(edge.from());
            boolean toSelected = selected.contains(edge.to());
            int needed = (fromSelected ? 0 : 1) + (toSelected ? 0 : 1);
            if (needed == 0 || selected.size() + needed > maxNodes) {
                // 整条边放不下时继续看后续边：可能只需补一个已选中节点的邻居
                continue;
            }
            selected.add(edge.from());
            selected.add(edge.to());
        }
        for (GraphNode node : full.nodes()) {
            if (selected.size() >= maxNodes) {
                break;
            }
            selected.add(node.id());
        }
        List<GraphNode> nodes = selected.stream().map(byId::get).filter(Objects::nonNull).toList();
        List<GraphEdge> edges = full.edges().stream()
                .filter(edge -> selected.contains(edge.from()) && selected.contains(edge.to()))
                .toList();
        return new BuildResult(nodes, edges, full.warnings());
    }

    private static GraphNode chunkSeed(ChunkCatalog catalog, Map<String, ChunkSummary> summaries,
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
        return chunkNode(chunk, stringField(chunk.metadata(), "chunk_type"));
    }

    private static GraphNode documentSeed(ChunkCatalog catalog, String docId,
            Map<String, List<ChunkSummary>> docChunks) {
        if (docId == null || docId.isBlank()) {
            return null;
        }
        List<ChunkSummary> chunks = orderedChunks(catalog.listChunks(docId));
        if (chunks.isEmpty()) {
            return null;
        }
        // 缓存种子查询结果：BFS 展开文档节点时不再重复查询同一文档
        docChunks.put(docId, chunks);
        return chunkDocumentNode(docId, chunks.get(0).metadata());
    }

    private static GraphNode sectionSeed(ChunkCatalog catalog, Map<String, List<ChunkSummary>> sectionChunks,
            String docId, String headingPath) {
        List<ChunkSummary> chunks = sectionChunks(catalog, sectionChunks, docId, headingPath);
        if (chunks.isEmpty()) {
            return null;
        }
        return sectionNode(sectionId(docId, headingPath), docId, headingPath, chunks.get(0).metadata());
    }

    /** 同一 (docId, headingPath) 的片段在一次 expand 内只查询一次：种子与 BFS 展开共用。 */
    private static List<ChunkSummary> sectionChunks(ChunkCatalog catalog,
            Map<String, List<ChunkSummary>> cache, String docId, String headingPath) {
        return cache.computeIfAbsent(sectionId(docId, headingPath),
                id -> orderedChunks(catalog.findByHeadingPath(docId, headingPath)));
    }

    /**
     * 裸 heading_path：经跨文档 heading 查询解析（{@code findByHeadingPath(null, ...)}）；
     * 多文档命中时取首个文档并记 warning。
     */
    private static GraphNode bareHeadingSeed(ChunkCatalog catalog, String headingPath,
            List<String> warnings) {
        if (headingPath == null || headingPath.isBlank()) {
            return null;
        }
        Map<String, ChunkSummary> firstByDoc = new LinkedHashMap<>();
        for (ChunkSummary chunk : catalog.findByHeadingPath(null, headingPath)) {
            String docId = stringField(chunk.metadata(), "doc_id");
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
        return sectionNode(sectionId(first.getKey(), headingPath), first.getKey(), headingPath,
                first.getValue().metadata());
    }

    /** BFS 单步邻接：返回邻居节点与其规范化边（from 固定为图语义上的起点）。 */
    private static List<Neighbor> neighbors(GraphNode node, ChunkCatalog catalog,
            Map<String, ChunkSummary> summaries, Map<String, List<ChunkSummary>> docChunks,
            Map<String, List<ChunkSummary>> sectionChunks,
            Supplier<Map<String, String>> docIdByPath, List<String> warnings) {
        return switch (node.type()) {
            case "document" -> documentNeighbors(node, catalog, summaries, docChunks);
            case "section" -> sectionNeighbors(node, catalog, summaries, sectionChunks);
            case "chunk" -> chunkNeighbors(node, catalog, summaries, docIdByPath, warnings);
            default -> List.of();
        };
    }

    private static List<Neighbor> documentNeighbors(GraphNode node, ChunkCatalog catalog,
            Map<String, ChunkSummary> summaries, Map<String, List<ChunkSummary>> docChunks) {
        List<Neighbor> neighbors = new ArrayList<>();
        String docId = stringField(node.attrs(), "doc_id");
        if (docId == null) {
            return neighbors;
        }
        List<ChunkSummary> chunks = docChunks.computeIfAbsent(docId,
                id -> orderedChunks(catalog.listChunks(id)));
        for (ChunkSummary chunk : chunks) {
            GraphNode chunkNode = chunkNode(chunk, stringField(chunk.metadata(), "chunk_type"));
            summaries.putIfAbsent(chunk.pointId(), chunk);
            neighbors.add(new Neighbor(chunkNode, new GraphEdge(node.id(), chunkNode.id(), "contains")));
        }
        return neighbors;
    }

    private static List<Neighbor> sectionNeighbors(GraphNode node, ChunkCatalog catalog,
            Map<String, ChunkSummary> summaries, Map<String, List<ChunkSummary>> sectionChunks) {
        List<Neighbor> neighbors = new ArrayList<>();
        String docId = stringField(node.attrs(), "doc_id");
        String headingPath = stringField(node.attrs(), "heading_path");
        if (docId == null || headingPath == null) {
            return neighbors;
        }
        for (ChunkSummary chunk : sectionChunks(catalog, sectionChunks, docId, headingPath)) {
            GraphNode chunkNode = chunkNode(chunk, stringField(chunk.metadata(), "chunk_type"));
            summaries.putIfAbsent(chunk.pointId(), chunk);
            neighbors.add(new Neighbor(chunkNode, new GraphEdge(node.id(), chunkNode.id(), "section")));
        }
        return neighbors;
    }

    private static List<Neighbor> chunkNeighbors(GraphNode node, ChunkCatalog catalog,
            Map<String, ChunkSummary> summaries, Supplier<Map<String, String>> docIdByPath,
            List<String> warnings) {
        List<Neighbor> neighbors = new ArrayList<>();
        ChunkSummary chunk = summaries.get(node.id());
        if (chunk == null) {
            return neighbors;
        }
        Map<String, Object> metadata = chunk.metadata();
        String docId = stringField(metadata, "doc_id");
        if (docId != null) {
            GraphNode document = chunkDocumentNode(docId, metadata);
            neighbors.add(new Neighbor(document,
                    new GraphEdge(document.id(), node.id(), "contains")));
        }
        String headingPath = stringField(metadata, "heading_path");
        if (docId != null && headingPath != null) {
            String sectionId = sectionId(docId, headingPath);
            GraphNode section = sectionNode(sectionId, docId, headingPath, metadata);
            neighbors.add(new Neighbor(section,
                    new GraphEdge(sectionId, node.id(), "section")));
        }
        String chunkType = stringField(metadata, "chunk_type");
        String parentId = stringField(metadata, "parent_id");
        if (parentId != null && ("child".equals(chunkType) || "chunk".equals(chunkType))) {
            String parentPointId = PointIds.parentPointUuid(parentId).toString();
            if (!parentPointId.equals(node.id())) {
                catalog.findByPointId(parentPointId).ifPresent(parent -> {
                    GraphNode parentNode = chunkNode(parent,
                            stringField(parent.metadata(), "chunk_type"));
                    summaries.putIfAbsent(parent.pointId(), parent);
                    neighbors.add(new Neighbor(parentNode,
                            new GraphEdge(parentNode.id(), node.id(), "parent_of")));
                });
            }
        }
        if (parentId != null && "parent".equals(chunkType)) {
            for (ChunkSummary child : orderedChunks(catalog.findByParentId(parentId))) {
                String childType = stringField(child.metadata(), "chunk_type");
                if (child.pointId().equals(node.id())
                        || (!"child".equals(childType) && !"chunk".equals(childType))) {
                    continue;
                }
                GraphNode childNode = chunkNode(child, childType);
                summaries.putIfAbsent(child.pointId(), child);
                neighbors.add(new Neighbor(childNode,
                        new GraphEdge(node.id(), childNode.id(), "parent_of")));
            }
        }
        List<String> links = linksMeta(metadata);
        if (!links.isEmpty()) {
            String currentSource = stringField(metadata, "source_path");
            for (ResolvedLink link : resolveLinks(node.id(), currentSource, links,
                    docIdByPath.get(), warnings)) {
                GraphNode document = chunkDocumentNode(link.docId(), Map.of("doc_id", link.docId()));
                neighbors.add(new Neighbor(document, link.edge()));
            }
        }
        return neighbors;
    }

    /**
     * 补齐已访问节点之间未在 BFS 中走过的边（与 {@link #expand} 的诱导子图一致）：
     * 只从已缓存的 chunk 摘要推导 document/section/parent 边，不再发起目录查询。
     */
    private static void addFrontierEdges(Set<GraphEdge> edges, Map<String, GraphNode> nodes,
            Map<String, ChunkSummary> summaries, Supplier<Map<String, String>> docIdByPath,
            List<String> warnings) {
        for (Map.Entry<String, ChunkSummary> entry : summaries.entrySet()) {
            String pointId = entry.getKey();
            GraphNode node = nodes.get(pointId);
            if (node == null || !"chunk".equals(node.type())) {
                continue;
            }
            Map<String, Object> metadata = entry.getValue().metadata();
            String docId = stringField(metadata, "doc_id");
            if (docId != null && nodes.containsKey(DOCUMENT_PREFIX + docId)) {
                edges.add(new GraphEdge(DOCUMENT_PREFIX + docId, pointId, "contains"));
            }
            String headingPath = stringField(metadata, "heading_path");
            if (docId != null && headingPath != null) {
                String sectionId = sectionId(docId, headingPath);
                if (nodes.containsKey(sectionId)) {
                    edges.add(new GraphEdge(sectionId, pointId, "section"));
                }
            }
            String chunkType = stringField(metadata, "chunk_type");
            String parentId = stringField(metadata, "parent_id");
            if (parentId != null && ("child".equals(chunkType) || "chunk".equals(chunkType))) {
                String parentPointId = PointIds.parentPointUuid(parentId).toString();
                if (!parentPointId.equals(pointId) && nodes.containsKey(parentPointId)) {
                    edges.add(new GraphEdge(parentPointId, pointId, "parent_of"));
                }
            }
            // links_to 前沿边：两端都已访问、但源 chunk 因 maxNodes/深度未展开时补齐
            List<String> links = linksMeta(metadata);
            if (!links.isEmpty()) {
                String currentSource = stringField(metadata, "source_path");
                for (ResolvedLink link : resolveLinks(pointId, currentSource, links,
                        docIdByPath.get(), warnings)) {
                    if (nodes.containsKey(link.edge().to())) {
                        edges.add(link.edge());
                    }
                }
            }
        }
    }

    /**
     * 解析一个 chunk 的 links 元数据：唯一命中生成 {@code links_to} 边，
     * ambiguous 记入 warnings（{@code links_ambiguous: chunk=... target=... candidates=...}，
     * 格式只在此处维护，{@link #filterWarnings} 依赖它）。
     */
    private static List<ResolvedLink> resolveLinks(String chunkId, String currentSource,
            List<String> links, Map<String, String> docIdByPath, List<String> warnings) {
        List<ResolvedLink> resolvedLinks = new ArrayList<>();
        for (String target : links) {
            LinkResolver.Result resolved = LinkResolver.resolve(target, currentSource, docIdByPath);
            if (!resolved.found()) {
                continue;
            }
            if (resolved.ambiguous()) {
                warnings.add(String.format(AMBIGUOUS_WARNING_FORMAT, chunkId, target, resolved.docIds()));
                continue;
            }
            String targetDocId = resolved.docIds().get(0);
            resolvedLinks.add(new ResolvedLink(targetDocId,
                    new GraphEdge(chunkId, DOCUMENT_PREFIX + targetDocId, "links_to")));
        }
        return resolvedLinks;
    }

    /** source_path（POSIX 归一化）→ doc_id 索引，仅在 links_to 解析需要时构建一次。 */
    private static Map<String, String> sourcePathsByDocId(ChunkCatalog catalog) {
        Map<String, String> paths = new LinkedHashMap<>();
        for (ChunkSummary chunk : catalog.listChunks(null)) {
            String docId = stringField(chunk.metadata(), "doc_id");
            String sourcePath = stringField(chunk.metadata(), "source_path");
            if (docId != null && sourcePath != null) {
                paths.putIfAbsent(LinkResolver.normalize(LinkResolver.toPosix(sourcePath)), docId);
            }
        }
        return paths;
    }

    private static List<ChunkSummary> orderedChunks(List<ChunkSummary> chunks) {
        List<ChunkSummary> ordered = new ArrayList<>(chunks);
        ordered.sort(Comparator
                .comparingInt((ChunkSummary c) -> intField(c.metadata(), "chunk_index").orElse(Integer.MAX_VALUE))
                .thenComparingInt(c -> intField(c.metadata(), "parent_index").orElse(Integer.MAX_VALUE))
                .thenComparing(ChunkSummary::pointId));
        return ordered;
    }

    /**
     * warnings 只保留访问到的 chunk 的（{@code links_ambiguous: chunk=<id> ...}）；
     * 不带 {@code chunk=} 的 warning（如 heading_ambiguous）按种子相关保留。
     */
    private static List<String> filterWarnings(List<String> warnings, Set<String> visited) {
        return warnings.stream().filter(warning -> {
            int marker = warning.indexOf(WARNING_CHUNK_MARKER);
            if (marker < 0) {
                return true;
            }
            int end = warning.indexOf(' ', marker);
            String chunkId = warning.substring(marker + 6, end < 0 ? warning.length() : end);
            return visited.contains(chunkId);
        }).toList();
    }

    private record Neighbor(GraphNode node, GraphEdge edge) {
    }

    /** 已解析的链接：目标文档 id 与对应的 {@code links_to} 边。 */
    private record ResolvedLink(String docId, GraphEdge edge) {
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

    /** 按 seed 字符串解析出节点 id；找不到返回 null。 */
    public static String resolveSeed(BuildResult full, String seed) {
        if (seed == null || seed.isBlank()) {
            return null;
        }
        String trimmed = seed.strip();
        // doc:<uuid> | chunk:<pointId> | section|<...>
        if (trimmed.startsWith("doc:")) {
            return DOCUMENT_PREFIX + trimmed.substring("doc:".length());
        }
        if (trimmed.startsWith("chunk:")) {
            return trimmed.substring("chunk:".length());
        }
        if (trimmed.startsWith(SECTION_PREFIX)) {
            return trimmed;
        }
        // 先看是否为已知 chunk id / document id
        for (GraphNode node : full.nodes()) {
            if (node.id().equals(trimmed)) {
                return node.id();
            }
        }
        // 裸 UUID 尝试 document / chunk 两种
        if (full.nodes().stream().anyMatch(n -> n.id().equals(DOCUMENT_PREFIX + trimmed))) {
            return DOCUMENT_PREFIX + trimmed;
        }
        // heading_path 模糊匹配 section 节点（含 " > "）；section id 以 "|" 分隔各段。
        // 多文档同名标题时返回 null（不猜）：catalog 路径对同一输入会记 heading_ambiguous
        List<String> sections = full.nodes().stream()
                .filter(node -> "section".equals(node.type())
                        && node.id().endsWith("|" + trimmed))
                .map(GraphNode::id)
                .distinct()
                .toList();
        if (sections.size() > 1) {
            return null;
        }
        return sections.isEmpty() ? null : sections.get(0);
    }

    private static GraphNode chunkDocumentNode(String docId, Map<String, Object> metadata) {
        Map<String, Object> attrs = new LinkedHashMap<>();
        attrs.put("doc_id", docId);
        String source = stringField(metadata, "source");
        if (source != null) {
            attrs.put("source", source);
        }
        return new GraphNode(DOCUMENT_PREFIX + docId, "document", attrs);
    }

    private static GraphNode sectionNode(String id, String docId, String headingPath,
            Map<String, Object> metadata) {
        Map<String, Object> attrs = new LinkedHashMap<>();
        attrs.put("doc_id", docId);
        attrs.put("heading_path", headingPath);
        Object level = metadata.get("heading_level");
        if (level != null) {
            attrs.put("heading_level", level);
        }
        return new GraphNode(id, "section", attrs);
    }

    private static GraphNode chunkNode(ChunkSummary chunk, String chunkType) {
        Map<String, Object> attrs = new LinkedHashMap<>();
        attrs.put("doc_id", stringField(chunk.metadata(), "doc_id"));
        attrs.put("chunk_type", chunkType == null ? "chunk" : chunkType);
        String headingPath = stringField(chunk.metadata(), "heading_path");
        if (headingPath != null) {
            attrs.put("heading_path", headingPath);
        }
        intField(chunk.metadata(), "chunk_index").ifPresent(index -> attrs.put("chunk_index", index));
        intField(chunk.metadata(), "parent_index").ifPresent(index -> attrs.put("parent_index", index));
        String parentId = stringField(chunk.metadata(), "parent_id");
        if (parentId != null) {
            attrs.put("parent_id", parentId);
        }
        attrs.put("label", snippet(chunk.text()));
        return new GraphNode(chunk.pointId(), "chunk", attrs);
    }

    static String sectionId(String docId, String headingPath) {
        return SECTION_PREFIX + docId + "|" + headingPath;
    }

    private static void putNode(Map<String, GraphNode> nodes, GraphNode node) {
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

    private static String snippet(String text) {
        return snippet(text, MAX_LABEL);
    }

    private static String snippet(String text, int maxChars) {
        return TextTruncation.snippet(text, maxChars);
    }

    static String stringField(Map<String, Object> metadata, String key) {
        Object value = metadata.get(key);
        if (value instanceof String string && !string.isBlank()) {
            return string;
        }
        return null;
    }

    static Optional<Integer> intField(Map<String, Object> metadata, String key) {
        Object value = metadata.get(key);
        if (value instanceof Number number) {
            return Optional.of(number.intValue());
        }
        if (value instanceof String string) {
            try {
                return Optional.of(Integer.parseInt(string.trim()));
            } catch (NumberFormatException e) {
                return Optional.empty();
            }
        }
        return Optional.empty();
    }

    /**
     * 读取 links 元数据：JSON 数组（List）原样保留；字符串形态按逗号拆分。
     *
     * <p>字符串形态不支持目标本身含逗号（URL / 文件名）：需要时请写入数组形态。
     */
    static List<String> linksMeta(Map<String, Object> metadata) {
        Object value = metadata.get("links");
        if (value instanceof List<?> list) {
            List<String> result = new ArrayList<>();
            for (Object item : list) {
                if (item != null && !String.valueOf(item).isBlank()) {
                    result.add(String.valueOf(item));
                }
            }
            return result;
        }
        if (value instanceof String string && !string.isBlank()) {
            return Arrays.stream(string.split(","))
                    .map(String::strip).filter(s -> !s.isBlank()).toList();
        }
        return List.of();
    }
}
