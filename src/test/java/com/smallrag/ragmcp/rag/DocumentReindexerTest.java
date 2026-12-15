package com.smallrag.ragmcp.rag;

import com.smallrag.ragmcp.rag.chunking.ChunkingService;
import com.smallrag.ragmcp.rag.chunking.ChunkingStrategy;
import com.smallrag.ragmcp.rag.chunking.TextChunk;
import com.smallrag.ragmcp.rag.reindex.ReindexListener;
import com.smallrag.ragmcp.rag.vectorstore.FakeDocumentPointsPort;
import org.junit.jupiter.api.Test;
import org.springframework.ai.vectorstore.VectorStore;

import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * 单篇文档重切入口的最低层写入门控：内部 API 直接调用也不得绕过索引活动锁。
 *
 * @author zjk
 */
class DocumentReindexerTest {

    private static final String DOC_ID = "aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa";

    private final IndexActivityGuard guard = new IndexActivityGuard();

    @Test
    void reindexIsRejectedWhenAnotherThreadHoldsActivityLock() throws Exception {
        IndexActivityGuard.Lease lease = guard.tryAcquire(IndexActivityGuard.SOURCES).orElseThrow();
        AtomicReference<Throwable> failure = new AtomicReference<>();
        try {
            Thread other = new Thread(() -> {
                try {
                    reindexer(mock(VectorStore.class))
                            .reindex(DOC_ID, "正文", Map.of(), ReindexListener.NOOP);
                } catch (Throwable e) {
                    failure.set(e);
                }
            }, "direct-document-reindex");
            other.start();
            other.join(5_000);
            assertThat(other.isAlive()).as("线程未在超时内退出").isFalse();
        } finally {
            guard.release(lease);
        }

        assertThat(failure.get())
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("索引活动进行中");
    }

    @Test
    void reindexReusesLeaseHeldByCurrentThread() {
        IndexActivityGuard.Lease outer = guard.acquireServiceWrite("outer");
        try {
            RagService.IngestResult result = reindexer(mock(VectorStore.class))
                    .reindex(DOC_ID, "正文", Map.of(), ReindexListener.NOOP);

            assertThat(result.documentId()).isEqualTo(DOC_ID);
            // 嵌套写入不得替换或释放外层租约
            assertThat(guard.owner()).contains("service-write:outer");
            assertThat(guard.isHeldByCurrentThread()).isTrue();
        } finally {
            guard.releaseServiceWrite(outer);
        }
    }

    private DocumentReindexer reindexer(VectorStore vectorStore) {
        ChunkingService chunking = mock(ChunkingService.class);
        when(chunking.chunk(anyString(), anyString())).thenReturn(
                new ChunkingService.ChunkingResult(
                        List.of(new TextChunk("正文", Map.of())), List.of(), 0));
        when(chunking.strategy()).thenReturn(ChunkingStrategy.RECURSIVE);
        return new DocumentReindexer(vectorStore, chunking, new FakeDocumentPointsPort(),
                () -> "sig", guard);
    }
}
