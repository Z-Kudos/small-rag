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

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 全量重建循环：清空、续接跳过、逐篇重建与进度上报。
 *
 * <p>重建用例从 {@link RagServiceTest} 迁移，断言不变。
 *
 * @author zjk
 */
class RagRebuildRunnerTest {

    private static ChunkingService chunkingService(RagProperties properties) {
        return new ChunkingService(properties, mock(EmbeddingModel.class));
    }

    private static RagRebuildRunner runner(VectorStore vectorStore, RagProperties properties,
            DocumentArchive archive) {
        return runner(vectorStore, properties, archive, new FakeDocumentPointsPort());
    }

    private static RagRebuildRunner runner(VectorStore vectorStore, RagProperties properties,
            DocumentArchive archive, FakeDocumentPointsPort pointsPort) {
        DocumentReindexer reindexer = new DocumentReindexer(vectorStore, chunkingService(properties),
                pointsPort, () -> "test-signature");
        return new RagRebuildRunner(reindexer, archive, vectorStore, reindexer::currentSignature);
    }

    private static void stubArchive(DocumentArchive archive, ArchivedDocument... documents) {
        when(archive.listSummaries()).thenReturn(List.of(documents).stream()
                .map(ArchivedDocumentSummary::of)
                .toList());
        for (ArchivedDocument document : documents) {
            when(archive.find(document.documentId())).thenReturn(Optional.of(document));
        }
    }

    @Test
    void reindexAllRebuildsEveryArchivedDocument() {
        VectorStore vectorStore = mock(VectorStore.class);
        RagProperties properties = new RagProperties();
        DocumentArchive archive = mock(DocumentArchive.class);
        when(archive.isEnabled()).thenReturn(true);

        ArchivedDocument first = new ArchivedDocument(
                UUID.randomUUID().toString(), "第一篇文章", Map.of("source", "a"), "sig", "t1");
        ArchivedDocument second = new ArchivedDocument(
                UUID.randomUUID().toString(), "第二篇文章", Map.of("source", "b"), "sig", "t2");
        stubArchive(archive, first, second);

        RagRebuildRunner runner = runner(vectorStore, properties, archive);

        RagService.RebuildResult result = runner.reindexAll();

        assertThat(result.total()).isEqualTo(2);
        assertThat(result.succeeded()).isEqualTo(2);
        assertThat(result.failed()).isZero();
        assertThat(result.aborted()).isFalse();
        verify(vectorStore, times(2)).add(anyList());
        verify(archive, times(2)).markIndexed(anyString(), anyString());
    }

    @Test
    void rebuildReportsProgressEvents() {
        VectorStore vectorStore = mock(VectorStore.class);
        RagProperties properties = new RagProperties();
        DocumentArchive archive = mock(DocumentArchive.class);
        when(archive.isEnabled()).thenReturn(true);

        ArchivedDocument first = new ArchivedDocument(
                UUID.randomUUID().toString(), "第一篇文章", Map.of("source", "a"), "sig", "t1");
        ArchivedDocument second = new ArchivedDocument(
                UUID.randomUUID().toString(), "第二篇文章", Map.of("source", "b"), "sig", "t2");
        stubArchive(archive, first, second);

        RagRebuildRunner runner = runner(vectorStore, properties, archive);
        List<ReindexProgress> events = new ArrayList<>();

        RagService.RebuildResult result = runner.reindexArchived(true, events::add);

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
    }

    @Test
    void rebuildStopsWhenCancelled() {
        VectorStore vectorStore = mock(VectorStore.class);
        RagProperties properties = new RagProperties();
        DocumentArchive archive = mock(DocumentArchive.class);
        when(archive.isEnabled()).thenReturn(true);

        ArchivedDocument first = new ArchivedDocument(
                UUID.randomUUID().toString(), "第一篇文章", Map.of("source", "a"), "sig", "t1");
        ArchivedDocument second = new ArchivedDocument(
                UUID.randomUUID().toString(), "第二篇文章", Map.of("source", "b"), "sig", "t2");
        stubArchive(archive, first, second);

        RagRebuildRunner runner = runner(vectorStore, properties, archive);
        List<ReindexProgress> events = new ArrayList<>();
        boolean[] cancelled = {false};
        ReindexListener listener = new ReindexListener() {
            @Override
            public void onProgress(ReindexProgress progress) {
                events.add(progress);
                if (progress.stage() == ReindexProgress.Stage.REINDEXING && progress.processed() >= 1) {
                    cancelled[0] = true;
                }
            }

            @Override
            public boolean isCancelled() {
                return cancelled[0];
            }
        };

        RagService.RebuildResult result = runner.reindexArchived(false, listener);

        assertThat(result.succeeded()).isEqualTo(1);
        assertThat(events.getLast().stage()).isEqualTo(ReindexProgress.Stage.CANCELLED);
        assertThat(events.getLast().processed()).isEqualTo(1);
        verify(vectorStore, times(1)).add(anyList());
    }

