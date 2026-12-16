package com.smallrag.ragmcp.rag;

import com.smallrag.ragmcp.rag.archive.ArchivedDocument;
import com.smallrag.ragmcp.rag.archive.ArchivedDocumentSummary;
import com.smallrag.ragmcp.rag.archive.DocumentArchive;
import com.smallrag.ragmcp.rag.chunking.ChunkingService;
import com.smallrag.ragmcp.rag.reindex.ReindexListener;
import com.smallrag.ragmcp.rag.reindex.ReindexProgress;
import com.smallrag.ragmcp.rag.reindex.ReindexRevokedException;
import lombok.extern.slf4j.Slf4j;
import org.springframework.ai.vectorstore.VectorStore;
import org.springframework.ai.vectorstore.filter.FilterExpressionBuilder;

import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.function.Supplier;

/**
 * 全量重建循环：清空、续接跳过、逐篇重建与进度上报。
 *
 * <p>从 {@link RagService} 抽出，行为不变。单篇重建与写栅栏由
 * {@link DocumentReindexer} 提供，本类不再回指 {@link RagService}。
 *
 * @author zjk
 */
@Slf4j
class RagRebuildRunner {

    private static final int MAX_CONSECUTIVE_FAILURES = 3;

    private final DocumentReindexer reindexer;
    private final DocumentArchive documentArchive;
    private final VectorStore vectorStore;
    private final Supplier<String> signature;
    private final IndexActivityGuard activity;

    RagRebuildRunner(DocumentReindexer reindexer, DocumentArchive documentArchive,
            VectorStore vectorStore, Supplier<String> signature, IndexActivityGuard activity) {
        this.reindexer = reindexer;
        this.documentArchive = documentArchive;
        this.vectorStore = vectorStore;
        this.signature = signature;
        this.activity = activity;
    }

    /**
     * 手动重建全部已归档文档的向量；不会清理归档之外的残留片段。
     */
    RagService.RebuildResult reindexAll() {
        return reindexArchived(false, ReindexListener.NOOP);
    }

    /**
     * 全量重建：先清空当前集合中由 small-rag 写入的片段，再按归档重建全部文档。
     *
     * <p>没有归档文档时拒绝执行，避免误清空知识库。
     */
    RagService.RebuildResult rebuild() {
        return reindexArchived(true, ReindexListener.NOOP);
    }

    /**
     * 按归档重建全部文档，并通过 listener 上报阶段与逐篇进度。
     *
     * @param clearFirst 是否先清空当前集合中由本服务写入的片段
     * @param listener   进度回调；为 null 时忽略
     * @return 重建统计
     */
    RagService.RebuildResult reindexArchived(boolean clearFirst, ReindexListener listener) {
        return reindexArchived(clearFirst, listener, Set.of());
    }

