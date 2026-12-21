package com.smallrag.ragmcp.rag.reindex;

import com.smallrag.ragmcp.rag.IndexActivityGuard;
import com.smallrag.ragmcp.rag.RagService;

import com.smallrag.ragmcp.config.QdrantProperties;
import com.smallrag.ragmcp.rag.archive.ArchivedDocument;
import com.smallrag.ragmcp.rag.archive.ArchivedDocumentSummary;
import com.smallrag.ragmcp.rag.archive.DocumentArchive;
import com.smallrag.ragmcp.rag.chunking.ChunkingSignature;
import com.smallrag.ragmcp.rag.chunking.ChunkingStrategy;
import com.smallrag.ragmcp.config.RagProperties;
import com.smallrag.ragmcp.rag.vectorstore.IndexNamespaces;
import org.junit.jupiter.api.Test;
import org.springframework.boot.ApplicationArguments;

import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/**
 * @author zjk
 */
class ChunkingReindexRunnerTest {

    @Test
    void reindexesOnlyDocumentsWithOutdatedSignature() {
        DocumentArchive archive = mock(DocumentArchive.class);
        RagService ragService = mock(RagService.class);
        ReindexTaskService taskService = mock(ReindexTaskService.class);
        RagProperties properties = new RagProperties();
        QdrantProperties qdrantProperties = new QdrantProperties();
        when(archive.isEnabled()).thenReturn(true);

        String currentSignature = ChunkingSignature.of(properties,
                IndexNamespaces.of(properties, qdrantProperties));
        ArchivedDocument outdated = new ArchivedDocument(
                UUID.randomUUID().toString(), "旧策略原文", Map.of("source", "handbook"), null, "t1");
        ArchivedDocument upToDate = new ArchivedDocument(
                UUID.randomUUID().toString(), "新策略原文", Map.of("source", "faq"), currentSignature, "t2");
        when(archive.listSummaries()).thenReturn(List.of(
                ArchivedDocumentSummary.of(outdated),
                ArchivedDocumentSummary.of(upToDate)));
        when(archive.find(outdated.documentId())).thenReturn(Optional.of(outdated));

        new ChunkingReindexRunner(archive, ragService, properties, new QdrantProperties(), new IndexActivityGuard(), taskService).run(mock(ApplicationArguments.class));

        verify(ragService).reindex(outdated.documentId(), "旧策略原文", Map.of("source", "handbook"));
        verify(archive).markIndexed(outdated.documentId(), currentSignature);
        verify(ragService, never()).reindex(eq(upToDate.documentId()), anyString(), anyMap());
    }

    @Test
    void skipsWhenAutomaticRechunkIsDisabled() {
        DocumentArchive archive = mock(DocumentArchive.class);
        RagService ragService = mock(RagService.class);
        ReindexTaskService taskService = mock(ReindexTaskService.class);
        RagProperties properties = new RagProperties();
        properties.getChunking().setAutoRechunk(false);

        new ChunkingReindexRunner(archive, ragService, properties, new QdrantProperties(), new IndexActivityGuard(), taskService).run(mock(ApplicationArguments.class));

        verifyNoInteractions(archive, ragService);
    }

    @Test
    void skipsWhenRecoveredReindexTaskIsPending() {
        DocumentArchive archive = mock(DocumentArchive.class);
        RagService ragService = mock(RagService.class);
        ReindexTaskService taskService = mock(ReindexTaskService.class);
        RagProperties properties = new RagProperties();
        when(taskService.hasRecoveredTask()).thenReturn(true);

        new ChunkingReindexRunner(archive, ragService, properties, new QdrantProperties(), new IndexActivityGuard(), taskService)
                .run(mock(ApplicationArguments.class));

        verifyNoInteractions(archive, ragService);
    }

    @Test
    void skipsWhenArchiveIsUnavailable() {
        DocumentArchive archive = mock(DocumentArchive.class);
        RagService ragService = mock(RagService.class);
        ReindexTaskService taskService = mock(ReindexTaskService.class);
        RagProperties properties = new RagProperties();
        when(archive.isEnabled()).thenReturn(false);

        new ChunkingReindexRunner(archive, ragService, properties, new QdrantProperties(), new IndexActivityGuard(), taskService)
                .run(mock(ApplicationArguments.class));

        verifyNoInteractions(ragService);
    }

    @Test
    void precheckFailureDoesNotAbortStartup() {
        DocumentArchive archive = mock(DocumentArchive.class);
        RagService ragService = mock(RagService.class);
        ReindexTaskService taskService = mock(ReindexTaskService.class);
        RagProperties properties = new RagProperties();
        when(archive.isEnabled()).thenReturn(true);
        when(archive.listSummaries()).thenThrow(new IllegalStateException("archive index corrupted"));

        // 预检失败只告警：ApplicationRunner 不得把异常抛给 Spring Boot
        org.assertj.core.api.Assertions.assertThatCode(() ->
                new ChunkingReindexRunner(archive, ragService, properties, new QdrantProperties(),
                        new IndexActivityGuard(), taskService).run(mock(ApplicationArguments.class)))
                .doesNotThrowAnyException();
        verifyNoInteractions(ragService);
    }

