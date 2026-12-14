package com.smallrag.ragmcp.rag.reindex;

import com.smallrag.ragmcp.rag.vectorstore.IndexNamespaces;
import com.smallrag.ragmcp.rag.IndexActivityGuard;
import com.smallrag.ragmcp.rag.RagService;

import com.smallrag.ragmcp.config.QdrantProperties;
import com.smallrag.ragmcp.rag.archive.ArchivedDocument;
import com.smallrag.ragmcp.rag.archive.ArchivedDocumentSummary;
import com.smallrag.ragmcp.rag.archive.DocumentArchive;
import com.smallrag.ragmcp.rag.chunking.ChunkingSignature;
import com.smallrag.ragmcp.config.RagProperties;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;

import java.util.List;
import java.util.Optional;

/**
 * 启动时检测切分配置变化，并自动重切已归档的原始文档。
 *
 * <p>Qdrant 里只有分块，没有原文，无法从旧分块反推出可靠原文；因此自动重切
 * 依赖 {@link DocumentArchive}。归档不可用或单篇重切失败时只告警，
 * 保留旧向量并让下次启动继续重试，不阻断应用启动。
 *
 * @author zjk
 */
@Component
@RequiredArgsConstructor
@Slf4j
@Order(Ordered.LOWEST_PRECEDENCE)
public class ChunkingReindexRunner implements ApplicationRunner {

    private static final int MAX_CONSECUTIVE_FAILURES = 3;

    private final DocumentArchive documentArchive;
    private final RagService ragService;
    private final RagProperties properties;
    private final QdrantProperties qdrantProperties;
    private final IndexActivityGuard activity;
    private final ReindexTaskService reindexTaskService;

    /** 预检结果：当前切分签名与归档文档摘要。 */
    private record Precheck(String signature, List<ArchivedDocumentSummary> documents) {
    }

    @Override
    public void run(ApplicationArguments args) {
        if (!properties.getChunking().isAutoRechunk()) {
            log.info("自动重切已关闭（rag.chunking.auto-rechunk=false）");
            return;
        }
        if (reindexTaskService.hasRecoveredTask()) {
            log.warn("存在重启时中断、待续接的重建任务，跳过启动自动重切以避免重复写入");
            return;
        }
        if (!documentArchive.isEnabled()) {
            log.warn("原始文档归档不可用，跳过自动重切");
            return;
        }

        Precheck precheck = precheck();
        if (precheck == null) {
            return;
        }
        List<ArchivedDocumentSummary> pending = outdatedDocuments(precheck.documents(), precheck.signature());
        if (pending.isEmpty()) {
            log.debug("切分配置未变化，无需自动重切（已归档 {} 篇）", precheck.documents().size());
            return;
        }

        String label = IndexActivityGuard.reindex("startup-rechunk");
        Optional<IndexActivityGuard.Lease> lease = activity.tryAcquire(label);
        if (lease.isEmpty()) {
            log.warn("其他索引活动正在运行，跳过启动自动重切: owner={}",
                    activity.owner().orElse("unknown"));
            return;
        }
        try {
            // 预检与取锁之间归档可能被目录同步/其他 runner 改变：锁内重新列表，
            // 避免漏切新增文档、把已删除文档误计为失败
            List<ArchivedDocumentSummary> current = reloadUnderLease();
            if (current == null) {
                return;
            }
            pending = outdatedDocuments(current, precheck.signature());
            if (pending.isEmpty()) {
                log.debug("取锁后切分配置已无待处理文档（已归档 {} 篇）", current.size());
                return;
            }
            log.info("检测到切分配置变化，开始自动重切: {} 篇（当前策略 {}）",
                    pending.size(), properties.getChunking().getStrategy());
            reindexPending(label, pending, precheck.signature());
        } finally {
            activity.release(lease.get());
        }
    }

    /**
     * 计算签名并读取归档摘要；任一失败只告警（下次启动重试），不阻断启动。
     *
     * @return 预检结果；失败时为 null
     */
    private Precheck precheck() {
        try {
            String signature = ChunkingSignature.of(properties,
                    IndexNamespaces.of(properties, qdrantProperties));
            return new Precheck(signature, documentArchive.listSummaries());
        } catch (Exception e) {
            // 预检（签名计算 / 归档索引）失败同样不能阻断启动：留给下次启动重试
            log.warn("启动自动重切预检失败，跳过本次，不阻断启动: {}", e.toString());
            return null;
        }
    }

    /**
     * 持锁后重新读取归档摘要：预检之后归档可能已变化。
     *
     * @return 最新摘要；读取失败时为 null
     */
    private List<ArchivedDocumentSummary> reloadUnderLease() {
        try {
            return documentArchive.listSummaries();
        } catch (Exception e) {
            log.warn("取锁后读取归档索引失败，跳过本次自动重切: {}", e.toString());
            return null;
        }
    }

    /**
     * 逐篇重切待处理文档；连续失败达到上限时停止本轮。
     *
     * @param label     活动锁标签，用于每篇开始前确认锁仍被本线程持有
     * @param pending   待重切文档
     * @param signature 当前切分签名，成功后写回归档摘要
     */
    private void reindexPending(String label, List<ArchivedDocumentSummary> pending, String signature) {
        int succeeded = 0;
        int failed = 0;
        int consecutiveFailures = 0;
        for (ArchivedDocumentSummary summary : pending) {
            if (Thread.currentThread().isInterrupted()) {
                log.warn("启动自动重切被中断，剩余文档留到下次启动");
                break;
            }
            if (!activity.isHeldBy(label)) {
                log.error("索引活动锁已丢失，停止启动自动重切，剩余文档留到下次启动");
                break;
            }
            try {
                Optional<ArchivedDocument> found = documentArchive.find(summary.documentId());
                if (found.isEmpty()) {
                    // 预检后文档被删除：跳过而不是计为失败，避免连续失败提前终止整轮
                    log.debug("归档文档已删除，跳过自动重切: docId={}", summary.documentId());
                    continue;
                }
                ArchivedDocument document = found.get();
                ragService.reindex(document.documentId(), document.text(), document.metadata());
                documentArchive.markIndexed(document.documentId(), signature);
                succeeded++;
                consecutiveFailures = 0;
            } catch (Exception e) {
                failed++;
                consecutiveFailures++;
                log.warn("自动重切失败，将在下次启动重试: docId={}, 原因={}",
                        summary.documentId(), e.toString());
                if (consecutiveFailures >= MAX_CONSECUTIVE_FAILURES) {
                    log.error("连续 {} 篇重切失败，停止本次自动重切（可能是 Qdrant 或 Embedding 服务不可用）",
                            consecutiveFailures);
                    break;
                }
            }
        }
        log.info("自动重切完成: 成功={}, 失败={}", succeeded, failed);
    }

    private static List<ArchivedDocumentSummary> outdatedDocuments(
            List<ArchivedDocumentSummary> documents, String signature) {
        return documents.stream()
                .filter(document -> !signature.equals(document.chunkSignature()))
                .toList();
    }
}