    /**
     * 按归档重建全部文档；{@code skipDocumentIds} 中的文档视为已完成，直接跳过。
     *
     * <p>重启续接时使用：不重新清空，只补做上次未完成的文档。
     *
     * <p>本方法是重建循环的最低层入口，自行获取索引活动租约：直接调用内部 API 也不能
     * 绕过与单篇写入 / 目录导入 / TTL 的互斥；调用线程已持有租约时嵌套复用。
     *
     * @param clearFirst      是否先清空当前集合中由本服务写入的片段
     * @param listener        进度回调；为 null 时忽略
     * @param skipDocumentIds 已完成、应跳过的文档 id；{@code clearFirst=true} 时忽略
     * @return 重建统计
     */
    RagService.RebuildResult reindexArchived(boolean clearFirst, ReindexListener listener,
            Set<String> skipDocumentIds) {
        IndexActivityGuard.Lease lease = activity.acquireServiceWrite("reindex-archived");
        try {
            if (!documentArchive.isEnabled()) {
                throw new IllegalStateException("原始文档归档不可用，无法执行该管理操作");
            }
            ReindexListener progress = listener == null ? ReindexListener.NOOP : listener;
            Set<String> skip = skipDocumentIds == null ? Set.of() : Set.copyOf(skipDocumentIds);
            if (clearFirst && !skip.isEmpty()) {
                // 清空后不存在“已完成”文档：继续跳过会让被清掉的向量永久缺失却计入成功
                log.warn("clearFirst=true 时忽略 skipDocumentIds: ignored={}", skip.size());
                skip = Set.of();
            }

            if (progress.isCancelled()) {
                progress.onProgress(new ReindexProgress(
                        ReindexProgress.Stage.CANCELLED, 0, 0, 0, 0, null, false));
                return new RagService.RebuildResult(0, 0, 0, false);
            }

            if (documentArchive.listSummaries().isEmpty()) {
                if (clearFirst) {
                    throw new IllegalStateException("没有归档文档，拒绝清空向量库");
                }
                progress.onProgress(new ReindexProgress(
                        ReindexProgress.Stage.COMPLETED, 0, 0, 0, 0, null, false));
                return new RagService.RebuildResult(0, 0, 0, false);
            }

            if (clearFirst) {
                if (!precheckClearable(progress)) {
                    progress.onProgress(cancelledProgress(0, 0, 0, 0));
                    return new RagService.RebuildResult(0, 0, 0, false);
                }
                // 先失效全部签名再清空向量（fail-closed）：失效失败即中止且不清空。
                // 清空之后任意崩溃点签名都已为 null，启动自愈会重切，而不是因旧签名被判为
                // 已最新而永久缺向量（审计 F-3-1）；失效后崩溃只多一次重切，不丢数据
                documentArchive.invalidateAllSignatures();
                // 失效是整轮 O(N) 写盘：期间看门狗可能撤销写权限、用户可能取消，清空前必须复检。
                // 此时放弃清空是安全的：签名已为 null，启动自愈会重切；撤销照常上抛，取消照常发 CANCELLED。
                DocumentReindexer.requireWritable(progress, "清空向量库");
                if (progress.isCancelled()) {
                    progress.onProgress(cancelledProgress(0, 0, 0, 0));
                    return new RagService.RebuildResult(0, 0, 0, false);
                }
                clearVectors(progress);
            }

            List<ArchivedDocumentSummary> documents = documentArchive.listSummaries();
            int total = documents.size();
            if (total == 0) {
                if (clearFirst) {
                    // 预检时归档非空，清空向量库后却读不到文档：任务不能假装 COMPLETED
                    throw new IllegalStateException("清空向量库后归档列表为空，拒绝报告重建完成");
                }
                progress.onProgress(new ReindexProgress(
                        ReindexProgress.Stage.COMPLETED, 0, 0, 0, 0, null, false));
                return new RagService.RebuildResult(0, 0, 0, false);
            }
            return reindexDocuments(documents, skip, signature.get(), progress);
        } finally {
            activity.releaseServiceWrite(lease);
        }
    }

    /**
     * 清空前的写栅栏、可读性预检与取消检查。
     *
     * <p>清空不可逆：先逐篇确认归档全文仍可读，损坏文档的向量被清掉后无法重建。
     * 摘要索引会静默跳过损坏文件，因此先直接扫描文件校验，再核对摘要条目。
     * 预检通过后调用方才可失效签名并清空。
     *
     * @param progress 进度回调
     * @return false 表示预检期间收到取消；true 表示可以进入不可逆步骤
     */
    private boolean precheckClearable(ReindexListener progress) {
        DocumentReindexer.requireWritable(progress, "清空向量库");
        Set<String> unreadable = new HashSet<>(documentArchive.verifyAllReadable());
        for (ArchivedDocumentSummary summary : documentArchive.listSummaries()) {
            if (progress.isCancelled()) {
                return false;
            }
            if (!unreadable.contains(summary.documentId())
                    && documentArchive.find(summary.documentId()).isEmpty()) {
                unreadable.add(summary.documentId());
            }
        }
        if (!unreadable.isEmpty()) {
            throw new IllegalStateException("归档文档不可读，拒绝清空向量库: " + unreadable);
        }
        return true;
    }

