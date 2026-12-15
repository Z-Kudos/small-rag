package com.smallrag.ragmcp.mcp;

import com.smallrag.ragmcp.rag.RagService;
import com.smallrag.ragmcp.rag.reindex.ReindexTaskService;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.ObjectMapper;

import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/**
 * 重建任务 MCP 工具的单元测试。
 *
 * @author zjk
 */
class RagTaskToolsTest {

    private final RagService ragService = mock(RagService.class);
    private final ReindexTaskService reindexTaskService = mock(ReindexTaskService.class);
    private final RagTaskTools tools =
            new RagTaskTools(ragService, reindexTaskService, new ObjectMapper());

    @Test
    void rebuildRequiresExplicitConfirmation() {
        assertThat(tools.ragRebuild(false)).contains("confirm=true");
        verifyNoInteractions(ragService, reindexTaskService);
    }

    @Test
    void rebuildSubmitsAsyncTask() {
        when(reindexTaskService.submit("rebuild", true)).thenReturn(taskView("task-1", "rebuild", "queued", 0));

        assertThat(tools.ragRebuild(true))
                .contains("\"taskId\":\"task-1\"")
                .contains("\"mode\":\"rebuild\"")
                .contains("\"status\":\"queued\"");
    }

    @Test
    void reindexWithoutDocumentIdSubmitsAsyncTask() {
        when(reindexTaskService.submit("reindex", false)).thenReturn(taskView("task-2", "reindex", "queued", 0));

        assertThat(tools.ragReindex(null))
                .contains("\"taskId\":\"task-2\"")
                .contains("\"mode\":\"reindex\"");
        verify(reindexTaskService).submit("reindex", false);
        verifyNoInteractions(ragService);
    }

    @Test
    void reindexWithDocumentIdRebuildsSingleDocument() {
        when(ragService.reindexDocument("doc-1")).thenReturn(new RagService.IngestResult("doc-1", 4, 1));

        assertThat(tools.ragReindex("doc-1"))
                .contains("\"documentId\":\"doc-1\"")
                .contains("\"chunkCount\":4");
    }

    @Test
    void taskStatusReturnsLatestTask() throws Exception {
        when(reindexTaskService.status(null)).thenReturn(Optional.of(taskView("task-3", "reindex", "reindexing", 50)));

        String json = tools.ragTaskStatus(null);

        assertThat(json)
                .contains("\"taskId\":\"task-3\"")
                .contains("\"status\":\"reindexing\"");
        // 数值断言走 JSON 字段：contains("\"percent\":50") 对 500 也成立
        assertThat(MAPPER.readTree(json).path("percent").intValue()).isEqualTo(50);
    }

    @Test
    void taskStatusReturnsIdleWhenNoTask() {
        when(reindexTaskService.status(null)).thenReturn(Optional.empty());

        assertThat(tools.ragTaskStatus(null)).contains("\"status\":\"IDLE\"");
    }

    @Test
    void taskStatusForUnknownIdIsAnErrorNotEmptyIdle() {
        when(reindexTaskService.status("missing")).thenReturn(Optional.empty());

        // 拼错或被 LRU 清理的 id 不能伪装成“从未执行过任务”
        assertThat(tools.ragTaskStatus("missing"))
                .contains("\"error\"")
                .contains("任务不存在或已被清理: missing")
                .doesNotContain("\"status\":\"IDLE\"");
    }

    @Test
    void taskStatusBlankIdResolvesLatestTask() {
        // 空白 id 的真实语义是“最近一次任务”（ReindexTaskRegistry.resolve），不是未知 id
        when(reindexTaskService.status("  ")).thenReturn(Optional.of(taskView("task-6", "reindex", "completed", 100)));

        assertThat(tools.ragTaskStatus("  "))
                .contains("\"taskId\":\"task-6\"")
                .contains("\"status\":\"completed\"");
    }

    @Test
    void taskCancelDelegates() {
        when(reindexTaskService.cancel("task-4"))
                .thenReturn(taskView("task-4", "reindex", "reindexing", 50, true));

        assertThat(tools.ragTaskCancel("task-4"))
                .contains("\"taskId\":\"task-4\"")
                .contains("\"cancelRequested\":true");
    }

    @Test
    void taskResumeDelegates() {
        when(reindexTaskService.resume("task-5")).thenReturn(
                taskView("task-5", "reindex", "reindexing", 50));

        assertThat(tools.ragTaskResume("task-5"))
                .contains("\"taskId\":\"task-5\"")
                .contains("\"status\":\"reindexing\"");
    }

    @Test
    void reindexBlankDocumentIdIsRejectedNotFullRebuild() {
        assertThat(tools.ragReindex(" ")).contains("documentId");
        verifyNoInteractions(ragService, reindexTaskService);
    }

    @Test
    void singleReindexRejectionConvergesFromServiceButAsyncReindexIsNotGated() {
        when(ragService.reindexDocument("doc-1")).thenThrow(
                new IllegalStateException("索引活动进行中（reindex:task-9），请稍后重试"));

        assertThat(tools.ragReindex("doc-1")).contains("索引活动进行中");

        when(reindexTaskService.submit("reindex", false)).thenReturn(taskView("task-2", "reindex", "queued", 0));
        assertThat(tools.ragReindex(null)).contains("\"taskId\":\"task-2\"");
        verify(reindexTaskService).submit("reindex", false);
    }

    private static final ObjectMapper MAPPER = new ObjectMapper();

    private static ReindexTaskService.ReindexTaskView taskView(
            String taskId, String mode, String status, int percent) {
        return taskView(taskId, mode, status, percent, false);
    }

    private static ReindexTaskService.ReindexTaskView taskView(
            String taskId, String mode, String status, int percent, boolean cancelRequested) {
        // 具名字段而不是 18 个位置参数：字段增删/换序时不会静默错位
        return MAPPER.readValue("""
                {"taskId":"%s","mode":"%s","status":"%s","total":4,"processed":2,"succeeded":2,
                 "failed":0,"percent":%d,"currentDocumentId":"doc-1",
                 "lastProgressAt":"2026-11-06T12:00:00Z","stalled":false,"cancelRequested":%s,
                 "startedAt":"2026-11-06T11:59:00Z","finishedAt":null,"aborted":false,"error":null,
                 "revoked":false,"lockReleaseAt":null}
                """.formatted(taskId, mode, status, percent, cancelRequested),
                ReindexTaskService.ReindexTaskView.class);
    }
}
