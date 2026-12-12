package com.smallrag.ragmcp.rag.chunking;

import org.junit.jupiter.api.Test;
import org.springframework.ai.embedding.EmbeddingModel;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/**
 * @author zjk
 */
class SemanticTextChunkerTest {

    private static EmbeddingModel fixedVectorModel() {
        EmbeddingModel model = mock(EmbeddingModel.class);
        when(model.embed(anyList())).thenAnswer(invocation -> {
            List<String> texts = invocation.getArgument(0);
            return texts.stream().map(t -> new float[]{1f, 0f, 0f, 0f}).toList();
        });
        return model;
    }

    @Test
    void englishSentencesAreJoinedWithSpaceNotGlued() {
        List<String> chunks = SemanticTextChunker.chunk(
                "Hello world. Next sentence here. Third one follows.",
                fixedVectorModel(), 800, 0, 0.0d, 64);

        assertThat(chunks).hasSize(1);
        assertThat(chunks.get(0)).contains("Hello world. Next sentence here. Third one follows.");
    }

    @Test
    void embedAllRejectsNonPositiveBatchSize() {
        EmbeddingModel model = mock(EmbeddingModel.class);

        assertThatThrownBy(() -> SemanticTextChunker.embedAll(model, List.of("a"), 0))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> SemanticTextChunker.embedAll(model, List.of("a"), -1))
                .isInstanceOf(IllegalArgumentException.class);
        verifyNoInteractions(model);
    }

    @Test
    void embedAllRejectsNullVectors() {
        EmbeddingModel model = mock(EmbeddingModel.class);
        when(model.embed(anyList())).thenReturn(java.util.Arrays.asList(new float[]{1f}, null));

        assertThatThrownBy(() -> SemanticTextChunker.embedAll(model, List.of("a", "b"), 64))
                .isInstanceOf(IllegalStateException.class);
    }
}
