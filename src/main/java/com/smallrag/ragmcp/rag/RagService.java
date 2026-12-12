package com.smallrag.ragmcp.rag;

import com.smallrag.ragmcp.config.QdrantProperties;
import com.smallrag.ragmcp.config.RagProperties;
import com.smallrag.ragmcp.rag.archive.ArchivedDocument;
import com.smallrag.ragmcp.rag.archive.ArchivedDocumentSummary;
import com.smallrag.ragmcp.rag.archive.DocumentArchive;
import com.smallrag.ragmcp.rag.reindex.ReindexListener;
import com.smallrag.ragmcp.rag.reindex.ReindexProgress;
import com.smallrag.ragmcp.rag.reindex.ReindexRevokedException;
import com.smallrag.ragmcp.rag.chunking.ChunkingService;
import com.smallrag.ragmcp.rag.chunking.ChunkingSignature;
import com.smallrag.ragmcp.rag.chunking.ChunkingStrategy;
import com.smallrag.ragmcp.rag.chunking.MarkdownChunker;
import com.smallrag.ragmcp.rag.chunking.SemanticTextChunker;
import com.smallrag.ragmcp.rag.chunking.TextChunk;
import com.smallrag.ragmcp.rag.chunking.TextWeights;
import com.smallrag.ragmcp.rag.metadata.DocumentTags;
import com.smallrag.ragmcp.rag.vectorstore.IndexNamespaces;
import com.smallrag.ragmcp.rag.vectorstore.CleanupResult;
import com.smallrag.ragmcp.rag.vectorstore.DocumentPointsPort;
import com.smallrag.ragmcp.rag.vectorstore.ParentPoint;
import com.smallrag.ragmcp.rag.vectorstore.PointIds;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.ai.document.Document;
import org.springframework.ai.embedding.EmbeddingModel;
import org.springframework.ai.vectorstore.SearchRequest;
import org.springframework.ai.vectorstore.VectorStore;
import org.springframework.ai.vectorstore.filter.FilterExpressionBuilder;
import org.springframework.stereotype.Service;

import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;

/**
 * RAG 检索服务：分块入库 + 向量检索 + 上下文拼装。
 *
 * <p>本项目只使用向量（Embedding）模型，不依赖 Chat / 生成模型。
 * {@code rag_query} 返回的是检索增强后的上下文，由调用方 Agent 自行生成回答。
 *
 * <p>Parent-Child 存储：父块作为独立 point（id 由 parent_id 确定性生成，
 * {@code chunk_type=parent}）与子块同集合写入；子块只携带 {@code parent_id}，
 * 检索命中后按 id 取回父块正文与向量。父块向量同时用于 MMR 多样性选择，
 * 不产生额外 Embedding 调用。
 *
 * @author zjk
 */
@Service
@RequiredArgsConstructor
@Slf4j
public class RagService {

    public static final String CONTENT_FIELD = "content";

    /**
     * 向量数据有效期标记的元数据前缀（例如 {@code _retention_vectors_deleted_at}）：
     * 只属于归档，不进入向量 payload。
     */
    public static final String RETENTION_MARKER_PREFIX = "_retention_";

    private static final int MAX_CONSECUTIVE_FAILURES = 3;

    /**
     * 候选放大倍数：父块去重 / MMR 都需要比 topK 更多的候选，
     * 先取 topK × N 个命中再收敛到 topK。
     */
    private static final int CANDIDATE_MULTIPLIER = 4;

    /**
     * 内部检索候选量的硬上限，与对客户端暴露的 maxTopK 无关。
     */
    private static final int MAX_FETCH_TOPK = 100;

    private final VectorStore vectorStore;
    private final RagProperties properties;
    private final QueryCircuitBreaker queryBreaker;
    private final QdrantProperties qdrantProperties;
    private final KnowledgeBaseProbe knowledgeBaseProbe;
    private final ChunkingService chunkingService;
    private final DocumentArchive documentArchive;
    private final DocumentPointsPort pointsPort;
    private final EmbeddingModel embeddingModel;
    private final IndexActivityGuard activity;

    /**
     * 检索知识库并返回增强上下文（不调用生成模型）。
     *
     * @param query 自然语言查询
     * @param topK  检索片段数量，null 或非正数时使用默认值
     * @return 带编号、来源与相似度的上下文；空知识库/无命中时返回固定提示
     */
    public String query(String query, Integer topK) {
        return query(query, topK, null, null);
    }

    /**
     * 带分类 / 标签过滤的检索（不调用生成模型）。
     *
     * @param query    自然语言查询
     * @param topK     检索片段数量，null 或非正数时使用默认值
     * @param tags     标签列表，命中任一标签即保留；null 或空表示不过滤
     * @param category 分类（单值，大小写不敏感）；null 或空表示不过滤
     * @return 带编号、来源与相似度的上下文；空知识库/无命中时返回固定提示
     */
    public String query(String query, Integer topK, List<String> tags, String category) {
        if (query == null || query.isBlank()) {
            return "查询内容不能为空。";
        }

        List<Document> documents;
        try {
            documents = search(query, topK, true, tags, category);
        } catch (QueryUnavailableException e) {
            // 熔断打开的专用提示直接透传，不拼展开根因英文信息
            return e.getMessage();
        } catch (Exception e) {
            log.warn("知识库检索失败: query={}, 原因={}", query, e.toString());
            return "知识库检索失败，请确认 Qdrant 与 Embedding 模型可用：" + rootMessage(e);
        }

        if (documents.isEmpty()) {
            log.debug("知识库未命中，query={}", query);
            return properties.getEmptyContextAnswer();
        }
        return buildContext(documents);
    }

    /**
     * 知识库是否为空（只读探活，供 MCP 工具在空库时给出友好提示）。
     *
     * @return true 表示当前没有任何分块
     */
    public boolean isKnowledgeBaseEmpty() {
        return knowledgeBaseProbe.isEmpty();
    }

    /**
     * 仅做向量检索，返回命中分块（供 rag_search 使用）。
     *
     * <p>Parent-Child 策略下默认按父块去重后返回父块级结果。
     */
    public List<Document> search(String query, Integer topK) {
        return search(query, topK, true, null, null);
    }

