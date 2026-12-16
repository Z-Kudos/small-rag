package com.smallrag.ragmcp.mcp;

import com.smallrag.ragmcp.rag.RagService;
import com.smallrag.ragmcp.rag.sources.SourceSyncService;
import org.junit.jupiter.api.Test;
import org.springframework.ai.mcp.annotation.McpTool;
import tools.jackson.databind.ObjectMapper;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/**
 * 文档生命周期与目录导入 MCP 工具的单元测试。
 *
 * @author zjk
 */
class RagSourceToolsTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    private final RagService ragService = mock(RagService.class);
    private final SourceSyncService sourceSyncService = mock(SourceSyncService.class);
    private final RagSourceTools tools =
            new RagSourceTools(ragService, sourceSyncService, new ObjectMapper());

    @Test
    void syncSourcesDelegates() {
        when(sourceSyncService.syncAsync(true)).thenReturn(
                new SourceSyncService.Accepted(true, "run-1", "已提交"));

        assertThat(tools.ragSyncSources(true))
                .contains("\"accepted\":true")
                .contains("\"runId\":\"run-1\"");
    }

    @Test
    void syncStatusDelegates() {
        SourceSyncService.Summary summary = new SourceSyncService.Summary(
                /* startedAt */ "2026-11-07T10:00:00Z",
                /* finishedAt */ "2026-11-07T10:00:01Z",
                /* durationMs */ 1000,
                /* roots */ 2,
                /* discovered */ 5,
                /* indexed */ 1,
                /* updated */ 2,
                /* skipped */ 2,
                /* deleted */ 0,
                /* failed */ 0,
                /* truncated */ false);
        SourceSyncService.Status status = new SourceSyncService.Status(
                /* enabled */ true,
                /* running */ false,
                /* queued */ false,
                /* directories */ List.of("/docs"),
                /* scanIntervalSeconds */ 300,
                /* lastTrigger */ "定时",
                /* lastError */ null,
                /* lastRun */ summary);
        when(sourceSyncService.status()).thenReturn(status);

        assertThat(tools.ragSyncStatus())
                .contains("\"enabled\":true")
                .contains("\"queued\":false")
                .contains("\"directories\":[\"/docs\"]")
                .contains("\"scanIntervalSeconds\":300")
                .contains("\"lastTrigger\":\"定时\"");
    }

    @Test
    void updateReturnsIngestResult() throws Exception {
        when(ragService.update("doc-1", "new text", Map.of("source", "faq")))
                .thenReturn(new RagService.IngestResult("doc-1", 2, 1));

        String json = tools.ragUpdate("doc-1", "new text", Map.of("source", "faq"));

        // 数值断言走 JSON 字段：contains("\"parentCount\":1") 对 10 也成立
        assertThat(MAPPER.readTree(json).path("chunkCount").intValue()).isEqualTo(2);
        assertThat(MAPPER.readTree(json).path("parentCount").intValue()).isEqualTo(1);
    }

    @Test
    void ragDeleteDescriptionExplainsTombstoneCleanedSemantics() throws Exception {
        // MCP 客户端只看得到工具描述：必须说明 tombstoneCleaned=true 是墓碑已记录而非已清除
        McpTool annotation = RagSourceTools.class
                .getMethod("ragDelete", String.class)
                .getAnnotation(McpTool.class);

        assertThat(annotation).isNotNull();
        assertThat(annotation.description())
                .contains("tombstoneCleaned=true 表示墓碑已记录")
                .contains("并非墓碑已清除");
    }

    @Test
    void deleteReturnsDeletedFlag() {
        when(ragService.delete("doc-1"))
                .thenReturn(new RagService.DeleteResult(true, RagService.ArchiveStatus.DELETED));
        when(sourceSyncService.removeFromState("doc-1")).thenReturn(true);

        assertThat(tools.ragDelete("doc-1"))
                .contains("\"documentId\":\"doc-1\"")
                .contains("\"deleted\":true")
                .contains("\"tombstoneCleaned\":true");
        verify(ragService).delete("doc-1");
        verify(sourceSyncService).removeFromState("doc-1");
    }

    @Test
    void deleteReceiptReportsArchiveStatus() {
        when(ragService.delete("doc-1"))
                .thenReturn(new RagService.DeleteResult(true, RagService.ArchiveStatus.DELETED))
                .thenReturn(new RagService.DeleteResult(false, RagService.ArchiveStatus.NOT_FOUND))
                .thenReturn(new RagService.DeleteResult(false, RagService.ArchiveStatus.DISABLED))
                .thenReturn(new RagService.DeleteResult(true, RagService.ArchiveStatus.FAILED));

        assertThat(tools.ragDelete("doc-1"))
                .contains("\"archiveStatus\":\"deleted\"")
                .contains("\"documentExisted\":true")
                .contains("\"deleted\":true");
        assertThat(tools.ragDelete("doc-1"))
                .contains("\"archiveStatus\":\"not-found\"")
                .contains("\"documentExisted\":false")
                .contains("\"deleted\":true");
        assertThat(tools.ragDelete("doc-1"))
                .contains("\"archiveStatus\":\"disabled\"")
                .contains("\"documentExisted\":false")
                .contains("\"deleted\":true");
        assertThat(tools.ragDelete("doc-1"))
                .contains("\"archiveStatus\":\"failed\"")
                .contains("\"documentExisted\":true")
                .contains("\"deleted\":false");
    }

    @Test
    void deleteReportsTombstoneCleanupFailureAsWarningField() {
        when(ragService.delete("doc-1"))
                .thenReturn(new RagService.DeleteResult(true, RagService.ArchiveStatus.DELETED));
        doThrow(new IllegalStateException("状态文件不可写"))
                .when(sourceSyncService).removeFromState("doc-1");

        String json = tools.ragDelete("doc-1");

        assertThat(json)
                .contains("\"deleted\":true")
                .contains("\"tombstoneCleaned\":false")
                .doesNotContain("\"error\"");
    }

    @Test
    void deleteReportsInternalTombstoneFailureAsWarningField() {
        when(ragService.delete("doc-1"))
                .thenReturn(new RagService.DeleteResult(true, RagService.ArchiveStatus.DELETED));
        // 服务内部失败（状态不可写等）不抛异常，只返回 false：回执必须如实反映
        when(sourceSyncService.removeFromState("doc-1")).thenReturn(false);

        String json = tools.ragDelete("doc-1");

        assertThat(json)
                .contains("\"deleted\":true")
                .contains("\"tombstoneCleaned\":false")
                .doesNotContain("\"error\"");
    }

    @Test
    void updateValidationErrorHasNoPrefix() {
        when(ragService.update("doc-1", "text", null)).thenThrow(
                new IllegalArgumentException("归档文档不存在: doc-1"));

        assertThat(tools.ragUpdate("doc-1", "text", null))
                .isEqualTo("{\"error\":\"归档文档不存在: doc-1\"}");
    }

    @Test
    void blankDocumentIdIsRejectedBeforeServices() {
        assertThat(tools.ragUpdate(null, "text", null))
                .contains("\"error\"")
                .contains("documentId 不能为空");
        assertThat(tools.ragDelete("  "))
                .contains("\"error\"")
                .contains("documentId 不能为空");
        verifyNoInteractions(ragService, sourceSyncService);
    }

    @Test
    void ingestReturnsIngestResult() throws Exception {
        when(ragService.ingest("hello", Map.of("source", "manual")))
                .thenReturn(new RagService.IngestResult("doc-9", 4, 2));

        String json = tools.ragIngest("hello", Map.of("source", "manual"));

        assertThat(json).contains("\"documentId\":\"doc-9\"");
        assertThat(MAPPER.readTree(json).path("chunkCount").intValue()).isEqualTo(4);
        assertThat(MAPPER.readTree(json).path("parentCount").intValue()).isEqualTo(2);
    }

    @Test
    void listPassesNullPagingThroughToServiceDefaults() {
        when(ragService.listDocuments(null, null)).thenReturn(new RagService.DocumentPage(0, 0, 20, List.of()));

        assertThat(tools.ragList(null, null)).contains("\"total\":0");
        verify(ragService).listDocuments(null, null);
    }

    @Test
    void listReturnsDocumentPage() {
        RagService.DocumentPage page = new RagService.DocumentPage(
                1, 0, 20,
                List.of(new RagService.DocumentSummary("doc-1", Map.of("source", "faq"), "sig", "t", 12)));
        when(ragService.listDocuments(20, 0)).thenReturn(page);

        assertThat(tools.ragList(20, 0))
                .contains("\"total\":1")
                .contains("\"documentId\":\"doc-1\"")
                .contains("\"textLength\":12");
    }

    @Test
    void ingestConvergesServiceGateRejection() {
        when(ragService.ingest("text", null)).thenThrow(
                new IllegalStateException("索引活动进行中（reindex:task-9），请稍后重试"));

        assertThat(tools.ragIngest("text", null)).contains("索引活动进行中");
    }
}
