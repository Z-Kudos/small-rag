package com.smallrag.ragmcp.config;

import com.smallrag.ragmcp.rag.RagService;
import com.smallrag.ragmcp.rag.edit.ChunkEditService;
import com.smallrag.ragmcp.rag.metadata.TagService;
import com.smallrag.ragmcp.rag.retention.RetentionCleanupService;
import com.smallrag.ragmcp.rag.reindex.ReindexTaskService;
import com.smallrag.ragmcp.rag.sources.SourceSyncService;
import com.smallrag.ragmcp.rag.vectorstore.ChunkCatalog;
import org.junit.jupiter.api.Test;
import org.springframework.ai.mcp.annotation.McpTool;
import tools.jackson.databind.ObjectMapper;

import java.util.Arrays;
import java.util.List;
import java.util.Objects;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;

/**
 * {@link McpServerConfig} 注册清单的单元测试：工具丢失或重复都会失败。
 *
 * @author zjk
 */
class McpServerConfigTest {

    private final McpServerConfig config = new McpServerConfig();
    private final ObjectMapper objectMapper = new ObjectMapper();
    private final RagService ragService = mock(RagService.class);
    private final ChunkCatalog chunkCatalog = mock(ChunkCatalog.class);

    @Test
    void registersExactlyTheNineteenRagToolNames() {
        List<String> names = toolNames(
                config.ragRetrievalTools(ragService, mock(ChunkEditService.class), chunkCatalog, objectMapper),
                config.ragTaskTools(ragService, mock(ReindexTaskService.class), objectMapper),
                config.ragSourceTools(ragService, mock(SourceSyncService.class), objectMapper),
                config.ragGraphTools(ragService, chunkCatalog, objectMapper));

        assertThat(names).containsExactlyInAnyOrder(
                "rag_query", "rag_search", "rag_chunks", "rag_get_chunk",
                "rag_edit_chunk", "rag_delete_chunk",
                "rag_reindex", "rag_rebuild", "rag_task_status", "rag_task_resume", "rag_task_cancel",
                "rag_ingest", "rag_update", "rag_delete", "rag_list",
                "rag_sync_sources", "rag_sync_status",
                "rag_graph", "rag_graph_export");
    }

    @Test
    void defaultRegistrationExposesTwentyThreeTools() {
        List<String> names = toolNames(
                config.ragRetrievalTools(ragService, mock(ChunkEditService.class), chunkCatalog, objectMapper),
                config.ragTaskTools(ragService, mock(ReindexTaskService.class), objectMapper),
                config.ragSourceTools(ragService, mock(SourceSyncService.class), objectMapper),
                config.ragGraphTools(ragService, chunkCatalog, objectMapper),
                config.tagMcpTools(mock(TagService.class), objectMapper),
                config.retentionMcpTools(mock(RetentionCleanupService.class), objectMapper));

        assertThat(names).hasSize(23)
                .contains("rag_set_tags", "rag_list_tags",
                        "rag_cleanup_expired", "rag_retention_status");
    }

    private static List<String> toolNames(Object... tools) {
        return Arrays.stream(tools)
                .flatMap(tool -> Arrays.stream(tool.getClass().getDeclaredMethods()))
                .map(method -> method.getAnnotation(McpTool.class))
                .filter(Objects::nonNull)
                .map(McpTool::name)
                .toList();
    }
}