    /**
     * 带分类 / 标签过滤的向量检索。
     *
     * @param query         自然语言查询
     * @param topK          返回片段数，null 或非正数时使用默认值
     * @param expandParents Parent-Child 策略下是否展开为父块
     * @param tags          标签列表（命中任一）；null 或空表示不过滤
     * @param category      分类（单值）；null 或空表示不过滤
     * @return 按相似度降序排列的分块
     */
    public List<Document> search(String query, Integer topK, boolean expandParents,
            List<String> tags, String category) {
        if (query == null || query.isBlank()) {
            return List.of();
        }
        // 探针纳入熔断：探针 RPC 慢/失败也不拖住每次请求（异常时探针自身 fail-open）
        return queryBreaker.execute(() -> knowledgeBaseProbe.isEmpty()
                ? List.of()
                : searchInternal(query, topK, expandParents, tags, category));
    }

    /**
     * 仅做向量检索。
     *
     * <p>启用 MMR（{@code 0 < rag.mmr-lambda < 1}）或 Parent-Child 展开时，
     * 先放大候选再收敛到 topK：Parent-Child 按父块去重后复用父块存储向量做
     * MMR；其余策略对候选文本做一次批量 Embedding 后做 MMR。
     *
     * @param query         自然语言查询
     * @param topK          返回片段数，null 或非正数时使用默认值
     * @param expandParents Parent-Child 策略下是否展开为去重后的父块结果；
     *                      false 时返回原始子块命中
     * @return 按相似度降序排列的分块
     */
    public List<Document> search(String query, Integer topK, boolean expandParents) {
        return search(query, topK, expandParents, null, null);
    }

    private List<Document> searchInternal(String query, Integer topK, boolean expandParents,
            List<String> tags, String category) {
        boolean parentChild = chunkingService.strategy() == ChunkingStrategy.PARENT_CHILD;
        int requestedTopK = resolveTopK(topK);
        boolean expand = parentChild && expandParents;
        boolean mmr = mmrEnabled();
        List<String> effectiveTags = DocumentTags.copyOf(tags);
        // 过滤条件会缩小候选集，按与 MMR / 父块展开相同的倍数放大召回
        int fetchTopK = expand || mmr || !effectiveTags.isEmpty() || (category != null && !category.isBlank())
                ? Math.min(requestedTopK * CANDIDATE_MULTIPLIER, MAX_FETCH_TOPK)
                : requestedTopK;

        SearchRequest.Builder request = SearchRequest.builder()
                .query(query)
                .topK(fetchTopK)
                .similarityThreshold(properties.getMinScore());

        // Parent-Child 只把子块写入向量库；过滤条件防止混入父块与其它类型的记录。
        // 非 Parent-Child 策略排除父块点（PC 切换残留），使过滤与数据形态绑定而非当前配置。
        FilterExpressionBuilder builder = new FilterExpressionBuilder();
        FilterExpressionBuilder.Op filter;
        if (parentChild) {
            filter = builder.eq(ChunkingService.FIELD_CHUNK_TYPE, ChunkingService.CHUNK_TYPE_CHILD);
        } else {
            filter = builder.in(ChunkingService.FIELD_CHUNK_TYPE,
                    ChunkingService.CHUNK_TYPE_CHUNK, ChunkingService.CHUNK_TYPE_CHILD);
        }
        if (category != null && !category.isBlank()) {
            FilterExpressionBuilder.Op categoryFilter = builder.eq(DocumentTags.FIELD_CATEGORY,
                    DocumentTags.canonicalCategory(category));
            filter = builder.and(filter, categoryFilter);
        }
        if (!effectiveTags.isEmpty()) {
            FilterExpressionBuilder.Op tagFilter = builder.in(DocumentTags.FIELD_TAGS, effectiveTags.toArray());
            filter = builder.and(filter, tagFilter);
        }
        request.filterExpression(filter.build());

        List<Document> documents = vectorStore.similaritySearch(request.build());
        if (documents == null || documents.isEmpty()) {
            return List.of();
        }
        if (expand) {
            return expandToParents(documents, requestedTopK);
        }
        if (mmr && documents.size() > requestedTopK) {
            return selectByMmrWithEmbedding(documents, requestedTopK);
        }
        return documents.size() > requestedTopK ? documents.subList(0, requestedTopK) : documents;
    }

    /**
     * 按配置的切分策略把纯文本切块后写入 Qdrant，并归档原始文档。
     *
     * @param text     文本内容
     * @param metadata 业务元数据，可为 null
     * @return 文档 id、写入片段数与父块数
     */
    public IngestResult ingest(String text, Map<String, String> metadata) {
        // 廉价参数校验先于门控：非法参数不应因他线程持锁而被报成“索引活动进行中”
        requireText(text);
        IndexActivityGuard.Lease lease = gateWrite("ingest");
        try {
            String documentId = UUID.randomUUID().toString();
            Map<String, String> businessMetadata = withoutRetentionMarkers(metadata);

            // 先归档原文（签名先留空），入库失败则回滚；成功后再标记签名。
            // 若进程在“归档后、入库前”崩溃，下次启动会因为签名为空而自动补齐索引。
            documentArchive.save(documentId, text, businessMetadata, null);
            try {
                IngestResult result = index(documentId, text, businessMetadata);
                markIndexedQuietly(documentId);
                return result;
            } catch (RuntimeException e) {
                // 入库可能已部分写入：尽量清掉该文档的残留片段，再删除归档
                try {
                    vectorStore.delete(new FilterExpressionBuilder().eq("doc_id", documentId).build());
                } catch (Exception cleanupError) {
                    log.warn("入库失败后清理残留片段失败: docId={}, 原因={}",
                            documentId, cleanupError.toString());
                }
                documentArchive.delete(documentId);
                throw e;
            }
        } finally {
            releaseWrite(lease);
        }
    }

    /**
     * 使用当前切分配置重建单篇文档的向量。
     *
     * <p>先完成切分（语义策略可能包含 Embedding 调用），再查询旧 point id：
     * 能安全枚举时<b>先写入新片段、再删除旧片段</b>，避免 Embedding/Qdrant 失败导致
     * 文档在重切窗口内不可检索；无法枚举时回退为先删后写。
     *
     * @param documentId 原文档 id
     * @param text       原始全文
     * @param metadata   入库时的业务元数据
     * @return 重切后的片段数
     */
    public IngestResult reindex(String documentId, String text, Map<String, String> metadata) {
        // 廉价参数校验先于门控（私有重载内仍会再校验一次，保持内部调用一致）
        requireDocumentId(documentId);
        requireText(text);
        IndexActivityGuard.Lease lease = gateWrite("reindex");
        try {
            return reindex(documentId, text, metadata, ReindexListener.NOOP);
        } finally {
            releaseWrite(lease);
        }
    }

