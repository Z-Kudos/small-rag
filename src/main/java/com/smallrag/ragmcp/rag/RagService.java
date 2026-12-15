package com.smallrag.ragmcp.rag;

import com.smallrag.ragmcp.config.QdrantProperties;
import com.smallrag.ragmcp.config.RagProperties;
import com.smallrag.ragmcp.rag.archive.ArchivedDocument;
import com.smallrag.ragmcp.rag.archive.ArchivedDocumentSummary;
import com.smallrag.ragmcp.rag.archive.DocumentArchive;
import com.smallrag.ragmcp.rag.reindex.ReindexListener;
import com.smallrag.ragmcp.rag.chunking.ChunkingService;
import com.smallrag.ragmcp.rag.chunking.ChunkingSignature;
import com.smallrag.ragmcp.rag.vectorstore.IndexNamespaces;
import com.smallrag.ragmcp.rag.vectorstore.CleanupResult;
import com.smallrag.ragmcp.rag.vectorstore.DocumentPointsPort;
import com.smallrag.ragmcp.rag.vectorstore.PointIds;
import lombok.extern.slf4j.Slf4j;
import org.springframework.ai.document.Document;
import org.springframework.ai.embedding.EmbeddingModel;
import org.springframework.ai.vectorstore.VectorStore;
import org.springframework.ai.vectorstore.filter.FilterExpressionBuilder;
import org.springframework.stereotype.Service;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.function.Supplier;

/**
 * RAG 检索服务：分块入库 + 向量检索 + 上下文拼装。
 *
 * <p>检索路径只使用向量（Embedding）模型；可选的对话能力（{@code rag/chat}）需要
 * 单独配置 Chat 模型。{@code rag_query} 返回的是检索增强后的上下文，由调用方 Agent
 * 自行生成回答。
 *
 * <p>Parent-Child 存储：父块作为独立 point（id 由 parent_id 确定性生成，
 * {@code chunk_type=parent}）与子块同集合写入；子块只携带 {@code parent_id}，
 * 检索命中后按 id 取回父块正文与向量。父块向量同时用于 MMR 多样性选择，
 * 不产生额外 Embedding 调用。
 *
 * @author zjk
 */
@Service
@Slf4j
public class RagService {

    public static final String CONTENT_FIELD = "content";

    /**
     * 向量数据有效期标记的元数据前缀（例如 {@code _retention_vectors_deleted_at}）：
     * 只属于归档，不进入向量 payload。
     */
    public static final String RETENTION_MARKER_PREFIX = "_retention_";

    /** 空查询提示：与空知识库 / 预算不足提示区分，避免误报成“没有内容”。 */
    private static final String EMPTY_QUERY_MESSAGE = "查询内容不能为空。";

    private final VectorStore vectorStore;
    private final RagProperties properties;
    private final KnowledgeBaseProbe knowledgeBaseProbe;
    private final ChunkingService chunkingService;
    private final DocumentArchive documentArchive;
    private final DocumentPointsPort pointsPort;
    private final IndexActivityGuard activity;
    private final ContextAssembler contextAssembler;
    private final RagSearchService searchService;
    private final DocumentReindexer documentReindexer;
    private final RagRebuildRunner rebuildRunner;