    @Test
    void rebuildStopsWritingWhenRevoked() {
        VectorStore vectorStore = mock(VectorStore.class);
        RagProperties properties = new RagProperties();
        DocumentArchive archive = mock(DocumentArchive.class);
        when(archive.isEnabled()).thenReturn(true);

        ArchivedDocument first = new ArchivedDocument(
                UUID.randomUUID().toString(), "第一篇文章", Map.of("source", "a"), "sig", "t1");
        ArchivedDocument second = new ArchivedDocument(
                UUID.randomUUID().toString(), "第二篇文章", Map.of("source", "b"), "sig", "t2");
        stubArchive(archive, first, second);

        RagRebuildRunner runner = runner(vectorStore, properties, archive);
        boolean[] revoked = {false};
        ReindexListener listener = new ReindexListener() {
            @Override
            public void onProgress(ReindexProgress progress) {
                if (progress.stage() == ReindexProgress.Stage.REINDEXING && progress.processed() >= 1) {
                    revoked[0] = true;
                }
            }

            @Override
            public boolean isWritable() {
                return !revoked[0];
            }
        };

        assertThatThrownBy(() -> runner.reindexArchived(false, listener))
                .isInstanceOf(ReindexRevokedException.class);

        // 第一篇已写入；撤销后第二篇不得再触发 add
        verify(vectorStore, times(1)).add(anyList());
        verify(vectorStore, times(1)).delete(any(Filter.Expression.class));
    }

    @Test
    void rebuildSkipsAlreadyCompletedDocuments() {
        VectorStore vectorStore = mock(VectorStore.class);
        RagProperties properties = new RagProperties();
        DocumentArchive archive = mock(DocumentArchive.class);
        when(archive.isEnabled()).thenReturn(true);

        ArchivedDocument first = new ArchivedDocument(
                UUID.randomUUID().toString(), "第一篇文章", Map.of("source", "a"), "sig", "t1");
        ArchivedDocument second = new ArchivedDocument(
                UUID.randomUUID().toString(), "第二篇文章", Map.of("source", "b"), "sig", "t2");
        stubArchive(archive, first, second);

        RagRebuildRunner runner = runner(vectorStore, properties, archive);
        List<String> finished = new ArrayList<>();
        List<ReindexProgress> events = new ArrayList<>();
        ReindexListener listener = new ReindexListener() {
            @Override
            public void onProgress(ReindexProgress progress) {
                events.add(progress);
            }

            @Override
            public void onDocumentFinished(String documentId, boolean success) {
                finished.add(documentId);
            }
        };

        RagService.RebuildResult result = runner.reindexArchived(
                false, listener, Set.of(first.documentId()));

        // 跳过的文档计入成功，但不再写入、不再触发完成回调
        assertThat(result.succeeded()).isEqualTo(2);
        assertThat(finished).containsExactly(second.documentId());
        assertThat(events.getLast().stage()).isEqualTo(ReindexProgress.Stage.COMPLETED);
        assertThat(events.getLast().processed()).isEqualTo(2);
        verify(vectorStore, times(1)).add(anyList());
    }

