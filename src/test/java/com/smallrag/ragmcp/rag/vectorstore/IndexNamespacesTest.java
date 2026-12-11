package com.smallrag.ragmcp.rag.vectorstore;

import com.smallrag.ragmcp.config.QdrantProperties;
import com.smallrag.ragmcp.config.RagProperties;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * @author zjk
 */
class IndexNamespacesTest {

    private static RagProperties sqlite(String path) {
        RagProperties properties = new RagProperties();
        properties.getVectorStore().setType("sqlite");
        properties.getVectorStore().getSqlite().setPath(path);
        return properties;
    }

    @Test
    void sqliteNamespaceDependsOnDatabasePath() {
        QdrantProperties qdrant = new QdrantProperties();

        assertThat(IndexNamespaces.of(sqlite("/tmp/a/smallrag.sqlite"), qdrant))
                .isNotEqualTo(IndexNamespaces.of(sqlite("/tmp/b/smallrag.sqlite"), qdrant));
        assertThat(IndexNamespaces.of(sqlite("/tmp/a/smallrag.sqlite"), qdrant))
                .isEqualTo(IndexNamespaces.of(sqlite("/tmp/a/smallrag.sqlite"), qdrant));
    }

    @Test
    void qdrantNamespaceIsCollectionName() {
        RagProperties properties = new RagProperties();
        properties.getVectorStore().setType("qdrant");
        QdrantProperties qdrant = new QdrantProperties();
        qdrant.setCollectionName("my_coll");

        assertThat(IndexNamespaces.of(properties, qdrant)).isEqualTo("my_coll");
    }
}
