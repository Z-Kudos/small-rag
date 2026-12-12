package com.smallrag.ragmcp.mcp;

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
    private final TagMcpTools tools = new TagMcpTools(tagService, new ObjectMapper());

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
    void tagsParamIsOptionalSoNullMeansUnchanged() throws Exception {
        // 服务层支持 tags=null 表示不改动（仅改 category），工具参数必须与之对齐
        Method method = TagMcpTools.class.getMethod("ragSetTags", String.class, String.class, String.class);
        McpToolParam tagsParam = java.util.Arrays.stream(method.getParameterAnnotations()[1])
                .filter(McpToolParam.class::isInstance)
                .map(McpToolParam.class::cast)
                .findFirst()
                .orElse(null);

        assertThat(tagsParam).isNotNull();
        assertThat(tagsParam.required()).isFalse();
    }

    @Test
    void nullTagsWithCategoryDelegatesUnchangedTags() {
        when(tagService.setTags("doc-1", null, "运维"))
                .thenReturn(new RagService.IngestResult("doc-1", 2, 1));

        assertThat(tools.ragSetTags("doc-1", null, "运维")).contains("\"documentId\":\"doc-1\"");
        verify(tagService).setTags("doc-1", null, "运维");
    }

    @Test
    void setTagsRequiresAtLeastOneField() {
        assertThat(tools.ragSetTags("doc-1", null, null))
                .contains("\"error\"")
                .contains("tags 与 category 至少需要一个");
        verifyNoInteractions(tagService);
    }

    @Test
    void listTagsDelegates() {
        when(tagService.listTags()).thenReturn(java.util.Map.of("tags", java.util.List.of()));

        assertThat(tools.ragListTags()).contains("\"tags\":[]");
    }

    @Test
    void setTagsConvergesServiceGateRejection() {
        when(tagService.setTags("doc-1", "架构", "运维")).thenThrow(
                new IllegalStateException("索引活动进行中（reindex:task-9），请稍后重试"));

        assertThat(tools.ragSetTags("doc-1", "架构", "运维")).contains("索引活动进行中");
    }
}
