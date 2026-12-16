package com.smallrag.ragmcp.mcp;

import com.smallrag.ragmcp.rag.Exceptions;
import com.smallrag.ragmcp.rag.QueryUnavailableException;
import com.smallrag.ragmcp.rag.RagService;
import com.smallrag.ragmcp.rag.chunking.TextTruncation;
import com.smallrag.ragmcp.rag.edit.ChunkEditService;
import com.smallrag.ragmcp.rag.graph.ChunkGraph;
import com.smallrag.ragmcp.rag.vectorstore.ChunkCatalog;
import com.smallrag.ragmcp.rag.vectorstore.ChunkSummary;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.ai.document.Document;
import org.springframework.ai.mcp.annotation.McpTool;
import org.springframework.ai.mcp.annotation.McpToolParam;
import tools.jackson.databind.ObjectMapper;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 检索与 chunk 读写 MCP 工具：{@code rag_query}、{@code rag_search}、
 * {@code rag_chunks}、{@code rag_get_chunk}、{@code rag_edit_chunk}、
 * {@code rag_delete_chunk}。
 *
 * <p>只依赖向量（Embedding）模型与 chunk 目录/编辑服务，不调用 Chat / 生成模型。
 * 运行期故障收敛为 {@code {"error": "..."}} JSON；{@code rag_query} 保持纯文本契约。
 *
 * @author zjk
 */
@RequiredArgsConstructor
@Slf4j
public class RagRetrievalTools {

    /** rag_chunks 默认返回条数。 */
    static final int DEFAULT_CHUNK_LIMIT = 200;

    /** rag_chunks 最大返回条数。 */
    static final int MAX_CHUNK_LIMIT = 500;

    /** rag_chunks 每个片段摘要的最大字符数。 */
    static final int CHUNK_SNIPPET_CHARS = 200;

    private final RagService ragService;
    private final ChunkEditService chunkEditService;
    private final ChunkCatalog chunkCatalog;
    private final ObjectMapper objectMapper;

    /**
     * 检索知识库并返回增强上下文（不调用生成模型）。
     *
     * @param query    自然语言查询（必填，不能为空白）
     * @param topK     返回的参考片段数量，缺省使用服务端默认值（非正数同样按默认值）
     * @param tags     标签过滤（命中任一）；可用 rag_list_tags 查看可用标签
     * @param category 分类过滤（单值）
     * @return 带编号、来源与相似度的上下文；知识库为空时返回“未检索到相关内容”
     */
    @McpTool(name = "rag_query", description = "检索知识库并返回带来源的增强上下文；支持 tags/category 过滤；不调用生成模型，空库返回未检索到相关内容")
    public String ragQuery(
            @McpToolParam(description = "自然语言查询", required = true) String query,
            @McpToolParam(description = "返回的参考片段数量，缺省使用服务端配置（默认 4，非正数按默认值）", required = false) Integer topK,
            @McpToolParam(description = "标签列表，命中任一即保留；可用 rag_list_tags 查看可用标签", required = false) List<String> tags,
            @McpToolParam(description = "分类过滤（单值），可用 rag_list_tags 查看", required = false) String category) {
        log.debug("MCP rag_query 调用，queryLength={}, topK={}, tags={}, category={}",
                query == null ? 0 : query.length(), topK, tags, category);
        if (query == null || query.isBlank()) {
            // 纯文本契约：与运行期失败同一前缀，不返回 JSON
            return "查询失败: query 不能为空";
        }
        try {
            return ragService.query(query, topK, tags, category);
        } catch (QueryUnavailableException e) {
            log.warn("MCP rag_query 不可用: 原因={}", e.getMessage());
            // 纯文本契约不走 McpToolSupport.error：出口脱敏须在此显式执行（F-2-4）
            return "查询失败: " + McpToolSupport.redactSecrets(e.getMessage());
        } catch (Exception e) {
            log.warn("MCP rag_query 失败: 原因={}", e.toString());
            return "查询失败: " + McpToolSupport.redactSecrets(Exceptions.rootMessage(e));
        }
    }