    /**
     * 带写栅栏的重建：Qdrant 变更前校验 {@link ReindexListener#isWritable()}，
     * 被看门狗撤销后立即停止写入。
     */
    private IngestResult reindex(String documentId, String text, Map<String, String> metadata,
            ReindexListener progress) {
        requireDocumentId(documentId);
        requireText(text);

        ChunkingService.ChunkingResult chunked = chunkingService.chunk(text, documentId);
        List<Document> documents = buildDocuments(documentId, metadata, chunked);
        Set<String> newPointIds = documentPointIds(documents);
        Optional<Set<String>> oldPointIds = pointsPort.findPointIds(documentId);

        if (oldPointIds.isPresent()) {
            // 先写新片段：写入失败时旧片段仍然可检索
            requireWritable(progress, "写入新片段");
            addWithRetry(documents, documentId, progress);
            Set<String> stale = new HashSet<>(oldPointIds.get());
            stale.removeAll(newPointIds);
            if (!stale.isEmpty()) {
                requireWritable(progress, "删除旧片段");
                pointsPort.deletePoints(stale);
            }
        } else {
            // 无法枚举旧 point id 时退回先删后写，避免新旧片段重复
            requireWritable(progress, "删除旧片段");
            vectorStore.delete(new FilterExpressionBuilder().eq("doc_id", documentId).build());
            requireWritable(progress, "写入新片段");
            addWithRetry(documents, documentId, progress);
        }
        log.info("文档已重切: docId={}, strategy={}, chunks={}, parents={}",
                documentId, chunkingService.strategy(), chunked.chunks().size(), chunked.parentCount());
        return new IngestResult(documentId, chunked.chunks().size(), chunked.parentCount());
    }

    /**
     * 清理全量重建后的孤儿片段：无对应子块的父块，以及缺少 {@code chunk_type} 但带
     * {@code doc_id} 的旧版本片段。
     *
     * <p>只应在 {@code rag_rebuild} 完成文档重建后调用；普通单篇重建已按 doc_id 删除
     * 旧 point，不需要全集合扫描。
     *
     * @return 清理统计
     * @throws IllegalStateException 任一步失败时
     */
    public CleanupResult cleanupOrphans() {
        return pointsPort.cleanupOrphans();
    }

    private static Set<String> documentPointIds(List<Document> documents) {
        Set<String> ids = new HashSet<>();
        for (Document document : documents) {
            String id = document.getId();
            if (id != null) {
                ids.add(id);
            }
        }
        return ids;
    }

    /**
     * 使用指定文档 id 新增或覆盖文档：不存在则创建，存在则沿用/替换元数据并重建向量。
     *
     * <p>供目录导入使用：文档 id 由“源根目录 + 相对路径”确定性生成，重复扫描同一文件
     * 不会产生重复文档；元数据为 null 且文档已存在时沿用原元数据。
     *
     * @param documentId 文档 id（UUID）
     * @param text       完整文本
     * @param metadata   新元数据；为 null 时沿用已有元数据
     * @return 写入片段数与父块数
     */
    public IngestResult upsert(String documentId, String text, Map<String, String> metadata) {
        // 廉价参数校验先于门控
        requireDocumentId(documentId);
        requireText(text);
        IndexActivityGuard.Lease lease = gateWrite("upsert");
        try {
            requireArchiveEnabled();

            ArchivedDocument existing = documentArchive.find(documentId).orElse(null);
            Map<String, String> effectiveMetadata = withoutRetentionMarkers(metadata != null
                    ? metadata
                    : (existing == null ? Map.of() : existing.metadata()));

            // 先写归档（签名置空），重切失败时下次启动会按新原文重试
            documentArchive.save(documentId, text, effectiveMetadata, null);
            IngestResult result = reindex(documentId, text, effectiveMetadata);
            markIndexedQuietly(documentId);
            log.info("文档已写入: docId={}, chunks={}, created={}",
                    documentId, result.chunkCount(), existing == null);
            return result;
        } finally {
            releaseWrite(lease);
        }
    }

    /**
     * 更新已归档文档：metadata 为 null 时保留原元数据；更新后立即重建向量。
     *
     * @param documentId 文档 id
     * @param text       新的完整文本
     * @param metadata   新元数据；为 null 时沿用原元数据
     * @return 更新后的片段数
     */
    public IngestResult update(String documentId, String text, Map<String, String> metadata) {
        // 廉价参数校验先于门控
        requireDocumentId(documentId);
        requireText(text);
        IndexActivityGuard.Lease lease = gateWrite("update");
        try {
            requireArchiveEnabled();

            ArchivedDocument existing = documentArchive.find(documentId)
                    .orElseThrow(() -> new IllegalArgumentException("归档文档不存在: " + documentId));
            Map<String, String> effectiveMetadata = withoutRetentionMarkers(
                    metadata != null ? metadata : existing.metadata());

            // 先写归档（签名置空），重切失败时下次启动会按新原文重试
            documentArchive.save(documentId, text, effectiveMetadata, null);
            IngestResult result = reindex(documentId, text, effectiveMetadata);
            markIndexedQuietly(documentId);
            log.info("文档已更新: docId={}, chunks={}", documentId, result.chunkCount());
            return result;
        } finally {
            releaseWrite(lease);
        }
    }