    @Test
    void clearFirstIgnoresSkipDocumentIds() {
        VectorStore vectorStore = mock(VectorStore.class);
        RagProperties properties = new RagProperties();
        DocumentArchive archive = mock(DocumentArchive.class);
        when(archive.isEnabled()).thenReturn(true);

        ArchivedDocument first = new ArchivedDocument(
                UUID.randomUUID().toString(), "第一篇文章", Map.of("source", "a"), "sig", "t1");
        ArchivedDocument second = new ArchivedDocument(
                UUID.randomUUID().toString(), "第二篇文章", Map.of("source", "b"), "sig", "t2");
        stubArchive(archive, first, second);

        RagRebuildRunner runner = runner(vectorStore, properties, archive);

        // 清空后不存在已完成文档：skip 必须被忽略，否则被跳过的文档向量不会重建却计入成功
        RagService.RebuildResult result = runner.reindexArchived(true, progress -> {
        }, Set.of(first.documentId()));

        assertThat(result.succeeded()).isEqualTo(2);
        assertThat(result.failed()).isZero();
        verify(vectorStore, times(2)).add(anyList());
        verify(archive, times(2)).markIndexed(anyString(), anyString());
    }

    @Test
    void resumeSkipResetsConsecutiveFailures() {
        VectorStore vectorStore = mock(VectorStore.class);
        RagProperties properties = new RagProperties();
        DocumentArchive archive = mock(DocumentArchive.class);
        when(archive.isEnabled()).thenReturn(true);

        String failingFirst = UUID.randomUUID().toString();
        String skipped = UUID.randomUUID().toString();
        String failingSecond = UUID.randomUUID().toString();
        String failingThird = UUID.randomUUID().toString();
        when(archive.listSummaries()).thenReturn(List.of(
                summary(failingFirst), summary(skipped), summary(failingSecond), summary(failingThird)));
        // 所有未跳过文档都读不出归档正文 → 失败
        when(archive.find(anyString())).thenReturn(Optional.empty());

        RagRebuildRunner runner = runner(vectorStore, properties, archive);
        List<ReindexProgress> events = new ArrayList<>();

        // 失败、跳过、失败、失败：跳过代表进度，必须重置连续失败计数
        RagService.RebuildResult result = runner.reindexArchived(false, events::add, Set.of(skipped));

        assertThat(result.aborted()).isFalse();
        assertThat(result.succeeded()).isEqualTo(1);
        assertThat(result.failed()).isEqualTo(3);
        assertThat(events).noneMatch(event -> event.stage() == ReindexProgress.Stage.ABORTED);
        assertThat(events.getLast().stage()).isEqualTo(ReindexProgress.Stage.COMPLETED);
    }

