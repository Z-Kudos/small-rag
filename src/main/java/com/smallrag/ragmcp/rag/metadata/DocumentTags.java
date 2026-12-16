package com.smallrag.ragmcp.rag.metadata;

import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * 文档分类 / 标签元数据的规范化工具。
 *
 * <p>标签来源有三处，统一收敛到 {@code tags}（列表）与 {@code category}（单值）：
 * <ul>
 *   <li>{@code rag_ingest} / {@code rag_update} 传入的业务元数据 {@code tags}、{@code category}；</li>
 *   <li>Markdown frontmatter 的 {@code frontmatter_tags}（逗号拼接字符串）；</li>
 *   <li>{@code rag.sources.metadata} 目录导入时附加的元数据。</li>
 * </ul>
 *
 * <p>为什么要规范化：Qdrant 的 payload 过滤对数组字段使用 {@code Match.Any}，
 * SQLite 后端在 Java 层评估过滤器。统一成 {@code List<String>} 后两端都能用
 * {@code tags in [...]} 表达“命中任一标签”，而不会再依赖逗号字符串做等值比较。
 *
 * @author zjk
 */
public final class DocumentTags {

    /** 标签列表字段（payload 中为字符串数组）。 */
    public static final String FIELD_TAGS = "tags";

    /** 分类字段（单值）。 */
    public static final String FIELD_CATEGORY = "category";

    /** Markdown frontmatter 中提取出的原始标签字段。 */
    public static final String FIELD_FRONTMATTER_TAGS = "frontmatter_tags";

    private DocumentTags() {
    }

    /**
     * 把业务标签字符串（逗号 / 中文逗号分隔）解析为规范化列表。
     */
    public static List<String> parseTags(String raw) {
        if (raw == null || raw.isBlank()) {
            return List.of();
        }
        Set<String> tags = new LinkedHashSet<>();
        for (String part : raw.split("[,，]")) {
            String value = part.trim();
            if (!value.isEmpty()) {
                tags.add(value);
            }
        }
        return List.copyOf(tags);
    }

    /**
     * 就地规范化元数据：合并标签来源、去重并 trimming，移除空的 category。
     *
     * <p>F-5-12 既定行为：{@code frontmatter_tags} 原文键<b>保留</b>在元数据中不删除，
     * {@code tags} 是它与业务 {@code tags} 合并后的视图。用 {@code frontmatter_tags}
     * 做过滤/统计（值仍是逗号拼接字符串）与用 {@code tags}（规范数组）结果一致，只是形态不同；
     * {@code TagService.listTags} 再对两者取并集去重。删除原文键会改变既有 payload 输出，
     * 故只文档化并由测试锁定，不在 normalize 中移除。
     */
    public static void normalize(Map<String, Object> metadata) {
        if (metadata == null) {
            return;
        }
        Set<String> tags = new LinkedHashSet<>();
        collect(tags, metadata.get(FIELD_TAGS));
        collect(tags, metadata.get(FIELD_FRONTMATTER_TAGS));
        if (tags.isEmpty()) {
            metadata.remove(FIELD_TAGS);
        } else {
            metadata.put(FIELD_TAGS, List.copyOf(tags));
        }

        Object category = metadata.get(FIELD_CATEGORY);
        String normalized = single(category);
        if (normalized.isEmpty()) {
            metadata.remove(FIELD_CATEGORY);
        } else {
            metadata.put(FIELD_CATEGORY, normalized);
        }
    }

    private static void collect(Set<String> out, Object value) {
        if (value == null) {
            return;
        }
        if (value instanceof Collection<?> collection) {
            for (Object item : collection) {
                // 集合元素也可能是逗号串（如 MCP 数组与 frontmatter 混用），统一拆分
                if (item instanceof String text) {
                    out.addAll(parseTags(text));
                } else {
                    add(out, item);
                }
            }
        } else if (value instanceof String text) {
            // 业务 metadata 里的 tags / frontmatter_tags 都是逗号拼接字符串，需拆分
            out.addAll(parseTags(text));
        } else {
            add(out, value);
        }
    }

    private static void add(Set<String> out, Object value) {
        if (value == null) {
            return;
        }
        String text = String.valueOf(value).trim();
        if (!text.isEmpty()) {
            out.add(text);
        }
    }

    /**
     * 单值字段规范化：集合只取第一个元素（多值 category 无定义，其余元素丢弃），
     * 字符串走 {@link #canonicalCategory(String)}。
     */
    private static String single(Object value) {
        if (value == null) {
            return "";
        }
        if (value instanceof Collection<?> collection) {
            if (collection.isEmpty()) {
                return "";
            }
            Object first = collection.iterator().next();
            // null 元素不是分类：String.valueOf(null) 会得到字面量 "null"
            return first == null ? "" : canonicalCategory(String.valueOf(first));
        }
        return canonicalCategory(String.valueOf(value));
    }

    /** category 的规范形态：trim + 小写；存储、过滤与统计统一使用。 */
    public static String canonicalCategory(String category) {
        return category == null ? "" : category.trim().toLowerCase(Locale.ROOT);
    }

    /**
     * 给外部构造过滤条件时用的不可变副本。
     *
     * <p>标签<b>大小写敏感</b>（只 trim 不去大小写）：{@code "RAG"} 与 {@code "rag"} 是不同标签，
     * 写入与过滤两端保持一致。category 则统一小写（{@link #canonicalCategory}）。
     */
    public static List<String> copyOf(Collection<String> tags) {
        if (tags == null || tags.isEmpty()) {
            return List.of();
        }
        List<String> result = new ArrayList<>(tags.size());
        for (String tag : tags) {
            String value = tag == null ? "" : tag.trim();
            if (!value.isEmpty() && !result.contains(value)) {
                result.add(value);
            }
        }
        return List.copyOf(result);
    }
}
