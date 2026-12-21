package com.smallrag.ragmcp.web;

import com.smallrag.ragmcp.rag.chunking.TextTruncation;
import com.smallrag.ragmcp.rag.edit.ChunkEditService;
import com.smallrag.ragmcp.rag.vectorstore.ChunkCatalog;
import com.smallrag.ragmcp.rag.vectorstore.ChunkSummary;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.Comparator;
import java.util.List;
import java.util.Map;

/**
 * 切片（chunk）可视化管理接口：按文档列出切片、查看单个切片、编辑与删除。
 *
 * <p>写操作复用 MCP 的 {@link ChunkEditService} 语义：编辑回写归档并整篇重切，
 * {@code expectedText} 防止基于过期快照覆盖；删除必须显式确认。父块不可直接编辑
 * （由服务层拒绝），列表里带类型供前端提示。
 *
 * @author zjk
 */
@RestController
@RequestMapping("/api/chunks")
public class ChunksController {

    /**
     * 列表预览的最大字符数。
     */
    private static final int PREVIEW_CHARS = 120;

    private final ChunkCatalog catalog;
    private final ChunkEditService editService;

    /**
     * @param catalog     切片目录（读取）
     * @param editService 切片编辑（写入）
     */
    public ChunksController(ChunkCatalog catalog, ChunkEditService editService) {
        this.catalog = catalog;
        this.editService = editService;
    }

    /**
     * 列出切片：按文档过滤，按文档内顺序排序。
     *
     * @param documentId 文档 id；为空时列出全部
     * @return 切片摘要列表（不含完整正文）
     */
    @GetMapping
    public List<ChunkItem> list(@RequestParam(name = "documentId", required = false) String documentId) {
        return catalog.listChunks(documentId).stream()
                .map(ChunkItem::of)
                // 父块在前、子块在后，各自按序号排列，便于按文档结构浏览
                .sorted(Comparator.comparingInt((ChunkItem item) -> "parent".equals(item.chunkType()) ? 0 : 1)
                        .thenComparing(item -> "parent".equals(item.chunkType())
                                ? item.parentIndex() : item.chunkIndex(),
                                Comparator.nullsLast(Comparator.naturalOrder()))
                        .thenComparing(ChunkItem::pointId))
                .toList();
    }

    /**
     * 读取单个切片（含完整正文与元数据）。
     *
     * @param pointId 切片 point id
     * @return 切片详情
     */
    @GetMapping("/point/{pointId}")
    public ChunkDetail detail(@PathVariable("pointId") String pointId) {
        ChunkSummary chunk = catalog.findByPointId(pointId)
                .orElseThrow(() -> new IllegalArgumentException("chunk 不存在: " + pointId));
        return ChunkDetail.of(chunk);
    }

    /**
     * 替换切片正文（回写归档并整篇重切）。
     *
     * @param pointId 切片 point id
     * @param request 新正文与可选的期望正文
     * @return 编辑回执
     */
    @PutMapping("/point/{pointId}")
    public ChunkEditService.ChunkEditReceipt edit(@PathVariable("pointId") String pointId,
            @RequestBody EditRequest request) {
        if (request == null) {
            throw new IllegalArgumentException("请求体不能为空");
        }
        return editService.editChunkReceipt(pointId, request.newText(), request.expectedText());
    }

    /**
     * 删除切片（对应文本段从归档原文移除并整篇重切）。
     *
     * @param pointId      切片 point id
     * @param confirm      必须为 true
     * @param expectedText 可选的期望正文
     * @return 删除回执
     */
    @DeleteMapping("/point/{pointId}")
    public ChunkEditService.ChunkEditReceipt delete(@PathVariable("pointId") String pointId,
            @RequestParam(name = "confirm", defaultValue = "false") boolean confirm,
            @RequestParam(name = "expectedText", required = false) String expectedText) {
        return editService.deleteChunkReceipt(pointId, confirm, expectedText);
    }

    private static String stringField(Map<String, Object> metadata, String key) {
        Object value = metadata.get(key);
        return value instanceof String string && !string.isBlank() ? string : null;
    }

    private static Long longField(Map<String, Object> metadata, String key) {
        Object value = metadata.get(key);
        return value instanceof Number number ? number.longValue() : null;
    }

    /**
     * 列表项：足够定位与区分，不传完整正文。
     *
     * @param pointId    切片 point id
     * @param chunkType  {@code parent} / {@code child} 等
     * @param headingPath 标题路径
     * @param parentId   父块 id
     * @param chunkIndex 子块序号
     * @param parentIndex 父块序号
     * @param textLength 正文字符数
     * @param preview    压缩空白后的前 120 字符
     */
    public record ChunkItem(String pointId, String chunkType, String headingPath, String parentId,
            Long chunkIndex, Long parentIndex, int textLength, String preview) {

        static ChunkItem of(ChunkSummary chunk) {
            String text = chunk.text() == null ? "" : chunk.text();
            Map<String, Object> metadata = chunk.metadata();
            return new ChunkItem(chunk.pointId(),
                    stringField(metadata, "chunk_type"),
                    stringField(metadata, "heading_path"),
                    stringField(metadata, "parent_id"),
                    longField(metadata, "chunk_index"),
                    longField(metadata, "parent_index"),
                    text.length(),
                    TextTruncation.atCodePoint(text.replaceAll("\\s+", " ").trim(), PREVIEW_CHARS));
        }
    }

    /**
     * 切片详情。
     *
     * @param pointId    切片 point id
     * @param documentId 所属文档 id
     * @param chunkType  切片类型
     * @param headingPath 标题路径
     * @param parentId   父块 id
     * @param chunkIndex 子块序号
     * @param parentIndex 父块序号
     * @param links      链接元数据
     * @param text       完整正文
     * @param metadata   原始元数据
     */
    public record ChunkDetail(String pointId, String documentId, String chunkType, String headingPath,
            String parentId, Long chunkIndex, Long parentIndex, Object links, String text,
            Map<String, Object> metadata) {

        static ChunkDetail of(ChunkSummary chunk) {
            Map<String, Object> metadata = chunk.metadata();
            return new ChunkDetail(chunk.pointId(),
                    stringField(metadata, "doc_id"),
                    stringField(metadata, "chunk_type"),
                    stringField(metadata, "heading_path"),
                    stringField(metadata, "parent_id"),
                    longField(metadata, "chunk_index"),
                    longField(metadata, "parent_index"),
                    metadata.get("links"),
                    chunk.text(),
                    metadata);
        }
    }

    /**
     * 编辑请求。
     *
     * @param newText      新正文；空串表示清空该片段
     * @param expectedText 期望的当前正文（非空时校验）
     */
    public record EditRequest(String newText, String expectedText) {
    }
}
