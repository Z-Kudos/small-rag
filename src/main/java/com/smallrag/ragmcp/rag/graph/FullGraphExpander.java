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
 * 全量图上的无向子图扩展：{@link ChunkGraph#expand} 的实现。
 *
 * <p>所有边（含 links_to）都按无向邻接；按需路径
 * {@link OnDemandGraphExpander} 的 links_to 只顺正向，两者除该差异外等价。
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
        String start = ChunkGraph.resolveSeed(full, seed);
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
}
