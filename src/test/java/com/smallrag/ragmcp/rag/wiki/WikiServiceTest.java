package com.smallrag.ragmcp.rag.wiki;

import com.smallrag.ragmcp.config.RagProperties;
import com.smallrag.ragmcp.rag.archive.DocumentArchive;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import tools.jackson.databind.ObjectMapper;

import java.nio.file.Path;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Wiki 页面服务：归档目录即页面源，标题回退顺序与元数据搜索。
 *
 * @author zjk
 */
class WikiServiceTest {

    @TempDir
    Path tempDir;

    private static final String DOC_1 = "11111111-1111-1111-1111-111111111111";
    private static final String DOC_2 = "22222222-2222-2222-2222-222222222222";
    private static final String MISSING = "33333333-3333-3333-3333-333333333333";

    private RagProperties properties;
    private WikiService service;

    @BeforeEach
    void setUp() {
        properties = new RagProperties();
        properties.setArchiveDir(tempDir.resolve("archive").toString());
        DocumentArchive archive = new DocumentArchive(new ObjectMapper(), properties);
        archive.save(DOC_1, "# 安装指南\n\n正文内容", Map.of(
                "title", "安装指南", "tags", "java, rag", "category", "guide"), null);
        archive.save(DOC_2, "# 另一篇\n\n第二个文档", Map.of(), null);
        service = new WikiService(archive);
    }

    @Test
    void listsPagesWithDerivedTitlesAndTags() {
        WikiService.WikiPage page = service.list(null, null, null);

        assertThat(page.total()).isEqualTo(2);
        assertThat(page.entries())
                .extracting(WikiService.WikiEntry::documentId)
                .containsExactlyInAnyOrder(DOC_1, DOC_2);
        WikiService.WikiEntry first = page.entries().stream()
                .filter(entry -> entry.documentId().equals(DOC_1))
                .findFirst().orElseThrow();
        assertThat(first.title()).isEqualTo("安装指南");
        assertThat(first.tags()).containsExactly("java", "rag");
        assertThat(first.category()).isEqualTo("guide");
    }

    @Test
    void filtersByMetadataNotFullText() {
        assertThat(service.list("rag", null, null).total()).isEqualTo(1);
        assertThat(service.list("guide", null, null).total()).isEqualTo(1);
        assertThat(service.list("正文内容", null, null).total()).isZero();
    }

    @Test
    void pagesThroughResults() {
        WikiService.WikiPage page = service.list(null, 1, 1);

        assertThat(page.total()).isEqualTo(2);
        assertThat(page.entries()).hasSize(1);
        assertThat(page.offset()).isEqualTo(1);
    }

    @Test
    void readsPageContentAndRejectsMissingDocument() {
        WikiService.WikiPageDetail detail = service.page(DOC_1);

        assertThat(detail.content()).contains("正文内容");
        assertThat(detail.title()).isEqualTo("安装指南");
        assertThatThrownBy(() -> service.page(MISSING))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining(MISSING);
    }

    @Test
    void disabledArchiveIsRejected() throws Exception {
        // 归档目录指向普通文件之下：创建目录失败 → 归档降级禁用
        Path notADirectory = tempDir.resolve("plain-file");
        java.nio.file.Files.writeString(notADirectory, "x");
        RagProperties disabledProperties = new RagProperties();
        disabledProperties.setArchiveDir(notADirectory.resolve("archive").toString());
        WikiService disabled = new WikiService(new DocumentArchive(new ObjectMapper(), disabledProperties));

        assertThatThrownBy(() -> disabled.list(null, null, null))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("归档未启用");
    }
}
