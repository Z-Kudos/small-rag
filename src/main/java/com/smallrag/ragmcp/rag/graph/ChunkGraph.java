package com.smallrag.ragmcp.rag.graph;

import com.smallrag.ragmcp.rag.chunking.TextTruncation;
import com.smallrag.ragmcp.rag.vectorstore.ChunkCatalog;
import com.smallrag.ragmcp.rag.vectorstore.ChunkSummary;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;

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
 *       重名跨目录时标记 {@code ambiguous}，见 {@link BuildResult#warnings}</li>
 * </ul>
 *
 * <p>本类是公开门面与图模型：全量建图与检索命中图在 {@link ChunkGraphBuilder}，
 * 全量图扩展在 {@link FullGraphExpander}，按需扩展在 {@link OnDemandGraphExpander}。
 * 节点/边工厂、metadata 解析与告警过滤等跨实现复用的辅助方法留在本类；
 * {@link #truncateForExport} 与 {@link #resolveSeed} 是纯查询辅助，不依赖建图/扩展实现，
 * 因此也保留在门面。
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
    static final String DOCUMENT_PREFIX = "document:";
    static final String SECTION_PREFIX = "section|";
    static final String HEADING_SEPARATOR = " > ";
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
        return ChunkGraphBuilder.build(chunks);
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
        return ChunkGraphBuilder.fromSearchHits(hits);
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
        return FullGraphExpander.expand(full, seed, depth, maxNodes);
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
        return OnDemandGraphExpander.expandFromCatalog(catalog, seed, depth, limit);
    }

    /**
     * 为导出截断全图：按边顺序收集两端节点直到 {@code limit}（保证保留的子图有边可用），
     * 剩余额度再按原节点顺序补齐孤立节点；最后只保留两端都被选中的边。
     *
     * <p>旧的“按插入序截节点再筛边”在文档数 ≥ limit 时只剩文档节点、零条边：
     * 建图先插入全部文档节点，而所有边至少一端是 chunk/section 节点。
     *
     * <p>纯查询辅助（不依赖建图/扩展实现），保留在门面。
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

    /**
     * 按 seed 字符串解析出节点 id；找不到返回 null。
     *
     * <p>纯查询辅助（不依赖建图/扩展实现），保留在门面；{@link FullGraphExpander} 直接复用。
     */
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

    static GraphNode chunkDocumentNode(String docId, Map<String, Object> metadata) {
        Map<String, Object> attrs = new LinkedHashMap<>();
        attrs.put("doc_id", docId);
        String source = stringField(metadata, "source");
        if (source != null) {
            attrs.put("source", source);
        }
        return new GraphNode(DOCUMENT_PREFIX + docId, "document", attrs);
    }

    static GraphNode sectionNode(String id, String docId, String headingPath,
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

    static GraphNode chunkNode(ChunkSummary chunk, String chunkType) {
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

    /**
     * 解析一个 chunk 的 links 元数据：唯一命中生成 {@code links_to} 边，
     * ambiguous 记入 warnings（{@code links_ambiguous: chunk=... target=... candidates=...}，
     * 格式只在此处维护，{@link #filterWarnings} 依赖它）。
     */
    static List<ResolvedLink> resolveLinks(String chunkId, String currentSource,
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

    static List<ChunkSummary> orderedChunks(List<ChunkSummary> chunks) {
        List<ChunkSummary> ordered = new ArrayList<>(chunks);
        // 树序与 rag_chunks 一致：先按父块序号，同一父块下父块在子块之前，再按子块序号。
        // 父块没有 chunk_index，若把它作为首键会永远排在子块之后。
        ordered.sort(Comparator
                .comparingInt((ChunkSummary c) -> intField(c.metadata(), "parent_index")
                        .orElse(Integer.MAX_VALUE))
                .thenComparingInt(c -> "parent".equals(c.metadata().get("chunk_type")) ? 0 : 1)
                .thenComparingInt(c -> intField(c.metadata(), "chunk_index")
                        .orElse(Integer.MAX_VALUE))
                .thenComparing(ChunkSummary::pointId));
        return ordered;
    }

    /**
     * warnings 只保留访问到的 chunk 的（{@code links_ambiguous: chunk=<id> ...}）。
     *
     * <p>不带 {@code chunk=} 标记的告警原样保留：它们要么是种子解析相关
     * （{@code heading_ambiguous}），要么是全局元数据诊断（{@code source_path_duplicate}，
     * 对任何 links_to 解析都相关，无法归属到单个 chunk）。
     */
    static List<String> filterWarnings(List<String> warnings, Set<String> visited) {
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

    private static String snippet(String text) {
        return snippet(text, MAX_LABEL);
    }

    static String snippet(String text, int maxChars) {
        return TextTruncation.snippet(text, maxChars);
    }

    static String stringField(Map<String, Object> metadata, String key) {
        Object value = metadata.get(key);
        if (value instanceof String string && !string.isBlank()) {
            return string;
        }
        return null;
    }

    private static Optional<Integer> intField(Map<String, Object> metadata, String key) {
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

    /** 已解析的链接：目标文档 id 与对应的 {@code links_to} 边。 */
    record ResolvedLink(String docId, GraphEdge edge) {
    }
}
