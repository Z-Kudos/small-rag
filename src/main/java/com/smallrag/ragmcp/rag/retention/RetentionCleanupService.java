package com.smallrag.ragmcp.rag.retention;

import com.smallrag.ragmcp.config.RagProperties;
import com.smallrag.ragmcp.rag.Exceptions;
import com.smallrag.ragmcp.rag.IndexActivityGuard;
import com.smallrag.ragmcp.rag.RagService;
import com.smallrag.ragmcp.rag.archive.ArchivedDocumentSummary;
import com.smallrag.ragmcp.rag.archive.DocumentArchive;
import com.smallrag.ragmcp.rag.sources.SourceSyncService;
import jakarta.annotation.PreDestroy;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.ai.vectorstore.VectorStore;
import org.springframework.ai.vectorstore.filter.FilterExpressionBuilder;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Service;

import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

/**
 * 向量数据有效期（TTL）清理。
 *
 * <p>按归档摘要的 {@code updatedAt}（与写入向量的 {@code ingested_at} 同步刷新）
 * 判定是否过期，到期后删除向量片段与（可选）原文归档，并清理目录导入的墓碑状态。
 * 清理与重建 / 目录导入共用 {@link IndexActivityGuard} 串行化，避免并发写冲突。
 *
 * <p>{@code deleteArchive=true} 时走 {@link RagService#delete(String)} 的崩溃安全删除
 * （预复位切分签名 → 删向量 → 删归档）：预复位成功后失败时签名已为 null，启动自愈可按原文重新入库；
 * 预复位本身失败时原文与向量原样保留（未删向量、签名未复位），可直接重试。
 * 删除前要求归档可见（{@link DocumentArchive#find(String)} 非空）：归档卷运行中消失时计失败，
 * 不删向量、不写墓碑，卷恢复后可重试。
 * 回执 {@code FAILED} 计为失败且不清理目录导入状态。{@code false} 时只删向量并写
 * {@link #VECTORS_DELETED_MARKER} 标记、归档原样保留：签名保持不变（启动自愈不会复活已过期向量），
 * 标记仅在归档 {@code updatedAt} 未被重新入库/重切刷新前跳过重复计数（防饿死），刷新后失效。
 *
 * <p>定时清理默认关闭；MCP 手动入口 {@code rag_cleanup_expired} 始终可用。
 *
 * @author zjk
 */
@Service
@RequiredArgsConstructor
@Slf4j
public class RetentionCleanupService {

    /**
     * 向量已删除但归档保留时写入归档的标记：归档 {@code updatedAt} 未刷新前不再重复计数，
     * 避免过期文档每轮都占用清理额度（防饿死）。只属于归档，不进入向量 payload。
     */
    public static final String VECTORS_DELETED_MARKER =
            RagService.RETENTION_MARKER_PREFIX + "vectors_deleted_at";

    private final RagProperties properties;
    private final VectorStore vectorStore;
    private final DocumentArchive documentArchive;
    private final RagService ragService;
    private final SourceSyncService sourceSyncService;
    private final IndexActivityGuard activity;

    private final ScheduledExecutorService scheduler = Executors.newSingleThreadScheduledExecutor(r -> {
        Thread thread = new Thread(r, "rag-retention");
        thread.setDaemon(true);
        return thread;
    });

    private final AtomicReference<CleanupReport> lastReport = new AtomicReference<>();

    /**
     * 清理结果。
     *
     * @param cutoff   使用的过期阈值（now - ttl）
     * @param scanned  扫描的归档文档数
     * @param expired  已处理的命中数（达到单轮上限提前截断后不再继续计数）
     * @param deleted  实际删除的文档数（dryRun 时为 0）
     * @param failed   删除失败的文档数
     * @param dryRun   是否为预演
     * @param skipped  是否因活动锁被占用而跳过
     * @param message  附加说明
     */
    public record CleanupReport(Instant cutoff, int scanned, int expired, int deleted, int failed,
            boolean dryRun, boolean skipped, String message) {
    }

    @EventListener(ApplicationReadyEvent.class)
    @Order(110)
    public void onApplicationReady() {
        RagProperties.Retention retention = properties.getRetention();
        if (!retention.isEnabled() || retention.getTtlSeconds() <= 0) {
            return;
        }
        long delay = Math.max(0, retention.getStartupDelaySeconds());
        long interval = retention.getScanIntervalSeconds();
        log.info("向量数据有效期清理已启用: ttl={}s, 首次延迟={}s, 间隔={}s, deleteArchive={}",
                retention.getTtlSeconds(), delay, interval, retention.isDeleteArchive());
        scheduler.schedule(() -> safeRun(null), delay, TimeUnit.SECONDS);
        if (interval > 0) {
            scheduler.scheduleWithFixedDelay(() -> safeRun(null), delay + interval, interval, TimeUnit.SECONDS);
        }
    }

