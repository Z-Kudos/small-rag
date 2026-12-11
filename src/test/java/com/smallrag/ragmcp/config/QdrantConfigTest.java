package com.smallrag.ragmcp.config;

import com.google.common.util.concurrent.Futures;
import io.qdrant.client.QdrantClient;
import io.qdrant.client.grpc.Collections.CollectionInfo;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.SmartInitializingSingleton;

import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * @author zjk
 */
class QdrantConfigTest {

    @Test
    void existingCollectionWithUnreadableDimensionFailsFast() {
        QdrantClient client = mock(QdrantClient.class);
        when(client.collectionExistsAsync("small_rag_text"))
                .thenReturn(Futures.immediateFuture(true));
        when(client.getCollectionInfoAsync("small_rag_text"))
                .thenReturn(Futures.immediateFuture(CollectionInfo.newBuilder().build()));

        QdrantProperties properties = new QdrantProperties();
        SmartInitializingSingleton initializer =
                new QdrantConfig().qdrantCollectionInitializer(client, properties);

        // 集合已存在但维度不可读时不得静默放行（fail-fast 旁路）
        assertThatThrownBy(initializer::afterSingletonsInstantiated)
                .hasMessageContaining("维度");
    }
}