    /**
     * 删除文档的全部向量与原文归档。
     *
     * @param documentId 文档 id
     * @return 删除结果：归档中是否存在该文档，以及归档删除状态
     */
    public DeleteResult delete(String documentId) {
        // 廉价参数校验先于门控
        requireDocumentId(documentId);
        IndexActivityGuard.Lease lease = gateWrite("delete");
        try {
            vectorStore.delete(new FilterExpressionBuilder().eq("doc_id", documentId).build());
            boolean archiveEnabled = documentArchive.isEnabled();
            boolean documentExisted = archiveEnabled && documentArchive.find(documentId).isPresent();
            ArchiveStatus archiveStatus;
            if (!archiveEnabled) {
                archiveStatus = ArchiveStatus.DISABLED;
            } else if (documentArchive.delete(documentId)) {
                archiveStatus = documentExisted ? ArchiveStatus.DELETED : ArchiveStatus.NOT_FOUND;
            } else {
                archiveStatus = ArchiveStatus.FAILED;
                log.warn("删除文档时归档删除失败，摘要索引可能残留幽灵条目: docId={}", documentId);
            }
            log.info("文档已删除: docId={}, archiveStatus={}", documentId, archiveStatus);
            return new DeleteResult(documentExisted, archiveStatus);
        } finally {
            releaseWrite(lease);
        }
    }

    /**
     * 手动重建单篇已归档文档的向量。
     */
    public IngestResult reindexDocument(String documentId) {
        // 廉价参数校验先于门控
        requireDocumentId(documentId);
        IndexActivityGuard.Lease lease = gateWrite("reindex-document");
        try {
            requireArchiveEnabled();
            ArchivedDocument document = documentArchive.find(documentId)
                    .orElseThrow(() -> new IllegalArgumentException("归档文档不存在: " + documentId));

            IngestResult result = reindex(documentId, document.text(), document.metadata());
            markIndexedQuietly(documentId);
            return result;
        } finally {
            releaseWrite(lease);
        }
    }

    /**
     * 手动重建全部已归档文档的向量；不会清理归档之外的残留片段。
     */
    public RebuildResult reindexAll() {
        return reindexArchived(false, ReindexListener.NOOP);
    }

    /**
     * 全量重建：先清空当前集合中由 small-rag 写入的片段，再按归档重建全部文档。
     *
     * <p>没有归档文档时拒绝执行，避免误清空知识库。
     */
    public RebuildResult rebuild() {
        return reindexArchived(true, ReindexListener.NOOP);
    }

    /**
     * 分页列出已归档文档，供管理端查看。
     */
    public DocumentPage listDocuments(Integer limit, Integer offset) {
        requireArchiveEnabled();
        int safeLimit = (limit == null || limit <= 0) ? 20 : Math.min(limit, 100);
        int safeOffset = (offset == null || offset < 0) ? 0 : offset;

        List<ArchivedDocumentSummary> all = documentArchive.listSummaries();
        List<DocumentSummary> documents = all.stream()
                .skip(safeOffset)
                .limit(safeLimit)
                .map(document -> new DocumentSummary(
                        document.documentId(),
                        document.metadata(),
                        document.chunkSignature(),
                        document.updatedAt(),
                        document.textLength()))
                .toList();
        return new DocumentPage(all.size(), safeOffset, safeLimit, documents);
    }

    /**
     * 按归档重建全部文档，并通过 listener 上报阶段与逐篇进度。
     *
     * <p>先校验归档非空（避免误清空），再执行清空（如需），随后重新读取归档列表，
     * 尽量收窄“清空后、重建前”新入库文档被漏掉的时间窗。
     *
     * @param clearFirst 是否先清空当前集合中由本服务写入的片段
     * @param listener   进度回调；为 null 时忽略
     * @return 重建统计
     */
    public RebuildResult reindexArchived(boolean clearFirst, ReindexListener listener) {
        return reindexArchived(clearFirst, listener, Set.of());
    }

    /**
     * 按归档重建全部文档；{@code skipDocumentIds} 中的文档视为已完成，直接跳过。
     *
     * <p>重启续接时使用：不重新清空，只补做上次未完成的文档。
     *
     * @param clearFirst      是否先清空当前集合中由本服务写入的片段
     * @param listener        进度回调；为 null 时忽略
     * @param skipDocumentIds 已完成、应跳过的文档 id
     * @return 重建统计
     */
    public RebuildResult reindexArchived(boolean clearFirst, ReindexListener listener,
            Set<String> skipDocumentIds) {
        requireArchiveEnabled();
        ReindexListener progress = listener == null ? ReindexListener.NOOP : listener;
        Set<String> skip = skipDocumentIds == null ? Set.of() : Set.copyOf(skipDocumentIds);

        if (progress.isCancelled()) {
            progress.onProgress(new ReindexProgress(
                    ReindexProgress.Stage.CANCELLED, 0, 0, 0, 0, null, false));
            return new RebuildResult(0, 0, 0, false);
        }

        if (documentArchive.listSummaries().isEmpty()) {
            if (clearFirst) {
                throw new IllegalStateException("没有归档文档，拒绝清空向量库");
            }
            progress.onProgress(new ReindexProgress(
                    ReindexProgress.Stage.COMPLETED, 0, 0, 0, 0, null, false));
            return new RebuildResult(0, 0, 0, false);
        }

        if (clearFirst) {
            requireWritable(progress, "清空向量库");
            // 清空不可逆：先逐篇确认归档全文仍可读，损坏文档的向量被清掉后无法重建
            List<String> unreadable = new ArrayList<>();
            for (ArchivedDocumentSummary summary : documentArchive.listSummaries()) {
                if (documentArchive.find(summary.documentId()).isEmpty()) {
                    unreadable.add(summary.documentId());
                }
            }
            if (!unreadable.isEmpty()) {
                throw new IllegalStateException("归档文档不可读，拒绝清空向量库: " + unreadable);
            }
            progress.onProgress(new ReindexProgress(
                    ReindexProgress.Stage.CLEARING, 0, 0, 0, 0, null, false));
            vectorStore.delete(new FilterExpressionBuilder()
                    .in(ChunkingService.FIELD_CHUNK_TYPE,
                            ChunkingService.CHUNK_TYPE_CHUNK,
                            ChunkingService.CHUNK_TYPE_CHILD,
                            ChunkingService.CHUNK_TYPE_PARENT)
                    .build());
            progress.onCleared();
            log.info("已清空当前集合中由 small-rag 写入的片段，开始全量重建");
        }

        List<ArchivedDocumentSummary> documents = documentArchive.listSummaries();
        int total = documents.size();
        if (total == 0) {
            progress.onProgress(new ReindexProgress(
                    ReindexProgress.Stage.COMPLETED, 0, 0, 0, 0, null, false));
            return new RebuildResult(0, 0, 0, false);
        }

        String signature = currentSignature();
        int succeeded = 0;
        int failed = 0;
        int consecutiveFailures = 0;
        progress.onProgress(new ReindexProgress(
                ReindexProgress.Stage.REINDEXING, total, 0, 0, 0, null, false));

        for (int index = 0; index < total; index++) {
            if (progress.isCancelled()) {
                log.info("重建任务已取消: processed={}/{}", index, total);
                progress.onProgress(new ReindexProgress(ReindexProgress.Stage.CANCELLED,
                        total, index, succeeded, failed, null, false));
                return new RebuildResult(total, succeeded, failed, false);
            }
            ArchivedDocumentSummary summary = documents.get(index);
            String documentId = summary.documentId();
            if (skip.contains(documentId)) {
                // 续接：上次已成功重建，直接计入进度；跳过代表进度，重置连续失败计数
                succeeded++;
                consecutiveFailures = 0;
                progress.onProgress(new ReindexProgress(ReindexProgress.Stage.REINDEXING,
                        total, index + 1, succeeded, failed, documentId, false));
                continue;
            }
            progress.onProgress(new ReindexProgress(ReindexProgress.Stage.REINDEXING,
                    total, index, succeeded, failed, documentId, false));
            try {
                ArchivedDocument document = documentArchive.find(documentId)
                        .orElseThrow(() -> new IllegalStateException("归档文档不存在: " + documentId));
                reindex(documentId, document.text(), document.metadata(), progress);
                documentArchive.markIndexed(documentId, signature);
                succeeded++;
                consecutiveFailures = 0;
                progress.onDocumentFinished(documentId, true);
            } catch (ReindexRevokedException e) {
                // 写权限已被撤销：立即停止，不能把后续文档算作失败
                log.warn("重建任务写权限已撤销，停止重建: docId={}", documentId);
                throw e;
            } catch (Exception e) {
                failed++;
                consecutiveFailures++;
                progress.onDocumentFinished(documentId, false);
                log.warn("重建失败: docId={}, 原因={}", documentId, e.toString());
                if (consecutiveFailures >= MAX_CONSECUTIVE_FAILURES) {
                    log.error("连续 {} 篇重建失败，中止本次任务", consecutiveFailures);
                    progress.onProgress(new ReindexProgress(ReindexProgress.Stage.ABORTED,
                            total, index + 1, succeeded, failed, documentId, true));
                    return new RebuildResult(total, succeeded, failed, true);
                }
            }
            progress.onProgress(new ReindexProgress(ReindexProgress.Stage.REINDEXING,
                    total, index + 1, succeeded, failed, documentId, false));
        }
        log.info("重建完成: total={}, succeeded={}, failed={}", total, succeeded, failed);
        progress.onProgress(new ReindexProgress(
                ReindexProgress.Stage.COMPLETED, total, total, succeeded, failed, null, false));
        return new RebuildResult(total, succeeded, failed, false);
    }