    @PreDestroy
    public void shutdown() {
        scheduler.shutdownNow();
    }

    private void safeRun(Long ttlOverride) {
        CleanupReport before = lastReport.get();
        try {
            CleanupReport report = cleanup(false, ttlOverride);
            if (report.expired() > 0 || report.failed() > 0 || report.skipped()) {
                log.info("定时清理完成: {}", report);
            }
        } catch (Exception e) {
            // cleanup 已在异常路径写入带 cutoff/dryRun 的失败报告；只在它没写报告时兜底，
            // 避免用信息更少的报告覆盖详细失败信息
            if (lastReport.get() == before) {
                // message 经 rag_retention_status 的 lastReport 出界，写入点即脱敏（I-1）
                lastReport.set(new CleanupReport(null, 0, 0, 0, 0, false, false,
                        "清理失败: " + Exceptions.redactSecrets(e.getMessage())));
            }
            log.warn("定时清理异常: {}", e.toString());
        }
    }

    /**
     * 执行一次 TTL 清理（定时与手动入口共用）。
     *
     * @param dryRun       true 时只统计不删除
     * @param ttlOverride  非空且为正数时覆盖配置的 TTL（秒）
     * @return 清理统计
     */
    public CleanupReport cleanup(boolean dryRun, Long ttlOverride) {
        RagProperties.Retention retention = properties.getRetention();
        long ttlSeconds = ttlOverride != null && ttlOverride > 0 ? ttlOverride : retention.getTtlSeconds();
        if (ttlSeconds <= 0) {
            CleanupReport report = new CleanupReport(null, 0, 0, 0, 0, dryRun, false, "TTL 未启用或 <= 0，未执行清理");
            recordReport(report);
            return report;
        }

        Instant cutoff = Instant.now().minusSeconds(ttlSeconds);
        // 预演只读取归档快照、不做任何写入：不申请独占租约，避免阻塞真实写入，
        // 也避免在重建进行时只能返回 skipped 而无法回答“现在会清理哪些文档”
        Optional<IndexActivityGuard.Lease> lease = dryRun
                ? Optional.empty()
                : activity.tryAcquire(IndexActivityGuard.RETENTION);
        if (!dryRun && lease.isEmpty()) {
            CleanupReport report = new CleanupReport(cutoff, 0, 0, 0, 0, dryRun, true,
                    "索引活动锁被占用（重建或目录导入进行中），跳过本轮清理");
            recordReport(report);
            return report;
        }

        try {
            List<ArchivedDocumentSummary> summaries = documentArchive.listSummaries();
            int scanned = summaries.size();
            int expired = 0;
            int deleted = 0;
            int failed = 0;
            int limit = retention.getMaxDocumentsPerRun();
            // 额度按“已成功删除”计（dryRun 按命中计）：一篇永久失败的文档不得独占整轮额度
            int budget = 0;

            for (ArchivedDocumentSummary summary : summaries) {
                if (budget >= limit && limit > 0) {
                    break;
                }
                if (!isExpired(summary, cutoff, retention.isDeleteArchive())) {
                    continue;
                }
                expired++;
                if (dryRun) {
                    budget++;
                    continue;
                }
                try {
                    if (retention.isDeleteArchive()) {
                        // 归档卷运行中消失时摘要仍在、find 为空：RagService.delete 会把缺失文件
                        // 当已删并返回 NOT_FOUND，TTL 却计 deleted 并写墓碑。原文不可见时不得删除
                        // 向量，保留后可在卷恢复后重试（与重建的 fail-closed 预检同向）。
                        if (documentArchive.find(summary.documentId()).isEmpty()) {
                            failed++;
                            log.warn("清理过期文档失败（归档不可见，未删除向量）: docId={}",
                                    summary.documentId());
                            continue;
                        }
                        // 同线程已持 RETENTION 租约：RagService.delete 的服务写门控
                        // 会嵌套复用租约，不会自锁；其崩溃安全顺序保证失败后可自愈。
                        RagService.DeleteResult result = ragService.delete(summary.documentId());
                        if (result.archiveStatus() == RagService.ArchiveStatus.FAILED) {
                            failed++;
                            log.warn("清理过期文档失败（归档保留）: docId={}",
                                    summary.documentId());
                            continue;
                        }
                        if (!sourceSyncService.removeFromState(summary.documentId())) {
                            // F-10-8：删除已成功，但墓碑写失败时源文件不变可能被重新导入一次
                            log.warn("清理过期文档后记录目录导入墓碑失败，源文件不变时可能重新导入: docId={}",
                                    summary.documentId());
                        }
                    } else {
                        vectorStore.delete(new FilterExpressionBuilder()
                                .eq("doc_id", summary.documentId())
                                .build());
                        // 向量已删、归档保留：打标记，归档 updatedAt 刷新前不再重复计数
                        if (!documentArchive.markMetadata(summary.documentId(),
                                VECTORS_DELETED_MARKER, Instant.now().toString())) {
                            // 归档禁用或归档文件缺失：标记写不进去，下一轮可能重复计数；
                            // 但向量确实已删除，仍计 deleted
                            log.warn("向量已删除但归档标记写入失败，下一轮可能重复计数: docId={}",
                                    summary.documentId());
                        }
                    }
                    deleted++;
                    budget++;
                } catch (Exception e) {
                    failed++;
                    log.warn("清理过期文档失败: docId={}, 原因={}", summary.documentId(), e.toString());
                }
            }

            CleanupReport report = new CleanupReport(cutoff, scanned, expired, deleted, failed, dryRun, false,
                    dryRun ? "预演完成，未实际删除" : "清理完成");
            recordReport(report);
            return report;
        } catch (RuntimeException e) {
            // 异常也要更新 lastReport：否则 rag_retention_status 一直显示上一轮成功报告
            recordReport(new CleanupReport(cutoff, 0, 0, 0, 0, dryRun, false,
                    "清理失败: " + Exceptions.redactSecrets(e.getMessage())));
            throw e;
        } finally {
            lease.ifPresent(activity::release);
        }
    }

