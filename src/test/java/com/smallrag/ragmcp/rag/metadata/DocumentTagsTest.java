package com.smallrag.ragmcp.rag.metadata;

import org.junit.jupiter.api.Test;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;

/**
 * {@link DocumentTags} 的解析、归一与去重规则。
 *
 * @author zjk
 */
class DocumentTagsTest {

    @Test
    void parsesCommaSeparatedTagsAndDeduplicates() {
        assertThat(DocumentTags.parseTags(" 架构, 部署，架构 ,,运维 "))
                .containsExactly("架构", "部署", "运维");
        assertThat(DocumentTags.parseTags(null)).isEmpty();
    }

    @Test
    void normalizesMergesFrontmatterTagsAndCategory() {
        Map<String, Object> metadata = new LinkedHashMap<>();
        metadata.put(DocumentTags.FIELD_TAGS, "rag, 检索");
        metadata.put(DocumentTags.FIELD_FRONTMATTER_TAGS, "检索, 架构");
        metadata.put(DocumentTags.FIELD_CATEGORY, " 技术 ");

        DocumentTags.normalize(metadata);

        assertThat(metadata.get(DocumentTags.FIELD_TAGS))
                .isEqualTo(List.of("rag", "检索", "架构"));
        assertThat(metadata.get(DocumentTags.FIELD_CATEGORY)).isEqualTo("技术");
    }

    @Test
    void normalizeRetainsFrontmatterTagsOriginalKey() {
        // F-5-12 锁定：frontmatter_tags 原文键保留在 payload 中，tags 是合并视图；
        // 下游按 frontmatter_tags 过滤/统计是既定行为，不得被 normalize 悄悄删除
        Map<String, Object> metadata = new LinkedHashMap<>();
        metadata.put(DocumentTags.FIELD_FRONTMATTER_TAGS, "检索, 架构");

        DocumentTags.normalize(metadata);

        assertThat(metadata.get(DocumentTags.FIELD_FRONTMATTER_TAGS)).isEqualTo("检索, 架构");
        assertThat(metadata.get(DocumentTags.FIELD_TAGS)).isEqualTo(List.of("检索", "架构"));
    }

    @Test
    void removesEmptyTagsAndCategory() {
        Map<String, Object> metadata = new LinkedHashMap<>();
        metadata.put(DocumentTags.FIELD_TAGS, "  ");
        metadata.put(DocumentTags.FIELD_CATEGORY, "");

        DocumentTags.normalize(metadata);

        assertThat(metadata).doesNotContainKeys(DocumentTags.FIELD_TAGS, DocumentTags.FIELD_CATEGORY);
    }

    @Test
    void normalizesCollectionCategoryToLowerCase() {
        Map<String, Object> metadata = new LinkedHashMap<>();
        metadata.put(DocumentTags.FIELD_CATEGORY, List.of("Ops"));

        DocumentTags.normalize(metadata);

        assertThat(metadata.get(DocumentTags.FIELD_CATEGORY)).isEqualTo("ops");
    }

    @Test
    void collectionElementsAreSplitLikeStrings() {
        Map<String, Object> metadata = new LinkedHashMap<>();
        metadata.put(DocumentTags.FIELD_TAGS, List.of("rag,检索", "运维"));

        DocumentTags.normalize(metadata);

        // 集合元素里的逗号串也要拆分，与字符串来源保持一致
        assertThat(metadata.get(DocumentTags.FIELD_TAGS))
                .isEqualTo(List.of("rag", "检索", "运维"));
    }

    @Test
    void multiValueCategoryTakesFirstElement() {
        Map<String, Object> metadata = new LinkedHashMap<>();
        metadata.put(DocumentTags.FIELD_CATEGORY, List.of("Ops", "Other"));

        DocumentTags.normalize(metadata);

        // 单值字段的既定规则：集合只取第一个（Javadoc 已写明）
        assertThat(metadata.get(DocumentTags.FIELD_CATEGORY)).isEqualTo("ops");
    }

    @Test
    void collectionCategoryWithNullFirstElementBecomesEmpty() {
        Map<String, Object> metadata = new LinkedHashMap<>();
        metadata.put(DocumentTags.FIELD_CATEGORY, java.util.Arrays.asList(null, "Ops"));

        DocumentTags.normalize(metadata);

        // null 元素不是分类：不得规范化为字面量 "null" 进入过滤与统计
        assertThat(metadata).doesNotContainKey(DocumentTags.FIELD_CATEGORY);
    }

    @Test
    void copyOfTrimsDeduplicatesAndKeepsCase() {
        assertThat(DocumentTags.copyOf(List.of(" RAG ", "rag", "", " RAG ")))
                .containsExactly("RAG", "rag");
        assertThat(DocumentTags.copyOf(null)).isEmpty();
    }

    @Test
    void normalizeNullMetadataIsNoOp() {
        assertThatCode(() -> DocumentTags.normalize(null)).doesNotThrowAnyException();
    }
}