    private void markIndexedQuietly(String documentId) {
        try {
            documentArchive.markIndexed(documentId, currentSignature());
        } catch (RuntimeException e) {
            log.warn("归档签名更新失败，将在下次启动重新切分: docId={}, 原因={}",
                    documentId, e.toString());
        }
    }

    private String currentSignature() {
        return ChunkingSignature.of(properties, IndexNamespaces.of(properties, qdrantProperties));
    }

    private void requireArchiveEnabled() {
        if (!documentArchive.isEnabled()) {
            throw new IllegalStateException("原始文档归档不可用，无法执行该管理操作");
        }
    }

    /**
     * 单篇写入门控：当前线程已持有现役租约时直接放行（嵌套写入，如目录导入
     * 或重建任务内部回调），否则尝试获取服务层写租约。
     *
     * <p>返回非空租约时由调用方在 finally {@link #releaseWrite(Lease)}；
     * 返回 null 表示复用了外层租约，不得释放。
     *
     * @param kind 写入类型，用于活动标识 {@code service-write:<kind>}
     * @return 本次获取的租约；嵌套写入时为 null
     * @throws IllegalStateException 其他索引活动持有锁时
     */
    private IndexActivityGuard.Lease gateWrite(String kind) {
        if (activity.isHeldByCurrentThread()) {
            return null;
        }
        return activity.tryAcquire("service-write:" + kind)
                .orElseThrow(() -> new IllegalStateException(
                        "索引活动进行中（" + activity.owner().orElse("unknown") + "），请稍后重试"));
    }

    /**
     * 释放 {@link #gateWrite(String)} 获取的租约；嵌套写入（null）为空操作。
     *
     * @param lease 本次获取的租约，可为 null
     */
    private void releaseWrite(IndexActivityGuard.Lease lease) {
        if (lease != null) {
            activity.release(lease);
        }
    }

    /**
     * 批量写入失败时用确定性 point id 幂等重试一次：覆盖同一批 point，
     * 避免瞬时故障留下新旧混合态（或先删后写路径下整篇消失）。
     * 重试前必须复查写栅栏：首次失败后看门狗可能已撤销写权限。
     */
    private void addWithRetry(List<Document> documents, String documentId, ReindexListener progress) {
        try {
            vectorStore.add(documents);
        } catch (RuntimeException e) {
            log.warn("文档写入失败，重试一次: docId={}, 原因={}", documentId, e.toString());
            requireWritable(progress, "重试写入新片段");
            vectorStore.add(documents);
        }
    }

    /**
     * 写栅栏：看门狗撤销写权限后，旧任务不得再发起 Qdrant 变更。
     */
    private static void requireWritable(ReindexListener progress, String action) {
        if (!progress.isWritable()) {
            throw new ReindexRevokedException("重建任务写权限已撤销，拒绝" + action);
        }
    }

    private static void requireDocumentId(String documentId) {
        if (documentId == null || documentId.isBlank()) {
            throw new IllegalArgumentException("documentId 不能为空");
        }
        try {
            UUID.fromString(documentId);
        } catch (IllegalArgumentException e) {
            throw new IllegalArgumentException("documentId 必须是 UUID", e);
        }
    }

