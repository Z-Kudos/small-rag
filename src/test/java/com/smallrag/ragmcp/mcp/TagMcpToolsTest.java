package com.smallrag.ragmcp.mcp;

import com.smallrag.ragmcp.rag.IndexActivityGuard;
import com.smallrag.ragmcp.rag.RagService;
import com.smallrag.ragmcp.rag.metadata.TagService;
import org.junit.jupiter.api.Test;
import org.springframework.ai.mcp.annotation.McpToolParam;
import tools.jackson.databind.ObjectMapper;

import java.lang.reflect.Method;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/**
 * @author zjk
 */
class TagMcpToolsTest {

    private final TagService tagService = mock(TagService.class);
    private final IndexActivityGuard activity = new IndexActivityGuard();
    private final TagMcpTools tools = new TagMcpTools(tagService, new ObjectMapper(), activity);

    @Test
    void setTagsReturnsCounts() {
        when(tagService.setTags("doc-1", "架构,部署", "运维"))
                .thenReturn(new RagService.IngestResult("doc-1", 3, 1));

        assertThat(tools.ragSetTags("doc-1", "架构,部署", "运维"))
                .contains("\"documentId\":\"doc-1\"")
                .contains("\"chunkCount\":3")
                .contains("\"parentCount\":1");
    }

    @Test
    void setTagsNullTagsMeansUnchangedSoParamMustBeOptional() throws Exception {
        // 服务层已支持 tags=null 表示不改动（仅改 category），工具参数须与之对齐
        Method method = TagMcpTools.class.getMethod("ragSetTags", String.class, String.class, String.class);
        McpToolParam tagsParam = method.getParameterAnnotations()[1][0] instanceof McpToolParam p ? p : null;

        assertThat(tagsParam).isNotNull();
        assertThat(tagsParam.required()).isFalse();
        verify(tagService, org.mockito.Mockito.never()).setTags(
                org.mockito.ArgumentMatchers.anyString(),
                org.mockito.ArgumentMatchers.anyString(),
                org.mockito.ArgumentMatchers.anyString());
    }

    @Test
    void listTagsDelegates() {
        when(tagService.listTags()).thenReturn(java.util.Map.of("tags", java.util.List.of()));

        assertThat(tools.ragListTags()).contains("\"tags\":[]");
    }

    @Test
    void setTagsRejectedWhileAnotherIndexActivityRuns() {
        IndexActivityGuard.Lease lease =
                activity.tryAcquire(IndexActivityGuard.reindex("task-9")).orElseThrow();
        try {
            assertThat(tools.ragSetTags("doc-1", "架构", "运维")).contains("索引活动进行中");
            verifyNoInteractions(tagService);
        } finally {
            activity.release(lease);
        }
    }
}
