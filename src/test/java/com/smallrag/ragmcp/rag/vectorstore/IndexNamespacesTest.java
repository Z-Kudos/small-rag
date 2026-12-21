package com.smallrag.ragmcp.rag.vectorstore;

import com.smallrag.ragmcp.config.QdrantProperties;
import com.smallrag.ragmcp.config.RagProperties;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * {@link IndexNamespaces} 的命名空间拼写与路径归一。
 *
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
    void sqliteNamespaceIsNormalizedAndPrefixed() {
        QdrantProperties qdrant = new QdrantProperties();
        qdrant.setCollectionName("sqlite");

        String namespace = IndexNamespaces.of(sqlite("/tmp/a/smallrag.sqlite"), qdrant);

        // 区分度：不规范化时 /tmp/a/../a 不等于 /tmp/a；缺前缀时与集合名相同
        assertThat(namespace).startsWith(IndexNamespaces.SQLITE_NAMESPACE + ":");
        assertThat(IndexNamespaces.of(sqlite("/tmp/a/../a/smallrag.sqlite"), qdrant))
                .isEqualTo(namespace);
        assertThat(namespace).isNotEqualTo("sqlite");
        assertThat(namespace).isNotEqualTo(qdrant.getCollectionName());
    }

    @Test
    void sqliteNamespaceRejectsBlankPath() {
        QdrantProperties qdrant = new QdrantProperties();

        assertThatThrownBy(() -> IndexNamespaces.of(sqlite(" "), qdrant))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("rag.vector-store.sqlite.path");
        assertThatThrownBy(() -> IndexNamespaces.of(sqlite(null), qdrant))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("rag.vector-store.sqlite.path");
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

    @Test
    void sqliteNamespaceResolvesSymlinkedDirectory(@TempDir java.nio.file.Path tempDir) throws Exception {
        java.nio.file.Path real = java.nio.file.Files.createDirectories(tempDir.resolve("real"));
        java.nio.file.Files.createFile(real.resolve("smallrag.sqlite"));
        java.nio.file.Path link = tempDir.resolve("link");
        java.nio.file.Files.createSymbolicLink(link, real);
        QdrantProperties qdrant = new QdrantProperties();

        // 区分度：去掉 toRealPath 时两种拼写得到不同命名空间，触发多余的全量重切
        assertThat(IndexNamespaces.of(sqlite(link.resolve("smallrag.sqlite").toString()), qdrant))
                .isEqualTo(IndexNamespaces.of(sqlite(real.resolve("smallrag.sqlite").toString()), qdrant));
    }
}