    @Test
    void consecutiveFailuresAbortTaskAndStopProcessingRemainingDocuments() {
        VectorStore vectorStore = mock(VectorStore.class);
        RagProperties properties = new RagProperties();
        DocumentArchive archive = mock(DocumentArchive.class);
        when(archive.isEnabled()).thenReturn(true);

        String first = UUID.randomUUID().toString();
        String second = UUID.randomUUID().toString();
        String third = UUID.randomUUID().toString();
        String untouched = UUID.randomUUID().toString();
        when(archive.listSummaries()).thenReturn(List.of(
                summary(first), summary(second), summary(third), summary(untouched)));
        when(archive.find(anyString())).thenReturn(Optional.empty());

        RagRebuildRunner runner = runner(vectorStore, properties, archive);
        List<ReindexProgress> events = new ArrayList<>();

        RagService.RebuildResult result = runner.reindexArchived(false, events::add, Set.of());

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

    private static ArchivedDocumentSummary summary(String documentId) {
        return ArchivedDocumentSummary.of(new ArchivedDocument(
                documentId, "归档正文", Map.of(), null, "t1"));
    }

    @Test
    void rebuildRefusesEmptyArchive() {
        RagProperties properties = new RagProperties();
        DocumentArchive archive = mock(DocumentArchive.class);
        when(archive.isEnabled()).thenReturn(true);
        when(archive.listSummaries()).thenReturn(List.of());

        VectorStore vectorStore = mock(VectorStore.class);
        RagRebuildRunner runner = runner(vectorStore, properties, archive);

        assertThatThrownBy(runner::rebuild)
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("拒绝清空");
    }

    @Test
    void rebuildRefusesToClearWhenArchiveIsCorrupt() {
        VectorStore vectorStore = mock(VectorStore.class);
        RagProperties properties = new RagProperties();
        DocumentArchive archive = mock(DocumentArchive.class);
        when(archive.isEnabled()).thenReturn(true);
        String readableId = UUID.randomUUID().toString();
        String corruptId = UUID.randomUUID().toString();
        ArchivedDocument readable = new ArchivedDocument(
                readableId, "可读的归档原文", Map.of(), "sig", "t1");
        when(archive.listSummaries()).thenReturn(List.of(
                ArchivedDocumentSummary.of(readable),
                new ArchivedDocumentSummary(corruptId, Map.of(), null, "t2", 10)));
        when(archive.find(readableId)).thenReturn(Optional.of(readable));
        when(archive.find(corruptId)).thenReturn(Optional.empty());

        RagRebuildRunner runner = runner(vectorStore, properties, archive);

        assertThatThrownBy(runner::rebuild)
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("拒绝清空")
                .hasMessageContaining(corruptId)
                .hasMessageNotContaining(readableId);
        verify(vectorStore, never()).delete(any(Filter.Expression.class));
    }

    @Test
    void rebuildRefusesToClearWhenCorruptArchiveFileIsAbsentFromIndex(@TempDir Path tempDir) throws Exception {
        VectorStore vectorStore = mock(VectorStore.class);
        RagProperties properties = new RagProperties();
        properties.setArchiveDir(tempDir.resolve("documents").toString());
        DocumentArchive archive = new DocumentArchive(new ObjectMapper(), properties);
        String readableId = UUID.randomUUID().toString();
        String corruptId = UUID.randomUUID().toString();
        archive.save(readableId, "可读的归档原文", Map.of(), "sig");
        archive.save(corruptId, "损坏前的归档原文", Map.of(), "sig");
        archive.flush();
        Files.writeString(tempDir.resolve("documents").resolve(corruptId + ".json"), "{corrupt");

        // 重新打开：指纹变化触发索引重建，损坏文件被静默跳过 → 摘要索引里看不到它
        DocumentArchive reopened = new DocumentArchive(new ObjectMapper(), properties);
        assertThat(reopened.listSummaries())
                .extracting(ArchivedDocumentSummary::documentId)
                .containsExactly(readableId);

        RagRebuildRunner runner = runner(vectorStore, properties, reopened);

        assertThatThrownBy(runner::rebuild)
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("拒绝清空")
                .hasMessageContaining(corruptId);
        verify(vectorStore, never()).delete(any(Filter.Expression.class));
    }

    @Test
    void rebuildCancelledDuringPrecheckDoesNotClear() {
        VectorStore vectorStore = mock(VectorStore.class);
        RagProperties properties = new RagProperties();
        DocumentArchive archive = mock(DocumentArchive.class);
        when(archive.isEnabled()).thenReturn(true);
        String firstId = UUID.randomUUID().toString();
        String secondId = UUID.randomUUID().toString();
        when(archive.listSummaries()).thenReturn(List.of(summary(firstId), summary(secondId)));
        when(archive.find(anyString())).thenReturn(Optional.empty());

        RagRebuildRunner runner = runner(vectorStore, properties, archive);
        List<ReindexProgress> events = new ArrayList<>();
        int[] calls = {0};
        ReindexListener listener = new ReindexListener() {
            @Override
            public void onProgress(ReindexProgress progress) {
                events.add(progress);
            }

            @Override
            public boolean isCancelled() {
                // 第一次是入口检查，第二次进入清空前预检循环：必须能中止
                return ++calls[0] > 1;
            }
        };

        RagService.RebuildResult result = runner.reindexArchived(true, listener);

        assertThat(result.succeeded()).isZero();
        assertThat(events.getLast().stage()).isEqualTo(ReindexProgress.Stage.CANCELLED);
        verify(vectorStore, never()).delete(any(Filter.Expression.class));
    }

    @Test
    void reindexRetryRespectsRevokedWriteFence() {
        VectorStore vectorStore = mock(VectorStore.class);
        RagProperties properties = new RagProperties();
        DocumentArchive archive = mock(DocumentArchive.class);
        when(archive.isEnabled()).thenReturn(true);
        String docId = UUID.randomUUID().toString();
        stubArchive(archive, new ArchivedDocument(docId, "重切正文内容，足够形成分块。", Map.of(), null, "2026-12-11T00:00:00Z"));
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
        VectorStore vectorStore = mock(VectorStore.class);
        RagProperties properties = new RagProperties();
        DocumentArchive archive = mock(DocumentArchive.class);
        when(archive.isEnabled()).thenReturn(true);
        String documentId = UUID.randomUUID().toString();
        ArchivedDocument document = new ArchivedDocument(
                documentId, "归档正文", Map.of(), "sig", "t1");
        // 预检时归档非空（且可读），清空向量库后归档列表变为空
        when(archive.listSummaries()).thenReturn(
                List.of(ArchivedDocumentSummary.of(document)), List.of());
        when(archive.find(documentId)).thenReturn(Optional.of(document));

        RagRebuildRunner runner = runner(vectorStore, properties, archive);

        // 向量已清空而归档又读不到：必须报错而不是 COMPLETED（否则任务显示成功但知识库为空）
        assertThatThrownBy(() -> runner.reindexArchived(true, progress -> {
        }))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("归档");
    }

    @Test
    void failedDocumentResetsArchiveSignatureForStartupSelfHeal() {
        VectorStore vectorStore = mock(VectorStore.class);
        RagProperties properties = new RagProperties();
        DocumentArchive archive = mock(DocumentArchive.class);
        when(archive.isEnabled()).thenReturn(true);
        ArchivedDocument document = new ArchivedDocument(
                UUID.randomUUID().toString(), "归档正文", Map.of("source", "a"), "test-signature", "t1");
        stubArchive(archive, document);
        doThrow(new IllegalStateException("write failed")).when(vectorStore).add(anyList());

        RagRebuildRunner runner = runner(vectorStore, properties, archive);

        RagService.RebuildResult result = runner.reindexArchived(false, progress -> {
        });

        assertThat(result.failed()).isEqualTo(1);
        // 回退路径可能已删掉旧向量：签名必须复位为 null，启动自愈才会按原文重切
        verify(archive).save(document.documentId(), document.text(), document.metadata(), null);
        verify(archive, never()).markIndexed(anyString(), anyString());
    }

    @Test
    void signatureResetFailureDoesNotMaskRebuildFailure() {
        VectorStore vectorStore = mock(VectorStore.class);
        RagProperties properties = new RagProperties();
        DocumentArchive archive = mock(DocumentArchive.class);
        when(archive.isEnabled()).thenReturn(true);
        ArchivedDocument document = new ArchivedDocument(
                UUID.randomUUID().toString(), "归档正文", Map.of(), "test-signature", "t1");
        stubArchive(archive, document);
        doThrow(new IllegalStateException("write failed")).when(vectorStore).add(anyList());
        doThrow(new IllegalStateException("archive read-only"))
                .when(archive).save(anyString(), anyString(), any(), isNull());

        RagRebuildRunner runner = runner(vectorStore, properties, archive);

        // 复位签名自身失败只告警：原始重建失败必须照常计数并继续
        RagService.RebuildResult result = runner.reindexArchived(false, progress -> {
        });

        assertThat(result.failed()).isEqualTo(1);
        assertThat(result.aborted()).isFalse();
    }

    @Test
    void markIndexedFailureDoesNotCountDocumentAsFailed() {
        VectorStore vectorStore = mock(VectorStore.class);
        RagProperties properties = new RagProperties();
        DocumentArchive archive = mock(DocumentArchive.class);
        when(archive.isEnabled()).thenReturn(true);
        ArchivedDocument document = new ArchivedDocument(
                UUID.randomUUID().toString(), "归档正文", Map.of(), "sig", "t1");
        stubArchive(archive, document);
        doThrow(new IllegalStateException("archive read-only"))
                .when(archive).markIndexed(anyString(), anyString());

        RagRebuildRunner runner = runner(vectorStore, properties, archive);

        RagService.RebuildResult result = runner.reindexArchived(false, progress -> {
        });

        // 向量已成功写入：归档签名失败只应告警（启动自愈会重切），不能计为文档失败
        assertThat(result.succeeded()).isEqualTo(1);
        assertThat(result.failed()).isZero();
        assertThat(result.aborted()).isFalse();
        verify(vectorStore).add(anyList());
    }
}
