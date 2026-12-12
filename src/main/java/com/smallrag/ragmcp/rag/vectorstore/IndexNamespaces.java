package com.smallrag.ragmcp.rag.vectorstore;

import com.smallrag.ragmcp.config.QdrantProperties;
import com.smallrag.ragmcp.config.RagProperties;

import java.nio.file.Paths;

/**
 * 切分签名的命名空间：不同向量库后端的数据互不可见，
 * 因此自动重切签名也必须按后端隔离，避免“归档显示已索引、目标后端为空”。
 *
 * @author zjk
 */
public final class IndexNamespaces {

    /** SQLite 后端的签名命名空间前缀（后接规范化绝对路径）。 */
    public static final String SQLITE_NAMESPACE = "sqlite";

    private IndexNamespaces() {
    }

    /**
     * @return Qdrant 后端为 {@code host:port/集合名}（更换端点即换命名空间）；
     *         SQLite 后端为 {@code sqlite:<规范化绝对路径>}
     *         ——切换数据库文件（如指向新空库）时签名随之变化，触发归档驱动的全量重切，
     *         不会把空库误判为已索引
     */
    public static String of(RagProperties rag, QdrantProperties qdrant) {
        if (rag.getVectorStore().isSqlite()) {
            String path = rag.getVectorStore().getSqlite().getPath();
            return SQLITE_NAMESPACE + ":" + Paths.get(path).toAbsolutePath().normalize();
        }
        return qdrant.getHost() + ":" + qdrant.getPort() + "/" + qdrant.getCollectionName();
    }
}