    @Test
    void skipsWhenAnotherIndexActivityHoldsTheLock() {
        DocumentArchive archive = mock(DocumentArchive.class);
        RagService ragService = mock(RagService.class);
        ReindexTaskService taskService = mock(ReindexTaskService.class);
        RagProperties properties = new RagProperties();
        QdrantProperties qdrantProperties = new QdrantProperties();
        when(archive.isEnabled()).thenReturn(true);
        when(archive.listSummaries()).thenReturn(List.of(new ArchivedDocumentSummary(
                UUID.randomUUID().toString(), Map.of(), null, "t", 3)));
        IndexActivityGuard guard = new IndexActivityGuard();
        IndexActivityGuard.Lease lease = guard.tryAcquire(IndexActivityGuard.SOURCES).orElseThrow();
        try {
            new ChunkingReindexRunner(archive, ragService, properties, qdrantProperties, guard,
                    taskService).run(mock(ApplicationArguments.class));
        } finally {
            guard.release(lease);
        }

        verifyNoInteractions(ragService);
    }

    @Test
    void threeConsecutiveFailuresAbortTheRun() {
        DocumentArchive archive = mock(DocumentArchive.class);
        RagService ragService = mock(RagService.class);
        ReindexTaskService taskService = mock(ReindexTaskService.class);
        RagProperties properties = new RagProperties();
        when(archive.isEnabled()).thenReturn(true);
        List<ArchivedDocument> documents = archivedDocuments(4);
        when(archive.listSummaries()).thenReturn(
                documents.stream().map(ArchivedDocumentSummary::of).toList());
        for (ArchivedDocument document : documents) {
            when(archive.find(document.documentId())).thenReturn(Optional.of(document));
        }
        when(ragService.reindex(anyString(), anyString(), anyMap()))
                .thenThrow(new IllegalStateException("embedding down"));

        new ChunkingReindexRunner(archive, ragService, properties, new QdrantProperties(),
                new IndexActivityGuard(), taskService).run(mock(ApplicationArguments.class));

        // 连续 3 篇失败即停止：第 4 篇不再读取/重切，且没有任何文档被标记为已索引
        verify(ragService, times(3)).reindex(anyString(), anyString(), anyMap());
        verify(archive, never()).find(documents.get(3).documentId());
        verify(archive, never()).markIndexed(anyString(), anyString());
    }

    @Test
    void singleFailureDoesNotStopLaterDocuments() {
        DocumentArchive archive = mock(DocumentArchive.class);
        RagService ragService = mock(RagService.class);
        ReindexTaskService taskService = mock(ReindexTaskService.class);
        RagProperties properties = new RagProperties();
        when(archive.isEnabled()).thenReturn(true);
        List<ArchivedDocument> documents = archivedDocuments(3);
        when(archive.listSummaries()).thenReturn(
                documents.stream().map(ArchivedDocumentSummary::of).toList());
        for (ArchivedDocument document : documents) {
            when(archive.find(document.documentId())).thenReturn(Optional.of(document));
        }
        when(ragService.reindex(eq(documents.get(0).documentId()), anyString(), anyMap()))
                .thenThrow(new IllegalStateException("transient"));

        new ChunkingReindexRunner(archive, ragService, properties, new QdrantProperties(),
                new IndexActivityGuard(), taskService).run(mock(ApplicationArguments.class));

        // 单篇失败后继续处理后续文档，只成功文档回写签名
        verify(ragService).reindex(eq(documents.get(1).documentId()), anyString(), anyMap());
        verify(ragService).reindex(eq(documents.get(2).documentId()), anyString(), anyMap());
        verify(archive, never()).markIndexed(eq(documents.get(0).documentId()), anyString());
        verify(archive, times(2)).markIndexed(anyString(), anyString());
    }