    /**
     * 仅做向量检索，返回命中分块及其相似度，供需要自行控制 prompt 的 Agent 使用。
     *
     * @param query    自然语言查询（必填，不能为空白）
     * @param topK     返回片段数量，缺省使用服务端默认值（非正数同样按默认值）
     * @param expand   Parent-Child 策略下是否展开为去重后的父块结果
     * @param expandGraph true 时在结果中附加命中片段的结构图（nodes/edges）
     * @param tags     标签过滤（命中任一）
     * @param category 分类过滤（单值）
     * @return 包含 query、hitCount、hits 的 JSON
     */
    @McpTool(name = "rag_search", description = "对知识库做语义检索，返回命中分块（含相似度、来源元数据）；支持 tags/category 过滤；Parent-Child 策略下默认按父块去重返回；expandGraph=true 时附加命中片段结构图")
    public String ragSearch(
            @McpToolParam(description = "自然语言查询", required = true) String query,
            @McpToolParam(description = "返回片段数量，缺省使用服务端配置（默认 4，非正数按默认值）", required = false) Integer topK,
            @McpToolParam(description = "Parent-Child 策略下是否展开为去重后的父块，缺省 true；传 false 返回原始子块命中", required = false) Boolean expand,
            @McpToolParam(description = "true 时附加命中片段的结构（节点/边 JSON）：含文档、章节与命中 chunk；用于 Agent 理解上下文", required = false) Boolean expandGraph,
            @McpToolParam(description = "标签列表，命中任一即保留；可用 rag_list_tags 查看", required = false) List<String> tags,
            @McpToolParam(description = "分类过滤（单值），可用 rag_list_tags 查看", required = false) String category) {
        log.debug("MCP rag_search 调用，queryLength={}, topK={}, expand={}, expandGraph={}, tags={}, category={}",
                query == null ? 0 : query.length(), topK, expand, expandGraph, tags, category);
        String invalidQuery = McpToolSupport.requireNonBlank(objectMapper, "query", query);
        if (invalidQuery != null) {
            return invalidQuery;
        }
        return McpToolSupport.call(objectMapper, "检索", () -> {
            try {
                List<Document> documents = ragService.search(query, topK, !Boolean.FALSE.equals(expand), tags, category);
                List<Map<String, Object>> hits = new ArrayList<>(documents.size());
                for (Document document : documents) {
                    Map<String, Object> hit = new LinkedHashMap<>();
                    hit.put("id", document.getId());
                    hit.put("score", document.getScore());
                    hit.put("text", document.getText());
                    hit.put("metadata", document.getMetadata());
                    hits.add(hit);
                }
                Map<String, Object> data = new LinkedHashMap<>();
                data.put("query", query);
                data.put("hitCount", hits.size());
                data.put("hits", hits);
                if (Boolean.TRUE.equals(expandGraph)) {
                    data.put("graph", ChunkGraph.fromSearchHits(hits));
                }
                return objectMapper.writeValueAsString(data);
            } catch (QueryUnavailableException e) {
                log.warn("MCP rag_search 不可用: 原因={}", e.getMessage());
                return McpToolSupport.error(objectMapper, e.getMessage());
            }
        });
    }

