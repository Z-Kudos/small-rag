package com.smallrag.ragmcp.mcp;

import com.smallrag.ragmcp.rag.RagService;
import com.smallrag.ragmcp.rag.metadata.TagService;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.ObjectMapper;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/**
 * @author zjk
 */
class TagMcpToolsTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    private final TagService tagService = mock(TagService.class);
    private final TagMcpTools tools = new TagMcpTools(tagService, MAPPER);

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
    void nullTagsWithCategoryDelegatesUnchangedTags() {
        when(tagService.setTags("doc-1", null, "运维"))
                .thenReturn(new RagService.IngestResult("doc-1", 2, 1));

        assertThat(tools.ragSetTags("doc-1", null, "运维")).contains("\"documentId\":\"doc-1\"");
        verify(tagService).setTags("doc-1", null, "运维");
    }

    @Test
    void emptyStringsClearTagsAndCategoryInsteadOfBeingTreatedAsUnset() {
        when(tagService.setTags("doc-1", "", ""))
                .thenReturn(new RagService.IngestResult("doc-1", 2, 0));

        assertThat(tools.ragSetTags("doc-1", "", "")).contains("\"documentId\":\"doc-1\"");
        verify(tagService).setTags("doc-1", "", "");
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
        when(tagService.listTags()).thenReturn(Map.of("tags", List.of()));

        assertThat(tools.ragListTags()).contains("\"tags\":[]");
    }

    @Test
    void blankDocumentIdIsRejectedBeforeService() {
        assertThat(tools.ragSetTags(null, "架构", null))
                .contains("\"error\"")
                .contains("documentId 不能为空");
        assertThat(tools.ragSetTags("  ", "架构", null))
                .contains("\"error\"")
                .contains("documentId 不能为空");
        verifyNoInteractions(tagService);
    }

    @Test
    void setTagsConvergesServiceGateRejection() {
        when(tagService.setTags("doc-1", "架构", "运维")).thenThrow(
                new IllegalStateException("索引活动进行中（reindex:task-9），请稍后重试"));

        assertThat(tools.ragSetTags("doc-1", "架构", "运维")).contains("索引活动进行中");
    }
}
