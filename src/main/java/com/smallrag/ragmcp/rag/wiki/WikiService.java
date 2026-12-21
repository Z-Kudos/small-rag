package com.smallrag.ragmcp.rag.wiki;

import com.smallrag.ragmcp.rag.archive.ArchivedDocument;
import com.smallrag.ragmcp.rag.archive.ArchivedDocumentSummary;
import com.smallrag.ragmcp.rag.archive.DocumentArchive;

import java.util.Arrays;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Wiki 页面服务：把归档目录当作知识库的“页面源”，提供分页目录、页面详情与元数据搜索。
 *
 * <p>不引入第二份存储：归档里的原文就是页面正文，标题优先取元数据 {@code title}，
 * 其次取正文第一个 Markdown 标题，最后回退文档 id。搜索只匹配标题、标签、分类、
 * 来源与文档 id（不扫全文，避免每次输入都读全部归档文件）；全文检索走 RAG 检索接口。
 *
 * @author zjk
 */
public class WikiService {

    private static final Pattern HEADING = Pattern.compile("^#{1,6}\\s+(.+)$", Pattern.MULTILINE);
    private static final Pattern BRACKETS = Pattern.compile("^\\[|\\]$");

    private final DocumentArchive archive;

    /**
     * @param archive 文档归档（Wiki 的唯一数据源）
     */
    public WikiService(DocumentArchive archive) {
        this.archive = archive;
    }

    /**
     * 分页列出页面，按更新时间倒序。
     *
     * @param query  标题/标签/分类/来源过滤，空表示全部
     * @param limit  每页数量（默认 50，最大 200）
     * @param offset 偏移（负数视为 0）
     * @return 分页结果
     */
    public WikiPage list(String query, Integer limit, Integer offset) {
        requireArchive();
        String needle = normalize(query);
        List<WikiEntry> matched = archive.listSummaries().stream()
                .filter(summary -> matches(summary, needle))
                .sorted(Comparator.comparing(ArchivedDocumentSummary::updatedAt,
                        Comparator.nullsLast(Comparator.reverseOrder())))
                .map(summary -> new WikiEntry(
                        summary.documentId(),
                        title(summary.metadata(), null, summary.documentId()),
                        tags(summary.metadata()),
                        summary.metadata().getOrDefault("category", ""),
                        summary.updatedAt(),
                        summary.textLength()))
                .toList();
        int safeLimit = limit == null || limit <= 0 ? 50 : Math.min(limit, 200);
        int safeOffset = offset == null || offset < 0 ? 0 : offset;
        List<WikiEntry> entries = matched.stream().skip(safeOffset).limit(safeLimit).toList();
        return new WikiPage(matched.size(), safeOffset, safeLimit, entries);
    }

    /**
     * 读取单个页面。
     *
     * @param documentId 文档 id
     * @return 页面详情（Markdown 原文 + 元数据）
     * @throws IllegalArgumentException 文档不存在
     */
    public WikiPageDetail page(String documentId) {
        requireArchive();
        if (documentId == null || documentId.isBlank()) {
            throw new IllegalArgumentException("documentId 不能为空");
        }
        ArchivedDocument document = archive.find(documentId.trim())
                .orElseThrow(() -> new IllegalArgumentException("Wiki 页面不存在: " + documentId));
        return new WikiPageDetail(
                document.documentId(),
                title(document.metadata(), document.text(), document.documentId()),
                tags(document.metadata()),
                document.metadata().getOrDefault("category", ""),
                document.updatedAt(),
                document.text() == null ? "" : document.text(),
                document.metadata());
    }

    private void requireArchive() {
        if (!archive.isEnabled()) {
            throw new IllegalStateException("归档未启用（SMALL_RAG_ARCHIVE_DIR），Wiki 页面不可用");
        }
    }

    private static boolean matches(ArchivedDocumentSummary summary, String needle) {
        if (needle.isEmpty()) {
            return true;
        }
        Map<String, String> metadata = summary.metadata();
        return contains(summary.documentId(), needle)
                || contains(metadata.get("title"), needle)
                || contains(metadata.get("tags"), needle)
                || contains(metadata.get("category"), needle)
                || contains(metadata.get("source"), needle)
                || contains(metadata.get("file"), needle);
    }

    private static boolean contains(String value, String needle) {
        return value != null && value.toLowerCase(Locale.ROOT).contains(needle);
    }

    private static String normalize(String query) {
        return query == null ? "" : query.trim().toLowerCase(Locale.ROOT);
    }

    /**
     * 页面标题：元数据 title → 正文第一个 Markdown 标题 → 文档 id。
     */
    private static String title(Map<String, String> metadata, String text, String fallback) {
        String metaTitle = metadata.get("title");
        if (metaTitle != null && !metaTitle.isBlank()) {
            return metaTitle.trim();
        }
        if (text != null) {
            Matcher matcher = HEADING.matcher(text);
            if (matcher.find()) {
                return matcher.group(1).trim();
            }
        }
        return fallback == null ? "" : fallback;
    }

    /**
     * 元数据 tags 归一为列表：兼容逗号分隔、JSON 数组形态的字符串。
     */
    private static List<String> tags(Map<String, String> metadata) {
        String raw = metadata.get("tags");
        if (raw == null || raw.isBlank()) {
            return List.of();
        }
        return Arrays.stream(raw.split(","))
                .map(tag -> BRACKETS.matcher(tag.trim()).replaceAll("").replace("\"", "").trim())
                .filter(tag -> !tag.isEmpty())
                .toList();
    }

    /**
     * 页面列表项（不含正文）。
     *
     * @param documentId 文档 id
     * @param title      标题
     * @param tags       标签
     * @param category   分类
     * @param updatedAt  更新时间（ISO-8601）
     * @param textLength 正文字符数
     */
    public record WikiEntry(String documentId, String title, List<String> tags, String category,
            String updatedAt, int textLength) {
    }

    /**
     * 分页结果。
     *
     * @param total   匹配总数
     * @param offset  偏移
     * @param limit   每页数量
     * @param entries 当前页
     */
    public record WikiPage(int total, int offset, int limit, List<WikiEntry> entries) {
    }

    /**
     * 页面详情。
     *
     * @param documentId 文档 id
     * @param title      标题
     * @param tags       标签
     * @param category   分类
     * @param updatedAt  更新时间
     * @param content    Markdown 原文
     * @param metadata   原始元数据
     */
    public record WikiPageDetail(String documentId, String title, List<String> tags, String category,
            String updatedAt, String content, Map<String, String> metadata) {
    }
}