    @Test
    void recomputesPendingListAfterAcquiringLease() {
        DocumentArchive archive = mock(DocumentArchive.class);
        RagService ragService = mock(RagService.class);
        ReindexTaskService taskService = mock(ReindexTaskService.class);
        RagProperties properties = new RagProperties();
        QdrantProperties qdrantProperties = new QdrantProperties();
        when(archive.isEnabled()).thenReturn(true);

        ArchivedDocument first = new ArchivedDocument(
                UUID.randomUUID().toString(), "第一篇", Map.of(), null, "t1");
        ArchivedDocument added = new ArchivedDocument(
                UUID.randomUUID().toString(), "取锁后新增", Map.of(), null, "t2");
        ArchivedDocumentSummary firstSummary = ArchivedDocumentSummary.of(first);
        ArchivedDocumentSummary addedSummary = ArchivedDocumentSummary.of(added);
        // 预检与取锁之间归档新增一篇：锁内必须重新列表，不能沿用预检快照漏切
        when(archive.listSummaries()).thenReturn(
                List.of(firstSummary), List.of(firstSummary, addedSummary));
        when(archive.find(first.documentId())).thenReturn(Optional.of(first));
        when(archive.find(added.documentId())).thenReturn(Optional.of(added));

        new ChunkingReindexRunner(archive, ragService, properties, qdrantProperties,
                new IndexActivityGuard(), taskService).run(mock(ApplicationArguments.class));

        verify(ragService).reindex(eq(first.documentId()), anyString(), anyMap());
        verify(ragService).reindex(eq(added.documentId()), anyString(), anyMap());
    }

    @Test
    void missingArchivedDocumentIsSkippedWithoutCountingAsFailure() {
        DocumentArchive archive = mock(DocumentArchive.class);
        RagService ragService = mock(RagService.class);
        ReindexTaskService taskService = mock(ReindexTaskService.class);
        RagProperties properties = new RagProperties();
        QdrantProperties qdrantProperties = new QdrantProperties();
        when(archive.isEnabled()).thenReturn(true);

        List<ArchivedDocument> documents = archivedDocuments(4);
        // 前三篇的原文已删除（find 为空）：不得计入连续失败而提前终止
        when(archive.listSummaries()).thenReturn(
                documents.stream().map(ArchivedDocumentSummary::of).toList());
        when(archive.find(documents.get(3).documentId()))
                .thenReturn(Optional.of(documents.get(3)));

        new ChunkingReindexRunner(archive, ragService, properties, qdrantProperties,
                new IndexActivityGuard(), taskService).run(mock(ApplicationArguments.class));

        verify(ragService).reindex(eq(documents.get(3).documentId()), anyString(), anyMap());
        verify(archive, never()).markIndexed(eq(documents.get(0).documentId()), anyString());
    }

    @Test
    void stopsWhenActivityLeaseIsLostMidRun() {
        DocumentArchive archive = mock(DocumentArchive.class);
        RagService ragService = mock(RagService.class);
        ReindexTaskService taskService = mock(ReindexTaskService.class);
        RagProperties properties = new RagProperties();
        QdrantProperties qdrantProperties = new QdrantProperties();
        when(archive.isEnabled()).thenReturn(true);
        List<ArchivedDocument> documents = archivedDocuments(3);
        when(archive.listSummaries()).thenReturn(
                documents.stream().map(ArchivedDocumentSummary::of).toList());
        for (ArchivedDocument document : documents) {
            when(archive.find(document.documentId())).thenReturn(Optional.of(document));
        }
        // 第一次检查仍持锁，之后模拟租约被看门狗/关停强制释放
        IndexActivityGuard losingGuard = new IndexActivityGuard() {
            private int checks;

            @Override
            public boolean isHeldBy(String label) {
                return checks++ == 0 && super.isHeldBy(label);
            }
        };

        new ChunkingReindexRunner(archive, ragService, properties, qdrantProperties,
                losingGuard, taskService).run(mock(ApplicationArguments.class));

        // 锁丢失后立即停止：只处理第一篇，剩余文档留到下次启动
        verify(ragService, times(1)).reindex(anyString(), anyString(), anyMap());
    }

    @Test
    void stopsAtNextDocumentWhenThreadIsInterrupted() {
        DocumentArchive archive = mock(DocumentArchive.class);
        RagService ragService = mock(RagService.class);
        ReindexTaskService taskService = mock(ReindexTaskService.class);
        RagProperties properties = new RagProperties();
        QdrantProperties qdrantProperties = new QdrantProperties();
        when(archive.isEnabled()).thenReturn(true);
        List<ArchivedDocument> documents = archivedDocuments(2);
        when(archive.listSummaries()).thenReturn(
                documents.stream().map(ArchivedDocumentSummary::of).toList());
        for (ArchivedDocument document : documents) {
            when(archive.find(document.documentId())).thenReturn(Optional.of(document));
        }

        Thread.currentThread().interrupt();
        try {
            new ChunkingReindexRunner(archive, ragService, properties, qdrantProperties,
                    new IndexActivityGuard(), taskService).run(mock(ApplicationArguments.class));
        } finally {
            Thread.interrupted();
        }

        verify(ragService, never()).reindex(anyString(), anyString(), anyMap());
    }

    private static List<ArchivedDocument> archivedDocuments(int count) {
        return java.util.stream.IntStream.range(0, count)
                .mapToObj(i -> new ArchivedDocument("doc-" + i, "原文 " + i, Map.of(), null,
                        "t" + i))
                .toList();
    }
}