    /**
     * 列出某文档的 chunk 树（含正文前 200 字符、父子关系、heading 路径、链接）。
     *
     * @param documentId 文档 id（UUID），来自 rag_search 命中的 doc_id
     * @param limit      最多返回的 chunk 数，默认 {@value #DEFAULT_CHUNK_LIMIT}，最大 {@value #MAX_CHUNK_LIMIT}，非正数按 1；
     *                   仅截断输出，仍会加载并排序该文档全部 chunk
     * @return 包含 documentId、count、chunks 的 JSON；chunks 中 pointId 可用于 rag_get_chunk/rag_edit_chunk/rag_delete_chunk。
     *         文档不存在或无片段（chunks 为空）时附加 {@code note} 提示 documentId 可能拼错，与非空成功可区分
     */
    @McpTool(name = "rag_chunks", description = "列出某文档的 chunk 树（含点 id、index、类型、heading_path、links），用于 Agent 定位要编辑的 chunk；文档无 chunk 时回执含 note 提示")
    public String ragChunks(
            @McpToolParam(description = "文档 id（UUID），来自 rag_search/rag_list 的 doc_id", required = true) String documentId,
            @McpToolParam(description = "最多返回的 chunk 数，默认 " + DEFAULT_CHUNK_LIMIT + "，最大 " + MAX_CHUNK_LIMIT + "；非正数按 1。仅截断输出：仍会加载并排序该文档全部 chunk", required = false) Integer limit) {
        String invalidDocumentId = McpToolSupport.requireNonBlank(objectMapper, "documentId", documentId);
        if (invalidDocumentId != null) {
            return invalidDocumentId;
        }
        return McpToolSupport.call(objectMapper, "列出 chunk", () -> {
            List<ChunkSummary> chunks = chunkCatalog.listChunks(documentId);
            int effective = limit == null ? DEFAULT_CHUNK_LIMIT
                    : Math.max(1, Math.min(MAX_CHUNK_LIMIT, limit));
            List<Map<String, Object>> items = new ArrayList<>(Math.min(chunks.size(), effective));
            List<ChunkSummary> ordered = new ArrayList<>(chunks);
            // 树序：先按父块序号，同一父块下父块在子块之前，再按子块序号。
            // 父块没有 chunk_index，若把它作为首键会永远排在子块之后。
            ordered.sort(Comparator
                    .comparingInt((ChunkSummary c) -> intField(c.metadata(), "parent_index"))
                    .thenComparingInt(c -> "parent".equals(c.metadata().get("chunk_type")) ? 0 : 1)
                    .thenComparingInt(c -> intField(c.metadata(), "chunk_index"))
                    .thenComparing(ChunkSummary::pointId));
            for (ChunkSummary chunk : ordered) {
                if (items.size() >= effective) {
                    break;
                }
                Map<String, Object> item = new LinkedHashMap<>();
                item.put("pointId", chunk.pointId());
                item.put("type", stringField(chunk.metadata(), "chunk_type"));
                item.put("parentId", stringField(chunk.metadata(), "parent_id"));
                item.put("parentIndex", chunk.metadata().get("parent_index"));
                item.put("chunkIndex", chunk.metadata().get("chunk_index"));
                item.put("headingPath", stringField(chunk.metadata(), "heading_path"));
                item.put("text", TextTruncation.snippet(chunk.text(), CHUNK_SNIPPET_CHARS));
                item.put("links", chunk.metadata().get("links"));
                items.add(item);
            }
            Map<String, Object> data = new LinkedHashMap<>();
            data.put("documentId", documentId);
            data.put("count", items.size());
            data.put("truncated", chunks.size() > items.size());
            data.put("chunks", items);
            if (chunks.isEmpty()) {
                // F-2-2：未知 documentId 与真实空文档在本层无法低成本区分，至少让回执显式提示
                data.put("note", "未找到该文档的 chunk（documentId 可能拼错或文档不存在）: " + documentId);
            }
            return objectMapper.writeValueAsString(data);
        });
    }

    /**
     * 读取单个 chunk 的完整内容与元数据（含 links、heading_path、parent_id）。
     *
     * @param pointId chunk 的点 id（来自 rag_chunks 输出的 pointId，或 rag_search 命中的 id）
     * @return 包含 pointId、text、docId、chunkType、parentId、links 的 JSON
     */
    @McpTool(name = "rag_get_chunk", description = "读取单个 chunk 的正文与元数据；编辑前必读，用于生成 expectedText")
    public String ragGetChunk(
            @McpToolParam(description = "chunk 点 id（pointId），来自 rag_chunks / rag_search 的 id", required = true) String pointId) {
        String invalidPointId = McpToolSupport.requireNonBlank(objectMapper, "pointId", pointId);
        if (invalidPointId != null) {
            return invalidPointId;
        }
        return McpToolSupport.call(objectMapper, "读取 chunk",
                () -> chunkEditService.getChunk(pointId));
    }