    private IngestResult index(String documentId, String text, Map<String, String> metadata) {
        ChunkingService.ChunkingResult chunked = chunkingService.chunk(text, documentId);
        List<Document> documents = buildDocuments(documentId, metadata, chunked);
        vectorStore.add(documents);
        log.info("文档已入库: docId={}, strategy={}, chunks={}, parents={}, metadata={}",
                documentId, chunkingService.strategy(), chunked.chunks().size(),
                chunked.parentCount(), metadata);
        return new IngestResult(documentId, chunked.chunks().size(), chunked.parentCount());
    }

    private List<Document> buildDocuments(String documentId,
            Map<String, String> metadata,
            ChunkingService.ChunkingResult chunked) {
        List<TextChunk> chunks = chunked.chunks();
        if (chunks.isEmpty()) {
            throw new IllegalArgumentException("text 不能为空");
        }
        String ingestedAt = Instant.now().toString();
        String signature = currentSignature();

        List<Document> documents = new ArrayList<>(chunks.size() + chunked.parents().size());
        for (int i = 0; i < chunks.size(); i++) {
            TextChunk chunk = chunks.get(i);
            Map<String, Object> documentMetadata = baseMetadata(metadata, chunk.metadata(), documentId, ingestedAt);
            documentMetadata.put("chunk_index", i);
            documentMetadata.put("chunk_count", chunks.size());
            documents.add(Document.builder()
                    .id(chunkPointUuid(documentId, signature, i).toString())
                    .text(chunk.text())
                    .metadata(documentMetadata)
                    .build());
        }
        // 父块作为独立 point：id 由 parent_id 确定性生成，重切/更新后保持稳定
        for (TextChunk parent : chunked.parents()) {
            String parentId = String.valueOf(parent.metadata().get(ChunkingService.FIELD_PARENT_ID));
            Map<String, Object> documentMetadata = baseMetadata(metadata, parent.metadata(), documentId, ingestedAt);
            documents.add(Document.builder()
                    .id(parentPointUuid(parentId).toString())
                    .text(parent.text())
                    .metadata(documentMetadata)
                    .build());
        }
        return documents;
    }

    private Map<String, Object> baseMetadata(Map<String, String> businessMetadata,
            Map<String, Object> chunkMetadata,
            String documentId,
            String ingestedAt) {
        Map<String, Object> result = new LinkedHashMap<>();
        if (businessMetadata != null) {
            // 有效期标记只属于归档：写入向量 payload 会让“已删向量”的判定失真
            businessMetadata.forEach((key, value) -> {
                if (key == null || !key.startsWith(RETENTION_MARKER_PREFIX)) {
                    result.put(key, value);
                }
            });
        }
        result.putAll(chunkMetadata);
        result.put("doc_id", documentId);
        result.put("chunk_strategy", ChunkingService.strategyName(chunkingService.strategy()));
        result.put("ingested_at", ingestedAt);
        // 统一标签 / 分类的表示形态：frontmatter_tags（逗号字符串）与业务 tags 合并为数组，
        // 便于在 Qdrant 与 SQLite 两端使用同一套 in / eq 过滤表达式。
        DocumentTags.normalize(result);
        return result;
    }

    /**
     * 剥除业务 metadata 中的有效期标记：{@code _retention_*} 只允许由归档内部
     * （{@link DocumentArchive#markMetadata}）写入，调用方携带的同名键会同时污染
     * 归档与向量 payload，并可能绕过 TTL 判定。
     *
     * @param metadata 业务 metadata，可为 null
     * @return 不含 {@link #RETENTION_MARKER_PREFIX} 前缀键的 metadata；无需清洗时原样返回
     */
    private static Map<String, String> withoutRetentionMarkers(Map<String, String> metadata) {
        if (metadata == null || metadata.isEmpty()) {
            return metadata;
        }
        boolean containsMarker = false;
        for (String key : metadata.keySet()) {
            if (key != null && key.startsWith(RETENTION_MARKER_PREFIX)) {
                containsMarker = true;
                break;
            }
        }
        if (!containsMarker) {
            return metadata;
        }
        Map<String, String> sanitized = new LinkedHashMap<>();
        metadata.forEach((key, value) -> {
            if (key == null || !key.startsWith(RETENTION_MARKER_PREFIX)) {
                sanitized.put(key, value);
            }
        });
        return sanitized;
    }

    private static void requireText(String text) {
        if (text == null || text.isBlank()) {
            throw new IllegalArgumentException("text 不能为空");
        }
    }

    /**
     * 把检索命中的分块拼装成带编号、来源与相似度的上下文文本。
     *
     * <p>供 {@code rag_query} 与对话服务共用：按字符预算截断，全部片段都装不进预算时回退固定提示。
     *
     * @param documents 检索命中的分块，按相似度降序
     * @return 上下文文本
     */
    public String buildContext(List<Document> documents) {
        int maxContextChars = Math.max(1, properties.getMaxContextChars());
        int maxChunkChars = Math.max(1, properties.getMaxChunkChars());

        StringBuilder context = new StringBuilder();
        double contextWeight = 0d;
        int index = 1;
        for (Document document : documents) {
            String text = document.getText();
            if (text == null || text.isBlank()) {
                continue;
            }
            text = truncateAroundAnchor(text,
                    document.getMetadata().get("matched_text"), maxChunkChars);
            double textWeight = TextWeights.weight(text);
            if (contextWeight + textWeight > maxContextChars) {
                // 预算不足时跳过当前片段，继续尝试装载后续更短的片段
                continue;
            }
            contextWeight += textWeight + TextWeights.NARROW;

            context.append('[').append(index++).append(']');
            Object source = document.getMetadata().get("source");
            if (source != null && !String.valueOf(source).isBlank()) {
                context.append(" source=").append(source);
            }
            Object headingPath = document.getMetadata().get(MarkdownChunker.FIELD_HEADING_PATH);
            if (headingPath != null && !String.valueOf(headingPath).isBlank()) {
                context.append(" heading=").append(headingPath);
            }
            if (document.getScore() != null) {
                context.append(String.format(Locale.ROOT, " score=%.3f", document.getScore()));
            }
            context.append(' ').append(text).append('\n');
        }
        // 全部命中都装不进预算（如 maxContextChars < maxChunkChars）时回退友好提示，而非空串
        return context.isEmpty() ? properties.getEmptyContextAnswer() : context.toString();
    }