    public RagService(VectorStore vectorStore,
            RagProperties properties,
            QueryCircuitBreaker queryBreaker,
            QdrantProperties qdrantProperties,
            KnowledgeBaseProbe knowledgeBaseProbe,
            ChunkingService chunkingService,
            DocumentArchive documentArchive,
            DocumentPointsPort pointsPort,
            EmbeddingModel embeddingModel,
            IndexActivityGuard activity) {
        this.vectorStore = vectorStore;
        this.properties = properties;
        this.knowledgeBaseProbe = knowledgeBaseProbe;
        this.chunkingService = chunkingService;
        this.documentArchive = documentArchive;
        this.pointsPort = pointsPort;
        this.activity = activity;
        this.contextAssembler = new ContextAssembler(properties);
        this.searchService = new RagSearchService(vectorStore, properties, queryBreaker,
                knowledgeBaseProbe, chunkingService, pointsPort, embeddingModel);
        // 用构造参数（而非 this）生成签名 Supplier，避免构造期泄漏未完成的对象
        Supplier<String> signature = () -> ChunkingSignature.of(properties,
                IndexNamespaces.of(properties, qdrantProperties));
        this.documentReindexer = new DocumentReindexer(vectorStore, chunkingService, pointsPort, signature, activity);
        this.rebuildRunner = new RagRebuildRunner(documentReindexer, documentArchive, vectorStore, signature, activity);
    }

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
            return EMPTY_QUERY_MESSAGE;
        }

        List<Document> documents;
        try {
            documents = search(query, topK, true, tags, category);
        } catch (QueryUnavailableException e) {
            // 熔断打开的专用提示直接透传，不拼展开根因英文信息
            return e.getMessage();
        } catch (Exception e) {
            log.warn("知识库检索失败: query={}, 原因={}", query, e.toString());
            return "知识库检索失败，请确认向量库与 Embedding 模型可用：" + Exceptions.rootMessage(e);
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
     * @param category      分类（单值，大小写不敏感，按 {@code trim + 小写} 规范化）；null 或空表示不过滤
     * @return 按相似度降序排列的分块
     */
    public List<Document> search(String query, Integer topK, boolean expandParents,
            List<String> tags, String category) {
        return searchService.search(query, topK, expandParents, tags, category);
    }

    /**
     * 仅做向量检索。
     *
     * @param query         自然语言查询
     * @param topK          返回片段数，null 或非正数时使用默认值
     * @param expandParents Parent-Child 策略下是否展开为去重后的父块结果
     * @return 按相似度降序排列的分块
     */
    public List<Document> search(String query, Integer topK, boolean expandParents) {
        return search(query, topK, expandParents, null, null);
    }

    /**
     * 按配置的切分策略把纯文本切块后写入向量库（Qdrant / SQLite），并归档原始文档。
     *
     * @param text     文本内容
     * @param metadata 业务元数据，可为 null
     * @return 文档 id、写入片段数与父块数
     */
    public IngestResult ingest(String text, Map<String, String> metadata) {
        // 廉价参数校验先于门控：非法参数不应因他线程持锁而被报成“索引活动进行中”
        DocumentReindexer.requireText(text);
        IndexActivityGuard.Lease lease = activity.acquireServiceWrite("ingest");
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
                // 入库可能已部分写入：先清掉该文档的残留片段；只有清理成功才删除归档。
                // 清理失败时保留归档（签名为 null），启动自愈会按同一 doc_id 重写并删除旧片段，
                // 否则残留片段仍可被检索、而唯一能对账的原文已被删掉
                boolean cleaned = false;
                try {
                    vectorStore.delete(new FilterExpressionBuilder().eq("doc_id", documentId).build());
                    cleaned = true;
                } catch (Exception cleanupError) {
                    log.warn("入库失败后清理残留片段失败: docId={}, 原因={}",
                            documentId, cleanupError.toString());
                }
                if (cleaned) {
                    try {
                        documentArchive.delete(documentId);
                    } catch (RuntimeException archiveError) {
                        // 归档删除失败不能覆盖真正的入库失败：保留原异常并附带 suppressed
                        e.addSuppressed(archiveError);
                        log.warn("入库失败后删除归档失败（原异常优先）: docId={}, 原因={}",
                                documentId, archiveError.toString());
                    }
                } else {
                    log.warn("保留归档以便启动自愈对账: docId={}", documentId);
                }
                throw e;
            }
        } finally {
            activity.releaseServiceWrite(lease);
        }
    }

    /**
     * 使用当前切分配置重建单篇文档的向量。
     *
     * <p>切分、旧 point 处理与写栅栏由 {@link DocumentReindexer} 负责：
     * 能安全枚举旧 point id 时先写新片段再删旧片段，否则回退为先删后写。
     *
     * @param documentId 原文档 id
     * @param text       原始全文
     * @param metadata   入库时的业务元数据
     * @return 重切结果（文档 id、子块数、父块数）
     */
    public IngestResult reindex(String documentId, String text, Map<String, String> metadata) {
        // 廉价参数校验先于门控
        DocumentReindexer.requireDocumentId(documentId);
        DocumentReindexer.requireText(text);
        IndexActivityGuard.Lease lease = activity.acquireServiceWrite("reindex");
        try {
            return documentReindexer.reindex(documentId, text, metadata, ReindexListener.NOOP);
        } finally {
            activity.releaseServiceWrite(lease);
        }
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
        IndexActivityGuard.Lease lease = activity.acquireServiceWrite("cleanup-orphans");
        try {
            return pointsPort.cleanupOrphans();
        } finally {
            activity.releaseServiceWrite(lease);
        }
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
     * @return 写入结果（文档 id、子块数、父块数）
     */
    public IngestResult upsert(String documentId, String text, Map<String, String> metadata) {
        // 廉价参数校验先于门控
        DocumentReindexer.requireDocumentId(documentId);
        DocumentReindexer.requireText(text);
        IndexActivityGuard.Lease lease = activity.acquireServiceWrite("upsert");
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
            activity.releaseServiceWrite(lease);
        }
    }

    /**
     * 更新已归档文档：metadata 为 null 时保留原元数据；更新后立即重建向量。
     *
     * @param documentId 文档 id
     * @param text       新的完整文本
     * @param metadata   新元数据；为 null 时沿用原元数据
     * @return 更新结果（文档 id、子块数、父块数）
     */
    public IngestResult update(String documentId, String text, Map<String, String> metadata) {
        // 廉价参数校验先于门控
        DocumentReindexer.requireDocumentId(documentId);
        DocumentReindexer.requireText(text);
        IndexActivityGuard.Lease lease = activity.acquireServiceWrite("update");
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
            activity.releaseServiceWrite(lease);
        }
    }

    /**
     * 删除文档的全部向量与原文归档。
     *
     * <p>归档启用且文档存在时，先把归档的切分签名预复位为 {@code null}，再删除向量，
     * 最后删除归档：任何一步失败或进程崩溃后，启动自动重切都会按原文重新入库，
     * 不会停留在“归档在、向量无”且签名仍是最新的永久半删除态。
     *
     * <p>预复位失败时中止删除（不删向量、不删归档），返回 {@link ArchiveStatus#FAILED}
     * 让调用方重试；归档删除失败时同样返回 FAILED（文档保留，签名已为 {@code null}）。
     *
     * @param documentId 文档 id
     * @return 删除结果：归档中是否存在该文档，以及归档删除状态
     */
    public DeleteResult delete(String documentId) {
        // 廉价参数校验先于门控
        DocumentReindexer.requireDocumentId(documentId);
        IndexActivityGuard.Lease lease = activity.acquireServiceWrite("delete");
        try {
            boolean archiveEnabled = documentArchive.isEnabled();
            Optional<ArchivedDocument> archived =
                    archiveEnabled ? documentArchive.find(documentId) : Optional.empty();
            boolean documentExisted = archived.isPresent();
            if (documentExisted) {
                // 崩溃安全的删除顺序：先失效签名，再删向量，最后删归档。
                // 预复位失败必须中止：向量还在，文档仍可正常检索与重试
                try {
                    ArchivedDocument document = archived.get();
                    documentArchive.save(documentId, document.text(), document.metadata(), null);
                } catch (RuntimeException e) {
                    log.error("删除文档前复位切分签名失败，已中止删除（向量与归档保持不变）: docId={}, 原因={}",
                            documentId, e.toString());
                    return new DeleteResult(true, ArchiveStatus.FAILED);
                }
            }
            vectorStore.delete(new FilterExpressionBuilder().eq("doc_id", documentId).build());
            ArchiveStatus archiveStatus;
            if (!archiveEnabled) {
                archiveStatus = ArchiveStatus.DISABLED;
            } else if (documentArchive.delete(documentId)) {
                archiveStatus = documentExisted ? ArchiveStatus.DELETED : ArchiveStatus.NOT_FOUND;
            } else {
                archiveStatus = ArchiveStatus.FAILED;
                log.error("删除文档时归档删除失败，签名已复位，下次启动将重新入库: docId={}", documentId);
            }
            if (archiveStatus == ArchiveStatus.FAILED) {
                log.warn("文档删除未完成（向量已删、归档保留）: docId={}", documentId);
            } else {
                log.info("文档已删除: docId={}, archiveStatus={}", documentId, archiveStatus);
            }
            return new DeleteResult(documentExisted, archiveStatus);
        } finally {
            activity.releaseServiceWrite(lease);
        }
    }

    /**
     * 手动重建单篇已归档文档的向量。
     *
     * <p>重切失败时把归档签名复位为 {@code null}（保留原文与元数据）：先删后写回退路径
     * 可能已删除旧片段，签名若仍等于当前配置，启动自动重切会误判为最新而跳过，
     * 文档将再也无法自动恢复。复位后启动自愈会按归档原文重新切分。
     */
    public IngestResult reindexDocument(String documentId) {
        // 廉价参数校验先于门控
        DocumentReindexer.requireDocumentId(documentId);
        IndexActivityGuard.Lease lease = activity.acquireServiceWrite("reindex-document");
        try {
            requireArchiveEnabled();
            ArchivedDocument document = documentArchive.find(documentId)
                    .orElseThrow(() -> new IllegalArgumentException("归档文档不存在: " + documentId));

            // 与 upsert / update 对齐：先置空签名再重切。先删后写路径叠加进程崩溃时
            // catch 不会执行，旧签名会让启动自愈误判“已是最新”而永久跳过。
            // 失效失败只告警：重切仍可能成功，不能因此提前失败
            boolean signatureInvalidated = false;
            try {
                documentArchive.save(documentId, document.text(), document.metadata(), null);
                signatureInvalidated = true;
            } catch (RuntimeException e) {
                log.warn("重切前失效归档签名失败: docId={}, 原因={}", documentId, e.toString());
            }
            try {
                IngestResult result = reindex(documentId, document.text(), document.metadata());
                markIndexedQuietly(documentId);
                return result;
            } catch (RuntimeException e) {
                if (!signatureInvalidated) {
                    resetSignatureQuietly(document);
                }
                throw e;
            }
        } finally {
            activity.releaseServiceWrite(lease);
        }
    }

    /**
     * 把归档签名复位为 {@code null}，让启动自动重切按原文重建。
     *
     * <p>复位本身失败只记 error：不能覆盖正在传播的原始异常，也不能改变删除/重切结果。
     */
    private void resetSignatureQuietly(ArchivedDocument document) {
        try {
            documentArchive.save(document.documentId(), document.text(), document.metadata(), null);
        } catch (RuntimeException e) {
            log.error("复位归档签名失败，需手动重建: docId={}, 原因={}",
                    document.documentId(), e.toString());
        }
    }

    /**
     * 手动重建全部已归档文档的向量；不会清理归档之外的残留片段。
     */
    public RebuildResult reindexAll() {
        IndexActivityGuard.Lease lease = activity.acquireServiceWrite("reindex-all");
        try {
            return rebuildRunner.reindexAll();
        } finally {
            activity.releaseServiceWrite(lease);
        }
    }

    /**
     * 全量重建：先清空当前集合中由 small-rag 写入的片段，再按归档重建全部文档。
     *
     * <p>没有归档文档时拒绝执行，避免误清空知识库。
     */
    public RebuildResult rebuild() {
        IndexActivityGuard.Lease lease = activity.acquireServiceWrite("rebuild");
        try {
            return rebuildRunner.rebuild();
        } finally {
            activity.releaseServiceWrite(lease);
        }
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
     * <p>与其它公共写入口一致，本方法自行获取索引活动租约；重建任务线程已持有租约时
     * 作为嵌套写入复用（{@link IndexActivityGuard#acquireServiceWrite(String)}）。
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
     * <p>重启续接时使用：不重新清空，只补做上次未完成的文档。与
     * {@link #reindexArchived(boolean, ReindexListener)} 一样自行获取索引活动租约。
     *
     * @param clearFirst      是否先清空当前集合中由本服务写入的片段
     * @param listener        进度回调；为 null 时忽略
     * @param skipDocumentIds 已完成、应跳过的文档 id
     * @return 重建统计
     */
    public RebuildResult reindexArchived(boolean clearFirst, ReindexListener listener,
            Set<String> skipDocumentIds) {
        IndexActivityGuard.Lease lease = activity.acquireServiceWrite("reindex-archived");
        try {
            return rebuildRunner.reindexArchived(clearFirst, listener, skipDocumentIds);
        } finally {
            activity.releaseServiceWrite(lease);
        }
    }

    private void markIndexedQuietly(String documentId) {
        try {
            documentArchive.markIndexed(documentId, currentSignature());
        } catch (RuntimeException e) {
            log.warn("归档签名更新失败，将在下次启动重新切分: docId={}, 原因={}",
                    documentId, e.toString());
        }
    }

    /**
     * @return 当前切分配置的签名（归档标记与编辑回执共用的唯一来源）
     */
    public String currentSignature() {
        return documentReindexer.currentSignature();
    }

    void requireArchiveEnabled() {
        if (!documentArchive.isEnabled()) {
            throw new IllegalStateException("原始文档归档不可用，无法执行该管理操作");
        }
    }

    private IngestResult index(String documentId, String text, Map<String, String> metadata) {
        ChunkingService.ChunkingResult chunked = chunkingService.chunk(text, documentId);
        List<Document> documents = documentReindexer.buildDocuments(documentId, metadata, chunked);
        vectorStore.add(documents);
        log.info("文档已入库: docId={}, strategy={}, chunks={}, parents={}, metadata={}",
                documentId, chunkingService.strategy(), chunked.chunks().size(),
                chunked.parentCount(), metadata);
        return new IngestResult(documentId, chunked.chunks().size(), chunked.parentCount());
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

    /**
     * 把检索命中的分块拼装成带编号、来源与相似度的上下文文本。
     *
     * <p>供 {@code rag_query} 与对话服务共用：按字符预算截断，全部片段都装不进预算时回退固定提示。
     *
     * @param documents 检索命中的分块，按相似度降序
     * @return 上下文文本
     */
    public String buildContext(List<Document> documents) {
        return contextAssembler.buildContext(documents);
    }

    /**
     * parent_id → 父块 point id 的确定性映射，重切后保持稳定。
     */
    public static UUID parentPointUuid(String parentId) {
        return PointIds.parentPointUuid(parentId);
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
        /** 归档删除失败：文档保留，切分签名已复位，下次启动自动重切会重新入库 */
        FAILED
    }

    /**
     * 删除结果。
     *
     * @param documentExisted 归档启用时该文档是否存在于归档；归档禁用时为 false
     * @param archiveStatus   归档删除状态；FAILED 表示文档被保留，MCP 回执 deleted=false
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
     * @param succeeded 成功数；重启续接时包含上次已完成而本次跳过的文档
     * @param failed    失败数
     * @param aborted   是否因连续失败而中止
     */
    public record RebuildResult(int total, int succeeded, int failed, boolean aborted) {
    }
}
