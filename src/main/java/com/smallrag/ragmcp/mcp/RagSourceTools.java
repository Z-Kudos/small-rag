package com.smallrag.ragmcp.mcp;

import com.smallrag.ragmcp.rag.RagService;
import com.smallrag.ragmcp.rag.sources.SourceSyncService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.ai.mcp.annotation.McpTool;
import org.springframework.ai.mcp.annotation.McpToolParam;
import tools.jackson.databind.ObjectMapper;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 文档生命周期与目录导入 MCP 工具：{@code rag_ingest}、{@code rag_update}、
 * {@code rag_delete}、{@code rag_list}、{@code rag_sync_sources}、{@code rag_sync_status}。
 *
 * <p>{@code rag_delete} 在删除向量与归档后同步清理目录导入状态（墓碑），
 * 因此同时依赖 {@link RagService} 与 {@link SourceSyncService}；运行期故障收敛为
 * {@code {"error": "..."}} JSON。
 *
 * @author zjk
 */
@RequiredArgsConstructor
@Slf4j
public class RagSourceTools {

    private final RagService ragService;
    private final SourceSyncService sourceSyncService;
    private final ObjectMapper objectMapper;

    /**
     * 将一段纯文本按配置的切分策略切块后写入知识库。
     *
     * @param text     要入库的文本
     * @param metadata 文档元数据，例如 source、title
     * @return 包含 documentId、chunkCount 与 parentCount 的 JSON
     */
    @McpTool(name = "rag_ingest", description = "新增文档：按配置的切分策略写入知识库并归档原文，可附带 source/title 等元数据")
    public String ragIngest(
            @McpToolParam(description = "要入库的文本", required = true) String text,
            @McpToolParam(description = "文档元数据键值对，可为空", required = false) Map<String, String> metadata) {
        log.debug("MCP rag_ingest 调用，textLength={}", text == null ? 0 : text.length());
        return McpToolSupport.call(objectMapper, "入库",
                () -> McpToolSupport.ingestResult(objectMapper, ragService.ingest(text, metadata)));
    }

    /**
     * 更新已归档文档的文本与元数据，并立即按当前切分策略重建向量。
     *
     * @param documentId 文档 id（UUID）
     * @param text       新的完整文本
     * @param metadata   新元数据；不传时保留原元数据
     * @return 更新后的 documentId、chunkCount、parentCount
     */
    @McpTool(name = "rag_update", description = "更新已归档文档文本（text 必传完整新文本），可同时更新元数据，并立即按当前策略重建该文档的向量")
    public String ragUpdate(
            @McpToolParam(description = "文档 id（UUID）", required = true) String documentId,
            @McpToolParam(description = "新的完整文本", required = true) String text,
            @McpToolParam(description = "新元数据；不传则保留原元数据", required = false) Map<String, String> metadata) {
        log.debug("MCP rag_update 调用，documentId={}, textLength={}", documentId, text == null ? 0 : text.length());
        String invalidDocumentId = McpToolSupport.requireNonBlank(objectMapper, "documentId", documentId);
        if (invalidDocumentId != null) {
            return invalidDocumentId;
        }
        return McpToolSupport.call(objectMapper, "更新",
                () -> McpToolSupport.ingestResult(objectMapper, ragService.update(documentId, text, metadata)));
    }

    /**
     * 删除文档的全部向量和原文归档。
     *
     * <p>归档删除失败时服务层会复位切分签名，文档在下次启动重新入库（恢复向量）；
     * 回执中的 {@code deleted} 仅在归档删除成功（或无需删除）时为 true。
     * 删除后记录目录导入墓碑（源文件不变时不再自动重新导入）；记录失败不影响删除结果，
     * 只以 {@code tombstoneCleaned=false} 告警——该字段为既有契约名，
     * {@code tombstoneCleaned=true} 表示墓碑已记录（或不需要墓碑），并非墓碑被清除。
     *
     * <p>不设 {@code confirm} 门：documentId 是精确且不可猜测的 UUID，重复删除幂等
     * （{@code documentExisted=false}），新增必填参数还会破坏已发布的工具契约；
     * 需要二次确认的客户端可先用 rag_list 核对。
     *
     * @param documentId 文档 id（UUID）
     * @return 删除回执：documentId、deleted、documentExisted、archiveStatus、tombstoneCleaned
     */
    @McpTool(name = "rag_delete", description = "按 documentId 删除文档的全部向量和原文归档；tombstoneCleaned=true 表示墓碑已记录（后续目录同步不会自动复活该文档），并非墓碑已清除")
    public String ragDelete(
            @McpToolParam(description = "文档 id（UUID）", required = true) String documentId) {
        log.debug("MCP rag_delete 调用，documentId={}", documentId);
        String invalidDocumentId = McpToolSupport.requireNonBlank(objectMapper, "documentId", documentId);
        if (invalidDocumentId != null) {
            return invalidDocumentId;
        }
        return McpToolSupport.call(objectMapper, "删除", () -> {
            RagService.DeleteResult result = ragService.delete(documentId);
            Map<String, Object> data = new LinkedHashMap<>();
            data.put("documentId", documentId);
            data.put("deleted", result.archiveStatus() != RagService.ArchiveStatus.FAILED);
            data.put("documentExisted", result.documentExisted());
            data.put("archiveStatus", archiveStatus(result.archiveStatus()));
            data.put("tombstoneCleaned", recordTombstone(documentId));
            return objectMapper.writeValueAsString(data);
        });
    }

