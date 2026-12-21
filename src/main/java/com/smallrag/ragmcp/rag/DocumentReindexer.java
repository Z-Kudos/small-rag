package com.smallrag.ragmcp.rag;

import com.smallrag.ragmcp.rag.chunking.ChunkingService;
import com.smallrag.ragmcp.rag.chunking.TextChunk;
import com.smallrag.ragmcp.rag.metadata.DocumentTags;
import com.smallrag.ragmcp.rag.reindex.ReindexListener;
import com.smallrag.ragmcp.rag.reindex.ReindexRevokedException;
import com.smallrag.ragmcp.rag.vectorstore.DocumentPointsPort;
import com.smallrag.ragmcp.rag.vectorstore.PointIds;
import lombok.extern.slf4j.Slf4j;
import org.springframework.ai.document.Document;
import org.springframework.ai.vectorstore.VectorStore;
import org.springframework.ai.vectorstore.filter.FilterExpressionBuilder;

import java.time.Instant;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.function.Supplier;

/**
 * 单篇文档的切分、元数据组装与向量写入。
 *
 * <p>从 {@link RagService} 抽出，消除重建循环与 RAG 服务之间的双向依赖：
 * {@link RagRebuildRunner} 只依赖本类、归档与向量库，不再回指 {@link RagService}。
 * 确定性子块 point id、写栅栏（{@link ReindexListener#isWritable()}）与批量写入重试
 * 都由本类统一处理，入库与重切共用同一套文档构建逻辑。
 *
 * @author zjk
 */
@Slf4j
class DocumentReindexer {

    private final VectorStore vectorStore;
    private final ChunkingService chunkingService;
    private final DocumentPointsPort pointsPort;
    private final Supplier<String> signature;
    private final IndexActivityGuard activity;

    DocumentReindexer(VectorStore vectorStore,
            ChunkingService chunkingService,
            DocumentPointsPort pointsPort,
            Supplier<String> signature,
            IndexActivityGuard activity) {
        this.vectorStore = vectorStore;
        this.chunkingService = chunkingService;
        this.pointsPort = pointsPort;
        this.signature = signature;
        this.activity = activity;
    }

    /**
     * 当前切分配置签名；用于归档标记与确定性 point id。
     *
     * @return 切分配置签名
     */
    String currentSignature() {
        return signature.get();
    }

    /**
     * 使用当前切分配置重建单篇文档的向量，并在每次向量库变更前校验写栅栏。
     *
     * <p>先完成切分（语义策略可能包含 Embedding 调用），再查询旧 point id：
     * 能安全枚举时<b>先写入新片段、再删除旧片段</b>，避免 Embedding/Qdrant 失败导致
     * 文档在重切窗口内不可检索；无法枚举时回退为先删后写。
     *
     * <p>本方法是单篇写入的最低层入口，自行获取索引活动租约：直接调用内部 API 也不能
     * 绕过与重建 / 目录导入 / TTL 的互斥；调用线程已持有租约时嵌套复用。
     *
     * @param documentId 原文档 id
     * @param text       原始全文
     * @param metadata   入库时的业务元数据
     * @param progress   进度 / 写权限回调
     * @return 重切结果（文档 id、子块数、父块数）
     */
    RagService.IngestResult reindex(String documentId, String text, Map<String, String> metadata,
            ReindexListener progress) {
        requireDocumentId(documentId);
        requireText(text);

        IndexActivityGuard.Lease lease = activity.acquireServiceWrite("document-reindex");
        try {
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
            return new RagService.IngestResult(documentId, chunked.chunks().size(), chunked.parentCount());
        } finally {
            activity.releaseServiceWrite(lease);
        }
    }

    /**
     * 把切分结果展开为可写入向量库的文档：子块带确定性 point id，父块按 parent_id 生成独立 point。
     *
     * @param documentId 文档 id
     * @param metadata   业务元数据
     * @param chunked    切分结果
     * @return 待写入的文档列表
     */
    List<Document> buildDocuments(String documentId,
            Map<String, String> metadata,
            ChunkingService.ChunkingResult chunked) {
        List<TextChunk> chunks = chunked.chunks();
        if (chunks.isEmpty()) {
            // 文本已在入口通过 requireText：这里为空是切分器/配置没有产出，不是入参为空
            throw new IllegalArgumentException("切分结果为空，请检查文本内容或切分配置");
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
                    .id(PointIds.chunkPointUuid(documentId, signature, i).toString())
                    .text(chunk.text())
                    .metadata(documentMetadata)
                    .build());
        }
        // 父块作为独立 point：id 由 parent_id 确定性生成，重切/更新后保持稳定
        for (TextChunk parent : chunked.parents()) {
            String parentId = String.valueOf(parent.metadata().get(ChunkingService.FIELD_PARENT_ID));
            Map<String, Object> documentMetadata = baseMetadata(metadata, parent.metadata(), documentId, ingestedAt);
            documents.add(Document.builder()
                    .id(PointIds.parentPointUuid(parentId).toString())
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
                if (key == null || !key.startsWith(RagService.RETENTION_MARKER_PREFIX)) {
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
     * 写栅栏：看门狗撤销写权限后，旧任务不得再发起向量库变更。
     *
     * @param progress 进度 / 写权限回调
     * @param action   即将执行的动作，用于错误信息
     */
    static void requireWritable(ReindexListener progress, String action) {
        if (!progress.isWritable()) {
            throw new ReindexRevokedException("重建任务写权限已撤销，拒绝" + action);
        }
    }

    /**
     * 校验文档 id 非空且为规范形式（小写）的 UUID。
     *
     * <p>{@link UUID#fromString(String)} 是宽松解析（{@code 1-1-1-1-1} 也会成功），
     * 与 {@link PointIds#parsePointId(String)} 的规范口径对齐：解析后必须能还原成
     * 同一字符串，避免非规范 id 在 Qdrant 与 SQLite 后端表现不一致。
     *
     * <p>大小写敏感：documentId 原样参与 point id 生成、payload 过滤与归档文件名，
     * 大写变体会被当成另一篇文档；point 级工具解析 UUID 后统一为小写，两者必须一致。
     *
     * @param documentId 文档 id
     */
    static void requireDocumentId(String documentId) {
        if (documentId == null || documentId.isBlank()) {
            throw new IllegalArgumentException("documentId 不能为空");
        }
        UUID uuid;
        try {
            uuid = UUID.fromString(documentId);
        } catch (IllegalArgumentException e) {
            throw new IllegalArgumentException("documentId 必须是 UUID", e);
        }
        if (!uuid.toString().equals(documentId)) {
            throw new IllegalArgumentException("documentId 必须是规范的 UUID 形式（小写）: " + documentId);
        }
    }

    /**
     * 校验文本非空白。
     *
     * @param text 文本内容
     */
    static void requireText(String text) {
        if (text == null || text.isBlank()) {
            throw new IllegalArgumentException("text 不能为空");
        }
    }
}
