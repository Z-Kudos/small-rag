package com.smallrag.ragmcp.mcp;

import com.smallrag.ragmcp.rag.RagService;
import com.smallrag.ragmcp.rag.reindex.ReindexTaskService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.ai.mcp.annotation.McpTool;
import org.springframework.ai.mcp.annotation.McpToolParam;
import tools.jackson.databind.ObjectMapper;

import java.util.Map;
import java.util.Optional;

/**
 * 异步重建任务 MCP 工具：{@code rag_reindex}、{@code rag_rebuild}、
 * {@code rag_task_status}、{@code rag_task_resume}、{@code rag_task_cancel}。
 *
 * <p>单篇重建同步走 {@link RagService}，全量重建与任务控制走
 * {@link ReindexTaskService}；运行期故障收敛为 {@code {"error": "..."}} JSON。
 *
 * @author zjk
 */
@RequiredArgsConstructor
@Slf4j
public class RagTaskTools {

    private final RagService ragService;
    private final ReindexTaskService reindexTaskService;
    private final ObjectMapper objectMapper;

    /**
     * 手动重建向量：指定 documentId 时同步重建单篇；不传时提交异步任务重建全部归档文档。
     *
     * @param documentId 文档 id；不传（null）表示全部异步重建；空白串会被拒绝
     * @return 单篇返回 documentId/chunkCount/parentCount JSON 回执；全部返回任务快照（含 taskId），用 rag_task_status 查询进度
     */
    @McpTool(name = "rag_reindex", description = "手动重建向量：传 documentId 同步重建单篇；不传则提交异步任务重建全部已归档文档，返回 taskId，用 rag_task_status 查询进度")
    public String ragReindex(
            @McpToolParam(description = "文档 id（UUID）；不传表示异步重建全部，空白串会被拒绝", required = false) String documentId) {
        log.debug("MCP rag_reindex 调用，documentId={}", documentId);
        if (documentId != null && documentId.isBlank()) {
            return McpToolSupport.error(objectMapper, "documentId 空白时请改为不传该参数（不传表示异步重建全部）");
        }
        return McpToolSupport.call(objectMapper, "重建", () -> {
            if (documentId == null) {
                return objectMapper.writeValueAsString(reindexTaskService.submit("reindex", false));
            }
            return McpToolSupport.ingestResult(objectMapper, ragService.reindexDocument(documentId));
        });
    }

    /**
     * 全量重建：清空当前集合中由本服务写入的片段，再按归档异步重建全部文档。
     *
     * @param confirm 必须为 true，防止误清空知识库
     * @return 任务快照（含 taskId），用 rag_task_status 查询进度
     */
    @McpTool(name = "rag_rebuild", description = "全量重建：清空当前集合中由 small-rag 写入的片段后按归档异步重建；必须 confirm=true，返回 taskId，用 rag_task_status 查询进度")
    public String ragRebuild(
            @McpToolParam(description = "必须显式传 true，防止误清空知识库", required = true) Boolean confirm) {
        log.debug("MCP rag_rebuild 调用，confirm={}", confirm);
        if (!Boolean.TRUE.equals(confirm)) {
            return McpToolSupport.error(objectMapper, "必须传 confirm=true 才能执行全量重建");
        }
        return McpToolSupport.call(objectMapper, "全量重建",
                () -> objectMapper.writeValueAsString(reindexTaskService.submit("rebuild", true)));
    }

    /**
     * 查询重建任务进度：传 taskId 查指定任务，不传返回最近一次任务。
     *
     * @param taskId 任务 id；为空表示最近一次任务
     * @return 任务快照（status、total、processed、percent、succeeded、failed、currentDocumentId、
     *         lastProgressAt、stalled、cancelRequested、revoked、lockReleaseAt 等）；
     *         从未执行过重建时返回 {@code status=IDLE}；指定 taskId 查不到（拼错或已被
     *         最近 20 条上限清理）时返回 {@code {"error":"任务不存在或已被清理: <id>"}}
     */
    @McpTool(name = "rag_task_status", description = "查询重建任务进度：传 taskId 查指定任务，不传返回最近一次任务；返回 status/total/processed/percent/stalled/cancelRequested/revoked/lockReleaseAt，无任务时 status=IDLE")
    public String ragTaskStatus(
            @McpToolParam(description = "任务 id；为空表示最近一次重建任务", required = false) String taskId) {
        log.debug("MCP rag_task_status 调用，taskId={}", taskId);
        return McpToolSupport.call(objectMapper, "查询任务", () -> {
            Optional<ReindexTaskService.ReindexTaskView> task = reindexTaskService.status(taskId);
            if (task.isPresent()) {
                return objectMapper.writeValueAsString(task.get());
            }
            if (taskId != null && !taskId.isBlank()) {
                // 与“从未执行过任务”区分：拼错或被 LRU 清理的 id 不能伪装成 IDLE
                return McpToolSupport.error(objectMapper, "任务不存在或已被清理: " + taskId);
            }
            return objectMapper.writeValueAsString(Map.of("status", "IDLE"));
        });
    }

    /**
     * 请求取消正在执行的重建任务；协作式，当前文档处理完后在文档边界停止。
     *
     * @param taskId 任务 id；为空表示最近一次任务
     * @return 收到取消请求后的任务快照（cancelRequested=true）
     */
    @McpTool(name = "rag_task_cancel", description = "取消重建任务：运行中为协作式（当前文档处理完后停止）；interrupted 任务立即置为 cancelled 并释放写锁")
    public String ragTaskCancel(
            @McpToolParam(description = "任务 id；为空表示最近一次重建任务", required = false) String taskId) {
        log.debug("MCP rag_task_cancel 调用，taskId={}", taskId);
        return McpToolSupport.call(objectMapper, "取消任务",
                () -> objectMapper.writeValueAsString(reindexTaskService.cancel(taskId)));
    }

    /**
     * 续接重启前未完成的重建任务（status=interrupted），从上次成功的文档之后继续，不重新清空。
     *
     * @param taskId 任务 id；为空表示最近一次任务
     * @return 续接后的任务快照
     */
    @McpTool(name = "rag_task_resume", description = "续接重启前未完成的重建任务（status=interrupted）：跳过已成功文档继续重建，不重新清空；传 taskId 指定任务，不传表示最近一次")
    public String ragTaskResume(
            @McpToolParam(description = "任务 id；为空表示最近一次重建任务", required = false) String taskId) {
        log.debug("MCP rag_task_resume 调用，taskId={}", taskId);
        return McpToolSupport.call(objectMapper, "续接任务",
                () -> objectMapper.writeValueAsString(reindexTaskService.resume(taskId)));
    }
}