    /**
     * 记录目录导入墓碑（删除后源文件内容不变时不再自动重新导入）；失败只记日志并返回 false，
     * 不覆盖已完成的删除回执。
     *
     * <p>真实读写失败（如状态文件不可写）通过返回值上报，
     * 不再被服务自己吞掉后误报 {@code tombstoneCleaned=true}；文档不在目录导入状态中
     * 或已无对应源文件时属于“无需墓碑”，返回 true。
     * 方法名为 record 而非 clear：被调方从增量状态移除文档并写入墓碑，true 表示
     * 墓碑已写入或无需墓碑（目录导入未启用、文档从未纳入目录导入时）。
     *
     * @return 墓碑已记录（或无需墓碑）时为 true
     */
    private boolean recordTombstone(String documentId) {
        try {
            return sourceSyncService.removeFromState(documentId);
        } catch (RuntimeException e) {
            log.warn("删除文档后记录目录导入墓碑失败: docId={}, 原因={}", documentId, e.toString());
            return false;
        }
    }

    /**
     * 分页列出已归档文档。
     *
     * @param limit  每页数量，默认 20，最大 100（非正数按 20）
     * @param offset 偏移量，默认 0（负数按 0）
     * @return 文档摘要分页 JSON
     */
    @McpTool(name = "rag_list", description = "分页列出已归档文档的 id、元数据、切分签名和文本长度")
    public String ragList(
            @McpToolParam(description = "每页数量，默认 20，最大 100（非正数按 20）", required = false) Integer limit,
            @McpToolParam(description = "偏移量，默认 0（负数按 0）", required = false) Integer offset) {
        log.debug("MCP rag_list 调用，limit={}, offset={}", limit, offset);
        return McpToolSupport.call(objectMapper, "查询",
                () -> objectMapper.writeValueAsString(ragService.listDocuments(limit, offset)));
    }

    /**
     * 异步触发一次目录导入：扫描配置的多个 Markdown 源目录，按文件指纹增量解析、切分并建立索引。
     * 立即返回受理结果，用 {@code rag_sync_status} 查询进度与统计。
     *
     * @param force true 时忽略文件指纹，重新切分所有源文件；默认 false
     * @return 受理结果（accepted/runId/message）
     */
    @McpTool(name = "rag_sync_sources", description = "异步扫描配置的多个 Markdown 源目录：按文件指纹增量解析、切分并建立索引；force=true 忽略指纹并绕过 max-files-per-scan 重新切分全部文件；立即返回，用 rag_sync_status 查询进度")
    public String ragSyncSources(
            @McpToolParam(description = "true 时忽略文件指纹强制重新切分（同时绕过单轮文件数上限）；默认 false（仅处理新增/变更文件）", required = false) Boolean force) {
        log.debug("MCP rag_sync_sources 调用，force={}", force);
        return McpToolSupport.call(objectMapper, "目录导入",
                () -> objectMapper.writeValueAsString(sourceSyncService.syncAsync(Boolean.TRUE.equals(force))));
    }

    /**
     * 查询目录导入状态：是否启用/运行/排队、最近一次触发与扫描统计、错误。
     *
     * @return 状态 JSON；未启用时 {@code enabled=false}
     */
    @McpTool(name = "rag_sync_status", description = "查询目录导入状态：是否启用/运行/排队、最近一次触发、扫描统计与错误")
    public String ragSyncStatus() {
        log.debug("MCP rag_sync_status 调用");
        return McpToolSupport.call(objectMapper, "查询目录导入状态",
                () -> objectMapper.writeValueAsString(sourceSyncService.status()));
    }

    private static String archiveStatus(RagService.ArchiveStatus status) {
        return switch (status) {
            case DELETED -> "deleted";
            case NOT_FOUND -> "not-found";
            case DISABLED -> "disabled";
            case FAILED -> "failed";
        };
    }
}
