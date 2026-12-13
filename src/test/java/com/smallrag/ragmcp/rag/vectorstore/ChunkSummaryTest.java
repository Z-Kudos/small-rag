package com.smallrag.ragmcp.rag.vectorstore;

import org.junit.jupiter.api.Test;

import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * {@link ChunkSummary} 的 metadata 归一与防御性拷贝。
 *
 * @author zjk
 */
class ChunkSummaryTest {

    @Test
    void nullMetadataBecomesEmptyMap() {
        assertThat(new ChunkSummary("p", "正文", null).metadata()).isEmpty();
    }

    @Test
    void metadataIsCopiedAndTopLevelImmutable() {
        Map<String, Object> source = new LinkedHashMap<>();
        source.put("doc_id", "doc-1");

        ChunkSummary summary = new ChunkSummary("p", "正文", source);
        source.put("doc_id", "changed");

        // 区分度：直接持有入参时这里读到 changed
        assertThat(summary.metadata()).containsEntry("doc_id", "doc-1");
        assertThatThrownBy(() -> summary.metadata().put("x", 1))
                .isInstanceOf(UnsupportedOperationException.class);
    }

    @Test
    void metadataValuesMayBeNull() {
        Map<String, Object> source = new HashMap<>();
        source.put("missing", null);

        // Map.copyOf 会抛 NPE：这里必须容忍 null 值（Qdrant KIND_NOT_SET）
        assertThat(new ChunkSummary("p", "正文", source).metadata()).containsEntry("missing", null);
    }
}
