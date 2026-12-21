package com.smallrag.ragmcp.rag.graph;

import java.util.ArrayDeque;
import java.util.Deque;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * 测试 oracle：全量图上的无向子图扩展（仅供等价性测试，生产路径走按需扩展）。
 *
 * <p>所有边（含 links_to）都按无向邻接；按需路径
 * {@link OnDemandGraphExpander} 的 links_to 只顺正向，两者除该差异外等价。
 * 本类位于测试源集：它没有生产调用方，留在 main 只会与按需实现形成双维护。
 *
 * @author zjk
 */
final class FullGraphExpander {

    private FullGraphExpander() {
    }

    /** 从 seed 出发 BFS 至多 depth 跳、最多 maxNodes 个节点的诱导子图。 */
    static Optional<ChunkGraph.BuildResult> expand(ChunkGraph.BuildResult full, String seed,
            int depth, int maxNodes) {
        int effectiveDepth = Math.max(0, Math.min(ChunkGraph.MAX_DEPTH, depth));
        List<ChunkGraph.GraphNode> fullNodes = full.nodes();
        Map<String, ChunkGraph.GraphNode> byId = new LinkedHashMap<>();
        for (ChunkGraph.GraphNode node : fullNodes) {
            byId.put(node.id(), node);
        }
        String start = resolveSeed(full, seed);
        if (start == null || !byId.containsKey(start)) {
            return Optional.empty();
        }
        Map<String, Set<String>> adjacency = new LinkedHashMap<>();
        for (ChunkGraph.GraphEdge edge : full.edges()) {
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
        List<ChunkGraph.GraphNode> nodes = visited.stream().map(byId::get).filter(n -> n != null).toList();
        List<ChunkGraph.GraphEdge> edges = full.edges().stream()
                .filter(e -> visited.contains(e.from()) && visited.contains(e.to()))
                .toList();
        // warnings 只保留访问到 chunk 的（格式 links_ambiguous: chunk=<id> ...），无关文档的不带出
        List<String> warnings = ChunkGraph.filterWarnings(full.warnings(), visited);
        return Optional.of(new ChunkGraph.BuildResult(nodes, edges, warnings));
    }

    /**
     * 按 seed 字符串解析出节点 id；找不到返回 null。
     *
     * <p>随 oracle 一起位于测试源集（原 {@code ChunkGraph.resolveSeed}，生产代码无调用方）。
     */
    static String resolveSeed(ChunkGraph.BuildResult full, String seed) {
        if (seed == null || seed.isBlank()) {
            return null;
        }
        // F-5-9：前缀语法与按需路径共用 ChunkGraph.parseSeed 的单一来源
        ChunkGraph.ParsedSeed parsed = ChunkGraph.parseSeed(seed);
        String trimmed = parsed.value();
        // doc:<uuid> | chunk:<pointId> | section|<...>
        if (parsed.kind() == ChunkGraph.SeedKind.DOCUMENT) {
            return ChunkGraph.DOCUMENT_PREFIX + trimmed;
        }
        if (parsed.kind() == ChunkGraph.SeedKind.CHUNK) {
            return trimmed;
        }
        if (parsed.kind() == ChunkGraph.SeedKind.SECTION) {
            return trimmed;
        }
        // 先看是否为已知 chunk id / document id
        for (ChunkGraph.GraphNode node : full.nodes()) {
            if (node.id().equals(trimmed)) {
                return node.id();
            }
        }
        // 裸 UUID 尝试 document / chunk 两种
        if (full.nodes().stream().anyMatch(n -> n.id().equals(ChunkGraph.DOCUMENT_PREFIX + trimmed))) {
            return ChunkGraph.DOCUMENT_PREFIX + trimmed;
        }
        // heading_path 模糊匹配 section 节点（含 " > "）；多文档同名标题时返回 null（不猜）
        List<String> sections = full.nodes().stream()
                .filter(node -> "section".equals(node.type())
                        && node.id().endsWith("|" + trimmed))
                .map(ChunkGraph.GraphNode::id)
                .distinct()
                .toList();
        if (sections.size() > 1) {
            return null;
        }
        return sections.isEmpty() ? null : sections.get(0);
    }
}
