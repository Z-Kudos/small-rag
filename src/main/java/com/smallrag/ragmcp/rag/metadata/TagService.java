package com.smallrag.ragmcp.rag.metadata;

import com.smallrag.ragmcp.rag.IndexActivityGuard;
import com.smallrag.ragmcp.rag.RagService;
import com.smallrag.ragmcp.rag.archive.ArchivedDocument;
import com.smallrag.ragmcp.rag.archive.DocumentArchive;
import com.smallrag.ragmcp.rag.vectorstore.ChunkCatalog;
import com.smallrag.ragmcp.rag.vectorstore.ChunkSummary;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;

/**
 * 文档分类 / 标签管理。
 *
 * <p>标签写入归档元数据后按当前切分签名整篇重切，因此新标签会立即生效于
 * {@code rag_search} / {@code rag_query} 的 {@code tags} 与 {@code category} 过滤。
 * 标签大小写敏感（只 trim）；分类统一小写。清空业务标签只删除 {@code tags} 键，
 * Markdown frontmatter 的 {@code frontmatter_tags} 属于原文，仍会被合并进检索 payload。
 *
 * @author zjk
 */
@Service
@RequiredArgsConstructor
@Slf4j
public class TagService {

    private final RagService ragService;
    private final DocumentArchive documentArchive;
    private final ChunkCatalog chunkCatalog;
    private final IndexActivityGuard indexActivityGuard;

    /**
     * 设置（或清空）一篇文档的标签与分类。
     *
     * <p>归档的读-改-写全程持有索引活动写租约：并发请求快速失败而不是各自基于
     * 旧快照写回（后写者覆盖先写者）；{@code ragService.update} 在已持租约的线程
     * 上按嵌套写入复用同一租约。
     *
     * @param documentId 文档 id（UUID）
     * @param tags       逗号分隔的标签；传空字符串表示清空标签；null 表示不修改
     * @param category   分类；传空字符串表示清空分类；null 表示不修改
     * @return 重切后的片段统计
     */
    public RagService.IngestResult setTags(String documentId, String tags, String category) {
        IndexActivityGuard.Lease lease = indexActivityGuard.acquireServiceWrite("set-tags");
        try {
            ArchivedDocument archived = documentArchive.find(documentId)
                    .orElseThrow(() -> new IllegalArgumentException("归档文档不存在: " + documentId));

            Map<String, String> metadata = new LinkedHashMap<>(archived.metadata());
            boolean changed = false;
            if (tags != null) {
                List<String> parsed = DocumentTags.parseTags(tags);
                if (parsed.isEmpty()) {
                    // 与 category 一致：清空即删键，不在归档里留空串
                    changed |= metadata.remove(DocumentTags.FIELD_TAGS) != null;
                } else {
                    // 按集合比较：归档里是 "A, B"、新参数是 "A,B" 时集合相同，
                    // 不应触发整篇重切与全量 Embedding
                    Set<String> existing = new LinkedHashSet<>(
                            DocumentTags.parseTags(metadata.get(DocumentTags.FIELD_TAGS)));
                    if (!existing.equals(new LinkedHashSet<>(parsed))) {
                        metadata.put(DocumentTags.FIELD_TAGS, String.join(",", parsed));
                        changed = true;
                    }
                }
            }
            if (category != null) {
                // 与检索 payload / 统计一致：分类统一小写，避免归档存 "Ops" 而过滤统计用 "ops"
                String value = DocumentTags.canonicalCategory(category);
                if (value.isEmpty()) {
                    changed |= metadata.remove(DocumentTags.FIELD_CATEGORY) != null;
                } else {
                    changed |= !value.equals(metadata.put(DocumentTags.FIELD_CATEGORY, value));
                }
            }
            log.info("更新文档标签: docId={}, tags={}, category={}, changed={}",
                    documentId, tags, category, changed);
            if (!changed) {
                // 无变化不重切：避免无意义的归档重写与全量 Embedding
                return currentCounts(documentId);
            }
            return ragService.update(documentId, archived.text(), metadata);
        } finally {
            indexActivityGuard.releaseServiceWrite(lease);
        }
    }

    /**
     * 无变化时的只读统计：从 chunk 目录按类型计数，不触发重切。
     * 目录不可用时只告警并返回 0 计数：本次调用没有字段变化，
     * 不能因为“统计失败”就把只读意图升级成昂贵的整篇重切。
     */
    private RagService.IngestResult currentCounts(String documentId) {
        try {
            int chunkCount = 0;
            int parentCount = 0;
            for (ChunkSummary summary : chunkCatalog.listChunks(documentId)) {
                if ("parent".equals(String.valueOf(summary.metadata().get("chunk_type")))) {
                    parentCount++;
                } else {
                    chunkCount++;
                }
            }
            return new RagService.IngestResult(documentId, chunkCount, parentCount);
        } catch (Exception e) {
            log.warn("读取 chunk 统计失败，返回 0 计数（未发生变更，不触发重切）: docId={}, 原因={}",
                    documentId, e.toString());
            return new RagService.IngestResult(documentId, 0, 0);
        }
    }

    /**
     * 统计知识库中全部标签与分类的使用量（只读取归档摘要，不加载原文）。
     *
     * <p>两个列表使用同一排序口径：使用量降序，其次名称升序。
     *
     * @return 包含 tags / categories 列表的统计
     */
    public Map<String, Object> listTags() {
        Map<String, Integer> tagCounts = new TreeMap<>();
        Map<String, Integer> categoryCounts = new TreeMap<>();
        for (var summary : documentArchive.listSummaries()) {
            Map<String, String> metadata = summary.metadata();
            Set<String> tags = new LinkedHashSet<>(DocumentTags.parseTags(metadata.get(DocumentTags.FIELD_TAGS)));
            tags.addAll(DocumentTags.parseTags(metadata.get(DocumentTags.FIELD_FRONTMATTER_TAGS)));
            for (String tag : tags) {
                tagCounts.merge(tag, 1, Integer::sum);
            }
            String category = DocumentTags.canonicalCategory(metadata.get(DocumentTags.FIELD_CATEGORY));
            if (!category.isEmpty()) {
                categoryCounts.merge(category, 1, Integer::sum);
            }
        }

        List<Map<String, Object>> tagItems = sortedCounts(tagCounts);
        List<Map<String, Object>> categoryItems = sortedCounts(categoryCounts);

        Map<String, Object> result = new LinkedHashMap<>();
        result.put("tags", tagItems);
        result.put("categories", categoryItems);
        return result;
    }

    /** 计数列表：使用量降序，其次名称升序（tags 与 categories 共用同一口径）。 */
    private static List<Map<String, Object>> sortedCounts(Map<String, Integer> counts) {
        return counts.entrySet().stream()
                .sorted(Comparator.<Map.Entry<String, Integer>>comparingInt(Map.Entry::getValue).reversed()
                        .thenComparing(Map.Entry::getKey))
                .map(entry -> Map.<String, Object>of("name", entry.getKey(), "count", entry.getValue()))
                .toList();
    }
}