    /**
     * 单片段硬截断：优先以命中子块（matched_text）为中心保留前后文窗口。
     *
     * <p>Parent-Child 展开后的父块可能超过 maxChunkChars；从头部截断会把
     * 位于父块尾部的命中内容切掉。找不到锚点时回退为从头部截断。
     */
    private static String truncateAroundAnchor(String text, Object anchorObj, int maxChars) {
        if (TextWeights.weight(text) <= maxChars) {
            return text;
        }
        String anchor = anchorObj == null ? null : String.valueOf(anchorObj);
        int[] located = locateAnchor(text, anchor);
        if (located == null) {
            // 头部截断：保留权重预算内的前缀
            return text.substring(0, TextWeights.fitChars(text, Math.max(1, maxChars - 1))) + "…";
        }
        int anchorIndex = located[0];

        // 内容预算扣掉可能出现的省略号，保证结果不超过 maxChars（全宽字符当量）
        double budget = Math.max(1, maxChars - 2);
        // fallback 只匹配到锚点头部时，实际可用锚点长度不得超过命中长度
        int anchorLen = Math.min(located[1], TextWeights.fitChars(anchor, budget));
        double anchorWeight = TextWeights.weight(anchor.substring(0, anchorLen));
        int anchorEnd = Math.min(text.length(), anchorIndex + anchorLen);

        double side = Math.max(0d, (budget - anchorWeight) / 2);
        int from = TextWeights.fitCharsBefore(text, anchorIndex, side);
        double usedBefore = TextWeights.weight(text.substring(from, anchorEnd));
        int to = Math.min(text.length(),
                anchorEnd + TextWeights.fitChars(text.substring(anchorEnd), Math.max(0d, budget - usedBefore)));

        // 前向空间被尾部截断时，把剩余预算还给前文
        double used = TextWeights.weight(text.substring(from, to));
        if (from > 0 && used < budget) {
            from = TextWeights.fitCharsBefore(text, from, budget - used);
        }

        StringBuilder result = new StringBuilder();
        if (from > 0) {
            result.append('…');
        }
        result.append(text, from, to);
        if (to < text.length()) {
            result.append('…');
        }
        return result.toString();
    }

    /**
     * 在父块中定位命中子块；完整匹配失败时用锚点前 64 字符退化定位
     * （锚点自身可能在入库后被轻微改写）。
     *
     * @return {起始下标, 实际匹配长度}；找不到时为 null
     */
    private static int[] locateAnchor(String text, String anchor) {
        if (anchor == null || anchor.isBlank()) {
            return null;
        }
        int index = text.indexOf(anchor);
        if (index >= 0) {
            return new int[] {index, anchor.length()};
        }
        String head = anchor.substring(0, Math.min(64, anchor.length()));
        int headIndex = text.indexOf(head);
        return headIndex < 0 ? null : new int[] {headIndex, head.length()};
    }

    /**
     * Parent-Child 检索结果展开：按 parent_id 去重，从 Qdrant 取回父块独立 point，
     * 用父块正文替换命中的子块正文。
     *
     * <p>同一父块的多个子块命中只保留最高分的一条，避免父块正文重复占用
     * 上下文预算；子块原文（去除 heading 前缀）保留在 {@code matched_text}
     * 元数据中，便于排查召回精度，也作为上下文窗口截断的定位锚点。
     * 父块 point 缺失（旧数据 / 取回失败）时回退为子块原文。
     */
    private List<Document> expandToParents(List<Document> children, int limit) {
        if (children == null || children.isEmpty()) {
            return children == null ? List.of() : children;
        }

        // 输入已按相似度降序；putIfAbsent 保留每个父块的最高分命中
        Map<String, Document> bestByParent = new LinkedHashMap<>();
        for (Document child : children) {
            Object parentId = child.getMetadata().get(ChunkingService.FIELD_PARENT_ID);
            String key = parentId != null && !String.valueOf(parentId).isBlank()
                    ? String.valueOf(parentId)
                    : "point:" + child.getId();
            bestByParent.putIfAbsent(key, child);
        }

        Set<String> realParentIds = bestByParent.keySet().stream()
                .filter(key -> !key.startsWith("point:"))
                .collect(Collectors.toSet());
        Map<String, ParentPoint> parents = fetchParents(realParentIds);

        List<Candidate> candidates = new ArrayList<>(bestByParent.size());
        for (Map.Entry<String, Document> entry : bestByParent.entrySet()) {
            Document child = entry.getValue();
            ParentPoint parent = parents.get(entry.getKey());
            if (parent == null) {
                // 回退：父块 point 缺失时保留子块原文，保证检索不中断
                candidates.add(new Candidate(child, null, scoreOrZero(child)));
                continue;
            }
            Map<String, Object> metadata = new LinkedHashMap<>(child.getMetadata());
            metadata.put("matched_text", stripHeadingPrefix(child.getText(),
                    metadata.get(MarkdownChunker.FIELD_HEADING_PATH)));
            Document parentDoc = Document.builder()
                    .id(parent.pointId())
                    .text(parent.text())
                    .metadata(metadata)
                    .score(child.getScore())
                    .build();
            candidates.add(new Candidate(parentDoc, parent.vector(), scoreOrZero(child)));
        }
        return selectTop(candidates, limit);
    }

    private Map<String, ParentPoint> fetchParents(Set<String> parentIds) {
        return pointsPort.fetchParents(parentIds);
    }

    /**
     * parent_id → 父块 point id 的确定性映射，重切后保持稳定。
     */
    public static UUID parentPointUuid(String parentId) {
        return PointIds.parentPointUuid(parentId);
    }

    /**
     * 子块 point id：由文档 id、切分配置签名与块序号确定性生成。
     *
     * <p>同一文档在相同切分配置下重复写入会覆盖同一批 point，不再依赖“先写后删旧”；
     * 切分配置变化时签名变化，新旧 id 不同，仍由 {@code reindex} 写入后删除旧片段。
     *
     * @param documentId 文档 id
     * @param signature  切分配置签名
     * @param index      块序号
     * @return 稳定的 point UUID
     */
    private static UUID chunkPointUuid(String documentId, String signature, int index) {
        return PointIds.chunkPointUuid(documentId, signature, index);
    }

    /**
     * MMR 是否启用：{@code 0 < rag.mmr-lambda < 1} 时启用，λ=1 为纯相关排序。
     */
    private boolean mmrEnabled() {
        double lambda = properties.getMmrLambda();
        return lambda > 0d && lambda < 1d;
    }

