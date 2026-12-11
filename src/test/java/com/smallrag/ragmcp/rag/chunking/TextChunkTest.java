package com.smallrag.ragmcp.rag.chunking;

import org.junit.jupiter.api.Test;

import java.util.LinkedHashMap;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * @author zjk
 */
class TextChunkTest {

    @Test
    void metadataIsImmutableButOrdered() {
        Map<String, Object> source = new LinkedHashMap<>();
        source.put("b", 1);
        source.put("a", 2);

        TextChunk chunk = new TextChunk("正文", source);

        assertThat(chunk.metadata().keySet()).containsExactly("b", "a");
        assertThatThrownBy(() -> chunk.metadata().put("c", 3))
                .isInstanceOf(UnsupportedOperationException.class);
    }

    @Test
    void nullMetadataBecomesEmpty() {
        TextChunk chunk = new TextChunk("正文", null);

        assertThat(chunk.metadata()).isEmpty();
        assertThatThrownBy(() -> chunk.metadata().put("c", 3))
                .isInstanceOf(UnsupportedOperationException.class);
    }
}
