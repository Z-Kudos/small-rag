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
    void qdrantNamespaceIncludesHostAndPort() {
        RagProperties properties = new RagProperties();
        properties.getVectorStore().setType("qdrant");
        QdrantProperties qdrant = new QdrantProperties();
        qdrant.setCollectionName("my_coll");

        assertThat(IndexNamespaces.of(properties, qdrant)).isEqualTo("localhost:6334/my_coll");
    }

    @Test
    void qdrantNamespaceChangesWithEndpoint() {
        RagProperties properties = new RagProperties();
        properties.getVectorStore().setType("qdrant");

        QdrantProperties first = new QdrantProperties();
        first.setCollectionName("my_coll");

        QdrantProperties second = new QdrantProperties();
        second.setCollectionName("my_coll");
        second.setHost("qdrant.example");
        second.setPort(7334);

        assertThat(IndexNamespaces.of(properties, second))
                .isNotEqualTo(IndexNamespaces.of(properties, first));
    }
}