    /**
     * 从候选中选出最终 topK：候选不多或 MMR 关闭时按分数截取。
     */
    private List<Document> selectTop(List<Candidate> candidates, int limit) {
        if (candidates.size() <= limit) {
            return candidates.stream().map(Candidate::document).toList();
        }
        if (!mmrEnabled()) {
            return candidates.stream()
                    .sorted(Comparator.comparingDouble(Candidate::score).reversed())
                    .limit(limit)
                    .map(Candidate::document)
                    .toList();
        }
        return selectByMmr(candidates, limit);
    }

    /**
     * MMR（最大边际相关）选择：每轮选出
     * {@code λ·score − (1−λ)·与已选集合的最大余弦相似度} 最大的候选，
     * 在相关性与多样性之间折中。无向量的候选按相似度 0 参与（退化为纯相关）。
     */
    private List<Document> selectByMmr(List<Candidate> candidates, int limit) {
        double lambda = Math.min(1d, Math.max(0d, properties.getMmrLambda()));
        List<Candidate> pool = new ArrayList<>(candidates);
        List<Candidate> selected = new ArrayList<>(limit);

        Candidate first = pool.stream().max(Comparator.comparingDouble(Candidate::score)).orElse(null);
        if (first == null) {
            return List.of();
        }
        selected.add(first);
        pool.remove(first);

        while (selected.size() < limit && !pool.isEmpty()) {
            Candidate best = null;
            double bestValue = Double.NEGATIVE_INFINITY;
            for (Candidate candidate : pool) {
                double value = lambda * candidate.score()
                        - (1 - lambda) * maxSimilarity(candidate.vector(), selected);
                if (value > bestValue) {
                    bestValue = value;
                    best = candidate;
                }
            }
            selected.add(best);
            pool.remove(best);
        }
        return selected.stream().map(Candidate::document).toList();
    }

    /**
     * 非 Parent-Child 策略的 MMR：对候选文本做一次批量 Embedding 后选择。
     * 向量化失败时回退为纯相关排序（输入本身已按分数降序）。
     */
    private List<Document> selectByMmrWithEmbedding(List<Document> documents, int limit) {
        try {
            List<String> texts = documents.stream().map(Document::getText).toList();
            int batchSize = Math.max(1, properties.getChunking().getSemantic().getBatchSize());
            List<float[]> vectors = SemanticTextChunker.embedAll(embeddingModel, texts, batchSize);
            List<Candidate> candidates = new ArrayList<>(documents.size());
            for (int i = 0; i < documents.size(); i++) {
                candidates.add(new Candidate(documents.get(i), vectors.get(i), scoreOrZero(documents.get(i))));
            }
            return selectByMmr(candidates, limit);
        } catch (RuntimeException e) {
            log.warn("MMR 候选向量化失败，回退为纯相关排序: {}", e.toString());
            return documents.subList(0, limit);
        }
    }

    private static double maxSimilarity(float[] vector, List<Candidate> selected) {
        if (vector == null || vector.length == 0) {
            return 0d;
        }
        double max = 0d;
        for (Candidate candidate : selected) {
            if (candidate.vector() == null || candidate.vector().length != vector.length) {
                continue;
            }
            max = Math.max(max, SemanticTextChunker.cosine(vector, candidate.vector()));
        }
        return max;
    }

    private static double scoreOrZero(Document document) {
        return document.getScore() == null ? 0d : document.getScore();
    }

    /**
     * 去掉子块正文前置的 heading_path，得到可在父块中定位的原始子块文本。
     */
    private static String stripHeadingPrefix(String text, Object headingPath) {
        if (text == null || headingPath == null) {
            return text;
        }
        String prefix = headingPath + "\n";
        return text.startsWith(prefix) ? text.substring(prefix.length()) : text;
    }

    private int resolveTopK(Integer topK) {
        int requested = (topK == null || topK <= 0) ? properties.getDefaultTopK() : topK;
        int max = Math.max(1, properties.getMaxTopK());
        return Math.min(requested, max);
    }

    private static String rootMessage(Throwable throwable) {
        Throwable cause = throwable;
        while (cause.getCause() != null && cause.getCause() != cause) {
            cause = cause.getCause();
        }
        String message = cause.getMessage();
        return (message == null || message.isBlank()) ? cause.getClass().getSimpleName() : message;
    }

    /**
     * 入库结果。
     *
     * @param documentId 本次文档 id
     * @param chunkCount 实际写入向量库的子块/片段数；Parent-Child 下为子块数（父块另计）
     * @param parentCount 父块数；非 Parent-Child 策略为 0
     */
    public record IngestResult(String documentId, int chunkCount, int parentCount) {
    }

    /**
     * 归档删除状态。
     */
    public enum ArchiveStatus {
        /** 归档中存在该文档且已删除 */
        DELETED,
        /** 归档中没有该文档（向量已删除，无原文可删） */
        NOT_FOUND,
        /** 归档未启用，未执行归档删除 */
        DISABLED,
        /** 归档删除失败，摘要索引可能残留幽灵条目 */
        FAILED
    }

    /**
     * 删除结果。
     *
     * @param documentExisted 归档启用时该文档是否存在于归档；归档禁用时为 false
     * @param archiveStatus   归档删除状态
     */
    public record DeleteResult(boolean documentExisted, ArchiveStatus archiveStatus) {
    }

    /**
     * 文档分页结果。
     */
    public record DocumentPage(int total, int offset, int limit, List<DocumentSummary> documents) {
    }

    /**
     * 归档文档摘要（不返回全文）。
     */
    public record DocumentSummary(String documentId,
            Map<String, String> metadata,
            String chunkSignature,
            String updatedAt,
            int textLength) {
    }

    /**
     * 重建结果。
     *
     * @param total     已归档文档总数
     * @param succeeded 成功重建数
     * @param failed    失败数
     * @param aborted   是否因连续失败而中止
     */
    public record RebuildResult(int total, int succeeded, int failed, boolean aborted) {
    }

    /**
     * MMR 候选：文档 + 参与多样性计算的向量（可为 null）+ 相关性分数。
     */
    private record Candidate(Document document, float[] vector, double score) {
    }
}
