package com.smallrag.ragmcp.rag;

import com.smallrag.ragmcp.config.RagProperties;
import com.smallrag.ragmcp.rag.archive.ArchivedDocument;
import com.smallrag.ragmcp.rag.archive.ArchivedDocumentSummary;
import com.smallrag.ragmcp.rag.archive.DocumentArchive;
import com.smallrag.ragmcp.rag.chunking.ChunkingService;
import com.smallrag.ragmcp.rag.reindex.ReindexListener;
import com.smallrag.ragmcp.rag.reindex.ReindexProgress;
import com.smallrag.ragmcp.rag.reindex.ReindexRevokedException;
import com.smallrag.ragmcp.rag.vectorstore.FakeDocumentPointsPort;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.ai.embedding.EmbeddingModel;
import org.springframework.ai.vectorstore.VectorStore;
import org.springframework.ai.vectorstore.filter.Filter;
import tools.jackson.databind.ObjectMapper;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 全量重建循环：清空、续接跳过、逐篇重建与进度上报。
 *
 * <p>全量重建循环在接缝层锁定；门面层活动锁门控由
 * {@link RagServiceTest#manualRebuildEntriesRespectIndexActivityLock()} 覆盖（F-4-1）。
 *
 * @author zjk
 */
class RagRebuildRunnerTest {

    private static final String SIGNATURE = "sig";
    private static final String UPDATED_AT = "t1";

    private VectorStore vectorStore;
    private RagProperties properties;
    private DocumentArchive archive;
    private IndexActivityGuard guard;

    @BeforeEach
    void setUp() {
        vectorStore = mock(VectorStore.class);
        properties = new RagProperties();
        archive = mock(DocumentArchive.class);
        guard = new IndexActivityGuard();
        when(archive.isEnabled()).thenReturn(true);
    }

    private static ChunkingService chunkingService(RagProperties properties) {
        return new ChunkingService(properties, mock(EmbeddingModel.class));
    }

    private RagRebuildRunner runner(VectorStore vectorStore, RagProperties properties,
            DocumentArchive archive) {
        return runner(vectorStore, properties, archive, new FakeDocumentPointsPort());
    }

    private RagRebuildRunner runner(VectorStore vectorStore, RagProperties properties,
            DocumentArchive archive, FakeDocumentPointsPort pointsPort) {
        DocumentReindexer reindexer = new DocumentReindexer(vectorStore, chunkingService(properties),
                pointsPort, () -> "test-signature", guard);
        return new RagRebuildRunner(reindexer, archive, vectorStore, reindexer::currentSignature, guard);
    }

    private static void stubArchive(DocumentArchive archive, ArchivedDocument... documents) {
        when(archive.listSummaries()).thenReturn(Stream.of(documents)
                .map(ArchivedDocumentSummary::of)
                .toList());
        for (ArchivedDocument document : documents) {
            when(archive.find(document.documentId())).thenReturn(Optional.of(document));
        }
    }

    private static ArchivedDocument archived(String text) {
        return archived(text, Map.of(), SIGNATURE);
    }

    private static ArchivedDocument archived(String text, String source) {
        return archived(text, Map.of("source", source), SIGNATURE);
    }

    private static ArchivedDocument archived(String text, Map<String, String> metadata, String signature) {
        return new ArchivedDocument(UUID.randomUUID().toString(), text, metadata, signature, UPDATED_AT);
    }

    private static ArchivedDocumentSummary summary(String documentId) {
        return ArchivedDocumentSummary.of(new ArchivedDocument(
                documentId, "归档正文", Map.of(), null, UPDATED_AT));
    }

    private RagRebuildRunner runner() {
        return runner(vectorStore, properties, archive);
    }

    @Test
    void reindexAllRebuildsEveryArchivedDocument() {
        ArchivedDocument first = archived("第一篇文章", "a");
        ArchivedDocument second = archived("第二篇文章", "b");
        stubArchive(archive, first, second);

        RagService.RebuildResult result = runner().reindexAll();

        assertThat(result.total()).isEqualTo(2);
        assertThat(result.succeeded()).isEqualTo(2);
        assertThat(result.failed()).isZero();
        assertThat(result.aborted()).isFalse();
        verify(vectorStore, times(2)).add(anyList());
        // 逐篇锁定签名恢复：每篇文档各写一次当前签名，而不是 anyString 只证明“调了两次”
        verify(archive).markIndexed(eq(first.documentId()), eq("test-signature"));
        verify(archive).markIndexed(eq(second.documentId()), eq("test-signature"));
        // T5 复核 M3：逐篇 eq 之外再界定总调用次数——以违例参数多调一次也必须被捕获
        verify(archive, times(2)).markIndexed(anyString(), anyString());
    }

    @Test
    void rebuildReportsProgressEvents() {
        ArchivedDocument first = archived("第一篇文章", "a");
        ArchivedDocument second = archived("第二篇文章", "b");
        stubArchive(archive, first, second);
        List<ReindexProgress> events = new ArrayList<>();
        List<String> lifecycle = new ArrayList<>();
        ReindexListener listener = new ReindexListener() {
            @Override
            public void onProgress(ReindexProgress progress) {
                events.add(progress);
                lifecycle.add("stage:" + progress.stage());
            }

            @Override
            public void onCleared() {
                lifecycle.add("cleared");
            }

            @Override
            public void onDocumentFinished(String documentId, boolean success) {
                lifecycle.add((success ? "done:" : "failed:") + documentId);
            }
        };

        RagService.RebuildResult result = runner().reindexArchived(true, listener);

        assertThat(result.succeeded()).isEqualTo(2);
        assertThat(events.getFirst().stage()).isEqualTo(ReindexProgress.Stage.CLEARING);
        assertThat(events.getLast().stage()).isEqualTo(ReindexProgress.Stage.COMPLETED);
        assertThat(events.getLast().processed()).isEqualTo(2);
        assertThat(events).anyMatch(progress -> progress.stage() == ReindexProgress.Stage.REINDEXING
                && progress.total() == 2
                && first.documentId().equals(progress.currentDocumentId()));
        assertThat(events).anyMatch(progress -> progress.stage() == ReindexProgress.Stage.REINDEXING
                && progress.processed() == 2
                && progress.succeeded() == 2);
        // 续接检查点：清空完成回调必须恰好一次且发生在 CLEARING 之后；成功文档带 success=true
        assertThat(lifecycle).filteredOn(entry -> entry.equals("cleared")).hasSize(1);
        assertThat(lifecycle.indexOf("cleared"))
                .isGreaterThan(lifecycle.indexOf("stage:" + ReindexProgress.Stage.CLEARING));
        assertThat(lifecycle).contains("done:" + first.documentId(), "done:" + second.documentId());
    }

    @Test
    void rebuildReportsFailedDocumentWithSuccessFalse() {
        ArchivedDocument document = archived("第一篇文章", "a");
        stubArchive(archive, document);
        doThrow(new IllegalStateException("write failed")).when(vectorStore).add(anyList());
        List<String> finished = new ArrayList<>();
        ReindexListener listener = new ReindexListener() {
            @Override
            public void onProgress(ReindexProgress progress) {
            }

            @Override
            public void onDocumentFinished(String documentId, boolean success) {
                finished.add(documentId + "=" + success);
            }
        };

        RagService.RebuildResult result = runner().reindexArchived(false, listener);

        // 失败文档的完成回调是续接检查点的依据：被删掉时重启会把失败文档当未处理
        assertThat(result.failed()).isEqualTo(1);
        assertThat(finished).containsExactly(document.documentId() + "=false");
    }

    @Test
    void rebuildStopsWhenCancelled() {
        stubArchive(archive, archived("第一篇文章", "a"), archived("第二篇文章", "b"));
        List<ReindexProgress> events = new ArrayList<>();
        AtomicBoolean cancelled = new AtomicBoolean();
        ReindexListener listener = new ReindexListener() {
            @Override
            public void onProgress(ReindexProgress progress) {
                events.add(progress);
                if (progress.stage() == ReindexProgress.Stage.REINDEXING && progress.processed() >= 1) {
                    cancelled.set(true);
                }
            }

            @Override
            public boolean isCancelled() {
                return cancelled.get();
            }
        };

        RagService.RebuildResult result = runner().reindexArchived(false, listener);

        assertThat(result.total()).isEqualTo(2);
        assertThat(result.succeeded()).isEqualTo(1);
        assertThat(result.failed()).isZero();
        assertThat(result.aborted()).isFalse();
        assertThat(events.getLast().stage()).isEqualTo(ReindexProgress.Stage.CANCELLED);
        assertThat(events.getLast().processed()).isEqualTo(1);
        verify(vectorStore, times(1)).add(anyList());
    }

    @Test
    void rebuildStopsWritingWhenRevoked() {
        ArchivedDocument first = archived("第一篇文章", "a");
        ArchivedDocument second = archived("第二篇文章", "b");
        stubArchive(archive, first, second);
        AtomicBoolean revoked = new AtomicBoolean();
        ReindexListener listener = new ReindexListener() {
            @Override
            public void onProgress(ReindexProgress progress) {
                if (progress.stage() == ReindexProgress.Stage.REINDEXING && progress.processed() >= 1) {
                    revoked.set(true);
                }
            }

            @Override
            public boolean isWritable() {
                return !revoked.get();
            }
        };

        assertThatThrownBy(() -> runner().reindexArchived(false, listener))
                .isInstanceOf(ReindexRevokedException.class);

        // 第一篇已写入；撤销后第二篇不得再触发 add
        verify(vectorStore, times(1)).add(anyList());
        verify(vectorStore, times(1)).delete(any(Filter.Expression.class));
        // 被撤销的文档可能已删旧片段或写了一半：签名必须复位，重启后由启动自愈重切
        // F-3-7：复位统一委托归档层 resetSignatureQuietly（实现内即 save(..., null)）
        verify(archive).resetSignatureQuietly(second);
    }

    @Test
    void rebuildSkipsAlreadyCompletedDocuments() {
        ArchivedDocument first = archived("第一篇文章", "a");
        ArchivedDocument second = archived("第二篇文章", "b");
        stubArchive(archive, first, second);
        List<String> finished = new ArrayList<>();
        List<ReindexProgress> events = new ArrayList<>();
        ReindexListener listener = new ReindexListener() {
            @Override
            public void onProgress(ReindexProgress progress) {
                events.add(progress);
            }

            @Override
            public void onDocumentFinished(String documentId, boolean success) {
                finished.add(documentId + "=" + success);
            }
        };

        RagService.RebuildResult result = runner().reindexArchived(
                false, listener, Set.of(first.documentId()));

        // 跳过的文档计入成功，但不再写入、不再触发完成回调；写过的文档必须标记 success=true
        assertThat(result.succeeded()).isEqualTo(2);
        assertThat(finished).containsExactly(second.documentId() + "=true");
        assertThat(events.getLast().stage()).isEqualTo(ReindexProgress.Stage.COMPLETED);
        assertThat(events.getLast().processed()).isEqualTo(2);
        verify(vectorStore, times(1)).add(anyList());
    }

    @Test
    void clearFirstIgnoresSkipDocumentIds() {
        ArchivedDocument first = archived("第一篇文章", "a");
        ArchivedDocument second = archived("第二篇文章", "b");
        stubArchive(archive, first, second);

        // 清空后不存在已完成文档：skip 必须被忽略，否则被跳过的文档向量不会重建却计入成功
        RagService.RebuildResult result = runner().reindexArchived(true, progress -> {
        }, Set.of(first.documentId()));

        assertThat(result.succeeded()).isEqualTo(2);
        assertThat(result.failed()).isZero();
        verify(vectorStore, times(2)).add(anyList());
        verify(archive).markIndexed(eq(first.documentId()), eq("test-signature"));
        verify(archive).markIndexed(eq(second.documentId()), eq("test-signature"));
        // T5 复核 M3：同上，总调用次数一并界定
        verify(archive, times(2)).markIndexed(anyString(), anyString());
    }

    @Test
    void resumeSkipResetsConsecutiveFailures() {
        String failingFirst = UUID.randomUUID().toString();
        String skipped = UUID.randomUUID().toString();
        String failingSecond = UUID.randomUUID().toString();
        String failingThird = UUID.randomUUID().toString();
        when(archive.listSummaries()).thenReturn(List.of(
                summary(failingFirst), summary(skipped), summary(failingSecond), summary(failingThird)));
        // 所有未跳过文档都读不出归档正文 → 失败
        when(archive.find(anyString())).thenReturn(Optional.empty());
        List<ReindexProgress> events = new ArrayList<>();

        // 失败、跳过、失败、失败：跳过代表进度，必须重置连续失败计数
        RagService.RebuildResult result = runner().reindexArchived(false, events::add, Set.of(skipped));

        assertThat(result.aborted()).isFalse();
        assertThat(result.succeeded()).isEqualTo(1);
        assertThat(result.failed()).isEqualTo(3);
        assertThat(events).noneMatch(event -> event.stage() == ReindexProgress.Stage.ABORTED);
        assertThat(events.getLast().stage()).isEqualTo(ReindexProgress.Stage.COMPLETED);
    }

    @Test
    void consecutiveFailuresAbortTaskAndStopProcessingRemainingDocuments() {
        String first = UUID.randomUUID().toString();
        String second = UUID.randomUUID().toString();
        String third = UUID.randomUUID().toString();
        String untouched = UUID.randomUUID().toString();
        when(archive.listSummaries()).thenReturn(List.of(
                summary(first), summary(second), summary(third), summary(untouched)));
        when(archive.find(anyString())).thenReturn(Optional.empty());
        List<ReindexProgress> events = new ArrayList<>();

        RagService.RebuildResult result = runner().reindexArchived(false, events::add, Set.of());

        // 连续 3 篇失败触发 ABORTED：提前返回，第 4 篇不处理
        assertThat(result.aborted()).isTrue();
        assertThat(result.failed()).isEqualTo(3);
        assertThat(result.succeeded()).isZero();
        ReindexProgress last = events.getLast();
        assertThat(last.stage()).isEqualTo(ReindexProgress.Stage.ABORTED);
        assertThat(last.aborted()).isTrue();
        assertThat(last.processed()).isEqualTo(3);
        assertThat(last.currentDocumentId()).isEqualTo(third);
        // 区分度：去掉提前返回后，第 4 篇会产生自己的 REINDEXING 事件
        assertThat(events).noneMatch(event -> untouched.equals(event.currentDocumentId()));
        assertThat(events).noneMatch(event -> event.stage() == ReindexProgress.Stage.COMPLETED);
    }

    @Test
    void rebuildRefusesEmptyArchive() {
        when(archive.listSummaries()).thenReturn(List.of());

        assertThatThrownBy(() -> runner().rebuild())
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("拒绝清空");
    }

    @Test
    void nullSkipDocumentIdsIsTreatedAsEmptySet() {
        ArchivedDocument first = archived("第一篇文章", "a");
        stubArchive(archive, first);

        // 区分性：若 null 分支被删（直接 Set.copyOf），这里会 NPE
        RagService.RebuildResult result = runner().reindexArchived(false, ReindexListener.NOOP, null);

        assertThat(result.succeeded()).isEqualTo(1);
        assertThat(result.failed()).isZero();
    }

    @Test
    void nonClearReindexOnEmptyArchiveCompletesWithZeroCounts() {
        when(archive.listSummaries()).thenReturn(List.of());
        List<ReindexProgress> events = new ArrayList<>();

        // clearFirst=false 且归档为空：正常完成，而不是像 rebuild 一样拒绝
        RagService.RebuildResult result = runner().reindexArchived(false, events::add);

        assertThat(result).isEqualTo(new RagService.RebuildResult(0, 0, 0, false));
        assertThat(events.getLast().stage()).isEqualTo(ReindexProgress.Stage.COMPLETED);
    }

    @Test
    void rebuildRefusesToClearWhenArchiveIsCorrupt() {
        String readableId = UUID.randomUUID().toString();
        String corruptId = UUID.randomUUID().toString();
        ArchivedDocument readable = new ArchivedDocument(
                readableId, "可读的归档原文", Map.of(), SIGNATURE, UPDATED_AT);
        when(archive.listSummaries()).thenReturn(List.of(
                ArchivedDocumentSummary.of(readable),
                new ArchivedDocumentSummary(corruptId, Map.of(), null, UPDATED_AT, 10)));
        // F-3-6：清空预检只信任 verifyAllReadable（其内部已逐文件全读并核对索引一致性），
        // 不再逐篇 find 第二遍；不可读 id 直接由它给出
        when(archive.verifyAllReadable()).thenReturn(List.of(corruptId));

        assertThatThrownBy(() -> runner().rebuild())
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("拒绝清空")
                .hasMessageContaining(corruptId)
                .hasMessageNotContaining(readableId);
        verify(vectorStore, never()).delete(any(Filter.Expression.class));
        // 判别行：precheckClearable 的 find 循环——保留它会多读一遍每篇归档（F-3-6）
        verify(archive, never()).find(anyString());
    }

    @Test
    void rebuildRefusesToClearWhenCorruptArchiveFileIsAbsentFromIndex(@TempDir Path tempDir) throws Exception {
        RagProperties realProperties = new RagProperties();
        realProperties.setArchiveDir(tempDir.resolve("documents").toString());
        DocumentArchive realArchive = new DocumentArchive(new ObjectMapper(), realProperties);
        String readableId = UUID.randomUUID().toString();
        String corruptId = UUID.randomUUID().toString();
        realArchive.save(readableId, "可读的归档原文", Map.of(), SIGNATURE);
        realArchive.save(corruptId, "损坏前的归档原文", Map.of(), SIGNATURE);
        realArchive.flush();
        Files.writeString(tempDir.resolve("documents").resolve(corruptId + ".json"), "{corrupt");

        // 重新打开：指纹变化触发索引重建，损坏文件被静默跳过 → 摘要索引里看不到它
        DocumentArchive reopened = new DocumentArchive(new ObjectMapper(), realProperties);
        assertThat(reopened.listSummaries())
                .extracting(ArchivedDocumentSummary::documentId)
                .containsExactly(readableId);

        RagRebuildRunner runner = runner(vectorStore, realProperties, reopened);

        assertThatThrownBy(runner::rebuild)
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("拒绝清空")
                .hasMessageContaining(corruptId);
        verify(vectorStore, never()).delete(any(Filter.Expression.class));
    }

    @Test
    void rebuildCancelledDuringPrecheckDoesNotClear() {
        String firstId = UUID.randomUUID().toString();
        String secondId = UUID.randomUUID().toString();
        when(archive.listSummaries()).thenReturn(List.of(summary(firstId), summary(secondId)));
        // 注：不在此处 stub archive.find —— 取消发生在预检循环的 find() 之前（F-4-7 死 stub）
        List<ReindexProgress> events = new ArrayList<>();
        AtomicInteger calls = new AtomicInteger();
        ReindexListener listener = new ReindexListener() {
            @Override
            public void onProgress(ReindexProgress progress) {
                events.add(progress);
            }

            @Override
            public boolean isCancelled() {
                // 第一次是入口检查，第二次进入清空前预检循环：必须能中止
                return calls.incrementAndGet() > 1;
            }
        };

        RagService.RebuildResult result = runner().reindexArchived(true, listener);

        assertThat(result.succeeded()).isZero();
        assertThat(events.getLast().stage()).isEqualTo(ReindexProgress.Stage.CANCELLED);
        verify(vectorStore, never()).delete(any(Filter.Expression.class));
    }

    @Test
    void reindexRetryRespectsRevokedWriteFence() {
        String docId = UUID.randomUUID().toString();
        stubArchive(archive, new ArchivedDocument(
                docId, "重切正文内容，足够形成分块。", Map.of(), null, "2026-12-11T00:00:00Z"));
        FakeDocumentPointsPort pointsPort = new FakeDocumentPointsPort();
        pointsPort.findPointIdsResult = Optional.of(Set.of());
        doThrow(new IllegalStateException("transient write failure"))
                .when(vectorStore).add(anyList());
        ReindexListener listener = mock(ReindexListener.class);
        when(listener.isWritable()).thenReturn(true, false);

        RagRebuildRunner runner = runner(vectorStore, properties, archive, pointsPort);

        // 首次写入前栅栏放行、失败后看门狗撤销：重试必须撞栅栏，不得发出第二次写入
        assertThatThrownBy(() -> runner.reindexArchived(false, listener))
                .isInstanceOf(ReindexRevokedException.class);
        verify(vectorStore, times(1)).add(anyList());
    }

    @Test
    void rebuildFailsInsteadOfReportingCompletedWhenArchiveDisappearsAfterClear() {
        ArchivedDocument document = archived("归档正文");
        AtomicBoolean cleared = new AtomicBoolean();
        // 预检时归档非空且可读；清空向量库之后归档才“消失”
        when(archive.listSummaries()).thenAnswer(invocation ->
                cleared.get() ? List.of() : List.of(ArchivedDocumentSummary.of(document)));
        when(archive.find(document.documentId())).thenReturn(Optional.of(document));
        doAnswer(invocation -> {
            cleared.set(true);
            return null;
        }).when(vectorStore).delete(any(Filter.Expression.class));

        // 向量已清空而归档又读不到：必须报错而不是 COMPLETED（否则任务显示成功但知识库为空）
        assertThatThrownBy(() -> runner().reindexArchived(true, progress -> {
        }))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("归档");
    }

    @Test
    void failedDocumentResetsArchiveSignatureForStartupSelfHeal() {
        ArchivedDocument document = archived("归档正文", Map.of("source", "a"), "test-signature");
        stubArchive(archive, document);
        doThrow(new IllegalStateException("write failed")).when(vectorStore).add(anyList());

        RagService.RebuildResult result = runner().reindexArchived(false, progress -> {
        });

        assertThat(result.failed()).isEqualTo(1);
        // 回退路径可能已删掉旧向量：签名必须复位为 null，启动自愈才会按原文重切
        verify(archive).resetSignatureQuietly(document);
        verify(archive, never()).markIndexed(anyString(), anyString());
    }

    @Test
    void signatureResetFailureDoesNotMaskRebuildFailure() {
        ArchivedDocument document = archived("归档正文", Map.of(), "test-signature");
        stubArchive(archive, document);
        doThrow(new IllegalStateException("write failed")).when(vectorStore).add(anyList());
        // F-3-7 后契约在归档层：resetSignatureQuietly 内部吞掉 save 失败只告警（真实实现
        // 由 DocumentArchiveTest 锁定）；mock 只记录调用、不应让 quietly 方法抛出新异常

        // 复位签名自身失败只告警：原始重建失败必须照常计数并继续
        RagService.RebuildResult result = runner().reindexArchived(false, progress -> {
        });

        assertThat(result.failed()).isEqualTo(1);
        assertThat(result.aborted()).isFalse();
    }

    @Test
    void markIndexedFailureDoesNotCountDocumentAsFailed() {
        ArchivedDocument document = archived("归档正文");
        stubArchive(archive, document);
        doThrow(new IllegalStateException("archive read-only"))
                .when(archive).markIndexed(anyString(), anyString());

        RagService.RebuildResult result = runner().reindexArchived(false, progress -> {
        });

        // 向量已成功写入：归档签名失败只应告警（启动自愈会重切），不能计为文档失败
        assertThat(result.succeeded()).isEqualTo(1);
        assertThat(result.failed()).isZero();
        assertThat(result.aborted()).isFalse();
        verify(vectorStore).add(anyList());
    }

    @Test
    void rebuildDoesNotClearVectorsWhenSignatureInvalidationFails() {
        stubArchive(archive, archived("归档正文"));
        doThrow(new IllegalStateException("archive read-only"))
                .when(archive).invalidateAllSignatures();

        // 失效失败必须中止：先清空再失效会留下“向量已没、签名仍是最新”的永久缺失
        assertThatThrownBy(() -> runner().rebuild())
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("archive read-only");
        verify(vectorStore, never()).delete(any(Filter.Expression.class));
    }

    @Test
    void rebuildDoesNotClearVectorsWhenWriteGateRevokedDuringInvalidation() {
        stubArchive(archive, archived("归档正文"));
        AtomicBoolean revoked = new AtomicBoolean();
        doAnswer(invocation -> {
            revoked.set(true);
            return 1;
        }).when(archive).invalidateAllSignatures();
        ReindexListener listener = new ReindexListener() {
            @Override
            public void onProgress(ReindexProgress progress) {
            }

            @Override
            public boolean isWritable() {
                return !revoked.get();
            }
        };

        // 失效期间看门狗撤销写权限：必须在清空前复检并中止；签名已失效，启动自愈会重切
        assertThatThrownBy(() -> runner().reindexArchived(true, listener))
                .isInstanceOf(ReindexRevokedException.class);
        verify(vectorStore, never()).delete(any(Filter.Expression.class));
    }

    @Test
    void rebuildDoesNotClearVectorsWhenCancelledDuringInvalidation() {
        stubArchive(archive, archived("归档正文"));
        AtomicBoolean cancelled = new AtomicBoolean();
        doAnswer(invocation -> {
            cancelled.set(true);
            return 1;
        }).when(archive).invalidateAllSignatures();
        List<ReindexProgress> events = new ArrayList<>();
        ReindexListener listener = new ReindexListener() {
            @Override
            public void onProgress(ReindexProgress progress) {
                events.add(progress);
            }

            @Override
            public boolean isCancelled() {
                return cancelled.get();
            }
        };

        RagService.RebuildResult result = runner().reindexArchived(true, listener);

        // 失效期间取消：必须在清空前复检并返回取消结果；签名已失效，启动自愈会重切
        assertThat(result.succeeded()).isZero();
        assertThat(events.getLast().stage()).isEqualTo(ReindexProgress.Stage.CANCELLED);
        verify(vectorStore, never()).delete(any(Filter.Expression.class));
    }

    @Test
    void rebuildInvalidatesSignaturesBeforeClearingVectors(@TempDir Path tempDir) {
        String firstId = "55555555-5555-4555-8555-555555555555";
        String secondId = "66666666-6666-4666-8666-666666666666";
        DocumentArchive realArchive = realArchive(tempDir);
        realArchive.save(firstId, "第一篇文章", Map.of(), SIGNATURE);
        realArchive.save(secondId, "第二篇文章", Map.of(), SIGNATURE);
        List<String> signaturesAtClear = new ArrayList<>();
        AtomicBoolean firstDelete = new AtomicBoolean();
        doAnswer(invocation -> {
            // 清空是本次重建的第一次 vectorStore.delete；后续逐篇重删旧片段也会调用它
            if (firstDelete.compareAndSet(false, true)) {
                signaturesAtClear.addAll(realArchive.listAll().stream()
                        .map(ArchivedDocument::chunkSignature)
                        .toList());
            }
            return null;
        }).when(vectorStore).delete(any(Filter.Expression.class));

        RagService.RebuildResult result = runner(vectorStore, properties, realArchive)
                .reindexArchived(true, progress -> {
                });

        // 清空的瞬间签名必须已全部失效：此后任意崩溃点，启动自愈都会重切而不是永久跳过
        assertThat(result.succeeded()).isEqualTo(2);
        assertThat(signaturesAtClear).hasSize(2).allSatisfy(signature -> assertThat(signature).isNull());
        // 重建成功后两篇签名都已恢复为当前签名，不再停留在失效状态
        assertThat(realArchive.find(firstId).orElseThrow().chunkSignature()).isEqualTo("test-signature");
        assertThat(realArchive.find(secondId).orElseThrow().chunkSignature()).isEqualTo("test-signature");
    }

    @Test
    void rebuildRejectsDisabledArchive() {
        when(archive.isEnabled()).thenReturn(false);

        assertThatThrownBy(() -> runner().reindexArchived(false, null))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("归档不可用");
    }

    @Test
    void reindexArchivedIsRejectedWhenAnotherThreadHoldsActivityLock() throws Exception {
        // 注：拒绝发生在获取租约处、从不读取归档，故不 stub listSummaries（F-4-7 死 stub）
        IndexActivityGuard.Lease lease = guard.tryAcquire(IndexActivityGuard.SOURCES).orElseThrow();
        AtomicReference<Throwable> failure = new AtomicReference<>();
        try {
            Thread other = new Thread(() -> {
                try {
                    runner().reindexArchived(false, null);
                } catch (Throwable e) {
                    failure.set(e);
                }
            }, "direct-reindex-archived");
            other.start();
            other.join(5_000);
            assertThat(other.isAlive()).as("线程未在超时内退出").isFalse();
        } finally {
            guard.release(lease);
        }

        // 直接调用内部重建循环也不得绕过索引活动锁
        assertThat(failure.get())
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("索引活动进行中");
    }

    @Test
    void reindexArchivedReusesLeaseHeldByCurrentThread() {
        stubArchive(archive, archived("归档正文"));
        IndexActivityGuard.Lease outer = guard.acquireServiceWrite("outer");
        try {
            RagService.RebuildResult result = runner().reindexArchived(false, null);

            assertThat(result.succeeded()).isEqualTo(1);
            // 嵌套写入不得替换或释放外层租约
            assertThat(guard.owner()).contains("service-write:outer");
            assertThat(guard.isHeldByCurrentThread()).isTrue();
        } finally {
            guard.releaseServiceWrite(outer);
        }
    }

    @Test
    void nullListenerIsTreatedAsNoop() {
        stubArchive(archive, archived("归档正文"));

        RagService.RebuildResult result = runner().reindexArchived(false, null);

        assertThat(result.succeeded()).isEqualTo(1);
        assertThat(result.failed()).isZero();
    }

    @Test
    void cancelledRebuildLeavesUnprocessedSignaturesInvalidForStartupSelfHeal(@TempDir Path tempDir) {
        String processedId = "11111111-1111-4111-8111-111111111111";
        String unprocessedId = "22222222-2222-4222-8222-222222222222";
        DocumentArchive realArchive = realArchive(tempDir);
        realArchive.save(processedId, "第一篇文章", Map.of("source", "a"), SIGNATURE);
        realArchive.save(unprocessedId, "第二篇文章", Map.of("source", "b"), SIGNATURE);
        AtomicBoolean cancelled = new AtomicBoolean();
        ReindexListener listener = new ReindexListener() {
            @Override
            public void onProgress(ReindexProgress progress) {
                if (progress.stage() == ReindexProgress.Stage.REINDEXING && progress.processed() >= 1) {
                    cancelled.set(true);
                }
            }

            @Override
            public boolean isCancelled() {
                return cancelled.get();
            }
        };

        RagService.RebuildResult result = runner(vectorStore, properties, realArchive)
                .reindexArchived(true, listener);

        assertThat(result.succeeded()).isEqualTo(1);
        // 已处理文档：签名写回当前值
        assertThat(realArchive.find(processedId).orElseThrow().chunkSignature())
                .isEqualTo("test-signature");
        // 清空后未处理的文档必须保持“待重切”：旧签名会让启动自愈误判已最新而永久跳过
        assertThat(realArchive.find(unprocessedId).orElseThrow().chunkSignature()).isNull();
    }

    @Test
    void successfulRebuildRestoresCurrentSignaturesForAllDocuments(@TempDir Path tempDir) {
        String firstId = "33333333-3333-4333-8333-333333333333";
        String secondId = "44444444-4444-4444-8444-444444444444";
        DocumentArchive realArchive = realArchive(tempDir);
        realArchive.save(firstId, "第一篇文章", Map.of(), SIGNATURE);
        realArchive.save(secondId, "第二篇文章", Map.of(), SIGNATURE);

        RagService.RebuildResult result = runner(vectorStore, properties, realArchive)
                .reindexArchived(true, progress -> {
                });

        assertThat(result.succeeded()).isEqualTo(2);
        // hasSize 前置：allSatisfy 在空集合上真空通过，空库回归须先被大小断言拦下（F-4-6）
        assertThat(realArchive.listAll()).hasSize(2)
                .allSatisfy(document -> assertThat(document.chunkSignature()).isEqualTo("test-signature"));
    }

    private DocumentArchive realArchive(Path tempDir) {
        RagProperties realProperties = new RagProperties();
        realProperties.setArchiveDir(tempDir.resolve("documents").toString());
        return new DocumentArchive(new ObjectMapper(), realProperties);
    }
}
