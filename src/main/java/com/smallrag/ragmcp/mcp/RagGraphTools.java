package com.smallrag.ragmcp.mcp;

import com.smallrag.ragmcp.rag.RagService;
import com.smallrag.ragmcp.rag.graph.ChunkGraph;
import com.smallrag.ragmcp.rag.vectorstore.ChunkCatalog;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.ai.mcp.annotation.McpTool;
import org.springframework.ai.mcp.annotation.McpToolParam;
import tools.jackson.databind.ObjectMapper;

import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * 切片图查询 MCP 工具：{@code rag_graph}（子图展开）与
 * {@code rag_graph_export}（全库导出）。
 *
 * <p>图构建与扩展委托给 {@link ChunkGraph}；depth 上限由 {@link ChunkGraph#MAX_DEPTH}
 * 单一来源定义（本类与 ChunkGraph 内部钳制共用），本类另负责 limit 钳制、
 * 空库提示与 JSON 输出。运行期故障收敛为 {@code {"error": "..."}} JSON。
 *
 * @author zjk
 */
@RequiredArgsConstructor
@Slf4j
public class RagGraphTools {

    /** 子图默认扩展步数。 */
    static final int DEFAULT_GRAPH_DEPTH = 1;

    /** 子图最大扩展步数（单一来源：{@link ChunkGraph#MAX_DEPTH}）。 */
    static final int MAX_GRAPH_DEPTH = ChunkGraph.MAX_DEPTH;

    /** 子图默认节点数上限。 */
    static final int DEFAULT_GRAPH_LIMIT = 500;

    /** 全库导出默认节点数上限。 */
    static final int DEFAULT_EXPORT_LIMIT = 1_000;

    /** 图查询与导出的节点数硬上限。 */
    static final int MAX_GRAPH_LIMIT = 5_000;

    private final RagService ragService;
    private final ChunkCatalog chunkCatalog;
    private final ObjectMapper objectMapper;

    /**
     * 子图查询：以 seed 为中心展开至多 depth 跳（depth 默认 1，最大 2）。
     *
     * @param seed  种子：{@code doc:<docId>}、{@code chunk:<pointId>}、{@code section|<docId>|<headingPath>}，
     *              或裸的文档 UUID / heading_path（包含"&gt;"时按章节匹配）
     * @param depth 扩展步数，默认 {@value #DEFAULT_GRAPH_DEPTH}，最大 {@value #MAX_GRAPH_DEPTH}；负数按 0
     * @param limit 节点数上限，默认 {@value #DEFAULT_GRAPH_LIMIT}，最大 {@value #MAX_GRAPH_LIMIT}
     * @return 包含 nodes、edges、warnings 的 JSON；nodes 不含正文，用 rag_get_chunk 看正文。
     *         知识库为空且 seed 未命中时返回 {@code {"note":"知识库为空"}}（没有 nodes/edges 字段）
     */
    @McpTool(name = "rag_graph", description = "以 seed（doc:<id> / chunk:<pointId> / section|<...> / heading_path）为中心展开子图，返回 nodes/edges JSON")
    public String ragGraph(
            @McpToolParam(description = "种子节点：doc:<uuid>、chunk:<pointId>、section|<docId>|<headingPath>，或裸文档 UUID/heading_path", required = true) String seed,
            @McpToolParam(description = "扩展步数，默认 " + DEFAULT_GRAPH_DEPTH + "，最大 " + MAX_GRAPH_DEPTH, required = false) Integer depth,
            @McpToolParam(description = "节点数上限，默认 " + DEFAULT_GRAPH_LIMIT + "，最大 " + MAX_GRAPH_LIMIT, required = false) Integer limit) {
        log.debug("MCP rag_graph 调用，seed={}, depth={}, limit={}", seed, depth, limit);
        String invalidSeed = McpToolSupport.requireNonBlank(objectMapper, "seed", seed);
        if (invalidSeed != null) {
            return invalidSeed;
        }
        return McpToolSupport.call(objectMapper, "图查询", () -> {
            int effectiveDepth = depth == null ? DEFAULT_GRAPH_DEPTH
                    : Math.max(0, Math.min(MAX_GRAPH_DEPTH, depth));
            int effectiveLimit = limit == null ? DEFAULT_GRAPH_LIMIT
                    : Math.max(1, Math.min(MAX_GRAPH_LIMIT, limit));
            Optional<ChunkGraph.BuildResult> graph = ChunkGraph.expandFromCatalog(
                    chunkCatalog, seed, effectiveDepth, effectiveLimit);
            if (graph.isPresent()) {
                return graphJson(graph.get());
            }
            if (ragService.isKnowledgeBaseEmpty()) {
                // 空库时种子自然匹配不到任何节点：给出“知识库为空”而不是误导性的 seed 错误
                return objectMapper.writeValueAsString(Map.of("note", "知识库为空"));
            }
            return McpToolSupport.error(objectMapper, "seed 不匹配任何节点: " + seed);
        });
    }

    /**
     * 导出全库图 JSON（nodes/edges）：documents 层、sections 层、chunks 层。
     *
     * <p>图始终从全库 chunk 构建（全量扫描）；{@code limit} 只截断输出，
     * 不降低构图的内存与耗时。
     *
     * @param limit 节点数上限，默认 {@value #DEFAULT_EXPORT_LIMIT}，最大 {@value #MAX_GRAPH_LIMIT}；
     *              只截断输出，超限标 truncated=true
     * @return 包含 nodes、edges、warnings、truncated 的 JSON
     */
    @McpTool(name = "rag_graph_export", description = "导出全库切片图 JSON（documents/sections/chunks 三层 + contains/section/parent_of/links_to 边），供外部可视化")
    public String ragGraphExport(
            @McpToolParam(description = "节点数上限（仅截断输出，图仍从全库构建），默认 " + DEFAULT_EXPORT_LIMIT + "，最大 " + MAX_GRAPH_LIMIT, required = false) Integer limit) {
        log.debug("MCP rag_graph_export 调用，limit={}", limit);
        return McpToolSupport.call(objectMapper, "图导出", () -> {
            ChunkGraph.BuildResult full = ChunkGraph.build(chunkCatalog.listChunks(null));
            int effectiveLimit = limit == null ? DEFAULT_EXPORT_LIMIT
                    : Math.max(1, Math.min(MAX_GRAPH_LIMIT, limit));
            boolean truncated = full.nodes().size() > effectiveLimit;
            List<ChunkGraph.GraphNode> nodes = truncated
                    ? full.nodes().subList(0, effectiveLimit) : full.nodes();
            Set<String> nodeIds = new HashSet<>(nodes.size());
            for (ChunkGraph.GraphNode node : nodes) {
                nodeIds.add(node.id());
            }
            List<ChunkGraph.GraphEdge> edges = full.edges().stream()
                    .filter(edge -> nodeIds.contains(edge.from()) && nodeIds.contains(edge.to()))
                    .toList();
            Map<String, Object> out = new LinkedHashMap<>();
            out.put("nodes", nodes);
            out.put("edges", edges);
            out.put("warnings", full.warnings());
            out.put("truncated", truncated);
            return objectMapper.writeValueAsString(out);
        });
    }

    /**
     * 把图构建结果序列化为 JSON。
     *
     * @param result 图构建结果
     * @return 包含 nodes、edges、warnings 的 JSON
     * @throws RuntimeException 序列化失败时由 {@link McpToolSupport#call} 统一收敛为 {@code 图查询失败: ...}
     */
    private String graphJson(ChunkGraph.BuildResult result) {
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("nodes", result.nodes());
        data.put("edges", result.edges());
        data.put("warnings", result.warnings());
        return objectMapper.writeValueAsString(data);
    }
}