    /**
     * 编辑某个 chunk 的正文（回写归档原文，按当前切分签名整篇重切）。
     *
     * <p>{@code expectedText} 非空时必须与当前 chunk 内容一致，否则拒绝；用于防止基于过期快照覆盖更新的内容。
     *
     * @param pointId      目标 chunk 的点 id
     * @param newText      要替换的新正文（空串代表清空该片段，null 会被拒绝）
     * @param expectedText 非空时必须与当前 chunk 内容完全一致；不一致返回错误并附当前内容
     * @return 包含 documentId、chunkCount、parentCount、chunkingSignature 的 JSON 回执
     */
    @McpTool(name = "rag_edit_chunk", description = "编辑 chunk 正文：expectedText 非空时必须与当前内容一致，不传则直接覆盖（建议先 rag_get_chunk 读取当前内容）；newText 空串清空、null 拒绝，无 confirm 门；回写归档后按当前切分签名整篇重切")
    public String ragEditChunk(
            @McpToolParam(description = "目标 chunk 的 pointId（来自 rag_chunks / rag_get_chunk）", required = true) String pointId,
            @McpToolParam(description = "要替换的新正文（空串代表清空该片段，null 会被拒绝）", required = true) String newText,
            @McpToolParam(description = "非空时必须与当前 chunk 内容完全一致；不一致则拒绝并返回当前内容", required = false) String expectedText) {
        String invalidPointId = McpToolSupport.requireNonBlank(objectMapper, "pointId", pointId);
        if (invalidPointId != null) {
            return invalidPointId;
        }
        return McpToolSupport.call(objectMapper, "编辑 chunk",
                () -> chunkEditService.editChunk(pointId, newText, expectedText));
    }

    /**
     * 从归档原文删除某个 chunk 对应的文本段（后整篇重切）。
     *
     * <p>必须显式 {@code confirm=true}，与 rag_rebuild 一致；不可撤销（归档中该段已删除，仅能从外部原文重新入库恢复）。
     *
     * @param pointId     目标 chunk 的点 id
     * @param confirm     必须为 true 才执行
     * @param expectedText 非空时必须与当前 chunk 内容一致
     * @return 包含 documentId、chunkCount、parentCount 的 JSON 回执
     */
    @McpTool(name = "rag_delete_chunk", description = "删除某个 chunk（从归档原文删除该段并重切）；必须 confirm=true；不可撤销")
    public String ragDeleteChunk(
            @McpToolParam(description = "目标 chunk 的 pointId", required = true) String pointId,
            @McpToolParam(description = "必须为 true 才执行删除；否则返回错误说明", required = true) Boolean confirm,
            @McpToolParam(description = "非空时必须与当前 chunk 内容完全一致；不一致则拒绝并返回当前内容", required = false) String expectedText) {
        String invalidPointId = McpToolSupport.requireNonBlank(objectMapper, "pointId", pointId);
        if (invalidPointId != null) {
            return invalidPointId;
        }
        return McpToolSupport.call(objectMapper, "删除 chunk",
                () -> chunkEditService.deleteChunk(pointId, Boolean.TRUE.equals(confirm), expectedText));
    }

    private static int intField(Map<String, Object> metadata, String key) {
        Object value = metadata.get(key);
        if (value instanceof Number number) {
            return number.intValue();
        }
        if (value instanceof String string) {
            try {
                return Integer.parseInt(string.trim());
            } catch (NumberFormatException e) {
                return Integer.MAX_VALUE;
            }
        }
        return Integer.MAX_VALUE;
    }

    private static String stringField(Map<String, Object> metadata, String key) {
        Object value = metadata.get(key);
        return value instanceof String string && !string.isBlank() ? string : null;
    }
}