    /**
     * 返回当前 TTL 配置与最近一次清理结果（供 MCP 查询）。
     */
    public Map<String, Object> status() {
        RagProperties.Retention retention = properties.getRetention();
        Map<String, Object> status = new LinkedHashMap<>();
        status.put("enabled", retention.isEnabled());
        status.put("ttlSeconds", retention.getTtlSeconds());
        status.put("startupDelaySeconds", retention.getStartupDelaySeconds());
        status.put("scanIntervalSeconds", retention.getScanIntervalSeconds());
        status.put("deleteArchive", retention.isDeleteArchive());
        status.put("maxDocumentsPerRun", retention.getMaxDocumentsPerRun());
        status.put("lastRun", lastReport.get());
        return status;
    }

    /**
     * 记录最近一次报告：预演不得覆盖真实清理结果。
     *
     * <p>预演不持有活动锁，可与真实清理并发；若允许它覆盖，
     * {@code rag_retention_status.lastRun} 会显示 {@code dryRun=true} 的报告，
     * 真实删除统计丢失。真实清理（含失败）总是覆盖。
     */
    private void recordReport(CleanupReport report) {
        // 原子比较并更新：预演与真实清理并发时，预演绝不能覆盖已存在的真实结果
        lastReport.updateAndGet(current ->
                report.dryRun() && current != null && !current.dryRun() ? current : report);
    }

    private static boolean isExpired(ArchivedDocumentSummary summary, Instant cutoff, boolean deleteArchive) {
        if (summary.updatedAt() == null || summary.updatedAt().isBlank()) {
            return false;
        }
        Instant updatedAt;
        try {
            updatedAt = Instant.parse(summary.updatedAt());
        } catch (Exception e) {
            log.debug("归档 updatedAt 无法解析，跳过 TTL 判定: docId={}, updatedAt={}",
                    summary.documentId(), summary.updatedAt());
            return false;
        }
        if (!deleteArchive) {
            Instant vectorsDeletedAt = parseMarker(summary.metadata());
            if (vectorsDeletedAt != null && !updatedAt.isAfter(vectorsDeletedAt)) {
                // 向量已删且归档未再刷新（重新入库 / 重切会更新 updatedAt）：
                // 跳过，防止饿死其他过期文档；deleteArchive=true 时忽略标记，保证归档最终被删除
                return false;
            }
        }
        return updatedAt.isBefore(cutoff);
    }

    /**
     * 解析“向量已删除”标记；缺失或无法解析时视为不存在。
     */
    private static Instant parseMarker(Map<String, String> metadata) {
        if (metadata == null) {
            return null;
        }
        String value = metadata.get(VECTORS_DELETED_MARKER);
        if (value == null || value.isBlank()) {
            return null;
        }
        try {
            return Instant.parse(value);
        } catch (Exception e) {
            log.debug("归档 TTL 标记无法解析，按不存在处理: value={} ({})", value, e.toString());
            return null;
        }
    }
}