    /**
     * 清空当前集合中由 small-rag 写入的片段。
     *
     * <p>只能在前置预检通过且签名已失效后调用；清空本身不可取消。
     *
     * @param progress 进度回调
     */
    private void clearVectors(ReindexListener progress) {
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

    /**
     * 逐篇重建：续接跳过、协作式取消、连续失败中止与进度上报。
     *
     * @param documents        待重建的归档摘要
     * @param skip             上次已完成、本次跳过的文档 id
     * @param currentSignature 本次重建使用的切分配置签名
     * @param progress         进度回调
     * @return 重建统计
     */
    private RagService.RebuildResult reindexDocuments(List<ArchivedDocumentSummary> documents,
            Set<String> skip,
            String currentSignature,
            ReindexListener progress) {
        int total = documents.size();
        int succeeded = 0;
        int failed = 0;
        int consecutiveFailures = 0;
        progress.onProgress(new ReindexProgress(
                ReindexProgress.Stage.REINDEXING, total, 0, 0, 0, null, false));

        for (int index = 0; index < total; index++) {
            if (progress.isCancelled()) {
                log.info("重建任务已取消: processed={}/{}", index, total);
                progress.onProgress(cancelledProgress(total, index, succeeded, failed));
                return new RagService.RebuildResult(total, succeeded, failed, false);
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
            ArchivedDocument document = null;
            try {
                document = documentArchive.find(documentId)
                        .orElseThrow(() -> new IllegalStateException("归档文档不存在: " + documentId));
                reindexer.reindex(documentId, document.text(), document.metadata(), progress);
                try {
                    documentArchive.markIndexed(documentId, currentSignature);
                } catch (RuntimeException e) {
                    // 向量已写入：签名失败只影响下次启动是否重切，不应计为文档失败或中止任务
                    log.warn("重建后归档签名更新失败，将在下次启动重新切分: docId={}, 原因={}",
                            documentId, e.toString());
                }
                succeeded++;
                consecutiveFailures = 0;
                progress.onDocumentFinished(documentId, true);
            } catch (ReindexRevokedException e) {
                // 写权限已被撤销：立即停止，不能把后续文档算作失败；但当前文档可能已删旧片段
                // 或只写了一半，与普通失败一样复位签名，重启后由启动自愈重切
                log.warn("重建任务写权限已撤销，停止重建: docId={}", documentId);
                resetSignatureQuietly(documentId, document);
                throw e;
            } catch (Exception e) {
                failed++;
                consecutiveFailures++;
                progress.onDocumentFinished(documentId, false);
                log.warn("重建失败: docId={}, 原因={}", documentId, e.toString());
                resetSignatureQuietly(documentId, document);
                if (consecutiveFailures >= MAX_CONSECUTIVE_FAILURES) {
                    log.error("连续 {} 篇重建失败，中止本次任务", consecutiveFailures);
                    progress.onProgress(new ReindexProgress(ReindexProgress.Stage.ABORTED,
                            total, index + 1, succeeded, failed, documentId, true));
                    return new RagService.RebuildResult(total, succeeded, failed, true);
                }
            }
            progress.onProgress(new ReindexProgress(ReindexProgress.Stage.REINDEXING,
                    total, index + 1, succeeded, failed, documentId, false));
        }
        log.info("重建完成: total={}, succeeded={}, failed={}", total, succeeded, failed);
        progress.onProgress(new ReindexProgress(
                ReindexProgress.Stage.COMPLETED, total, total, succeeded, failed, null, false));
        return new RagService.RebuildResult(total, succeeded, failed, false);
    }

    private static ReindexProgress cancelledProgress(int total, int processed, int succeeded, int failed) {
        return new ReindexProgress(ReindexProgress.Stage.CANCELLED,
                total, processed, succeeded, failed, null, false);
    }

    /**
     * 重建失败后把归档签名复位为 {@code null}，让启动自动重切按原文重建。
     *
     * <p>失败路径可能已经删除了旧向量（无法枚举 point id 时的先删后写回退）或留下重复片段：
     * 若归档仍保留当前签名，启动自愈会误判文档已是最新而永久跳过。复位本身失败只告警，
     * 不能覆盖正在传播的原始重建失败。
     *
     * @param documentId 文档 id
     * @param document   已读取的归档文档；归档不可读时为 {@code null}，此时无需复位
     */
    private void resetSignatureQuietly(String documentId, ArchivedDocument document) {
        if (document == null) {
            return;
        }
        try {
            documentArchive.save(documentId, document.text(), document.metadata(), null);
        } catch (RuntimeException e) {
            log.warn("重建失败后复位归档签名失败，需手动重建: docId={}, 原因={}", documentId, e.toString());
        }
    }
}
