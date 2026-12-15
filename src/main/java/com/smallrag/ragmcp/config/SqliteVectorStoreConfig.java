package com.smallrag.ragmcp.config;

import com.smallrag.ragmcp.rag.KnowledgeBaseProbe;
import com.smallrag.ragmcp.rag.reindex.ReindexStateBackend;
import com.smallrag.ragmcp.rag.reindex.SqliteReindexStateBackend;
import com.smallrag.ragmcp.rag.vectorstore.ChunkCatalog;
import com.smallrag.ragmcp.rag.vectorstore.DocumentPointsPort;
import com.smallrag.ragmcp.rag.vectorstore.SqliteChunkCatalog;
import com.smallrag.ragmcp.rag.vectorstore.SqliteDocumentPointsPort;
import com.smallrag.ragmcp.rag.vectorstore.SqliteVectorStore;
import lombok.extern.slf4j.Slf4j;
import org.springframework.ai.embedding.EmbeddingModel;
import org.springframework.beans.factory.SmartInitializingSingleton;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import tools.jackson.databind.ObjectMapper;

import java.util.concurrent.locks.ReentrantLock;

/**
 * SQLite 向量库装配（{@code rag.vector-store.type=sqlite}）。
 *
 * <p>切换为 Qdrant 后端时本类不生效（见 {@link QdrantConfig}）。
 * SQLite 是本地单文件，初始失败属于配置或权限错误，直接 fail-fast；
 * 维度不一致同样会抛异常阻断启动。
 *
 * @author zjk
 */
@Configuration(proxyBeanMethods = false)
@ConditionalOnProperty(name = "rag.vector-store.type", havingValue = "sqlite")
@Slf4j
public class SqliteVectorStoreConfig {

    /**
     * 同一 SQLite 文件的进程内写锁：向量库与 point 端口共享，写操作串行化。
     */
    @Bean
    public ReentrantLock sqliteWriteLock() {
        return new ReentrantLock();
    }

    /**
     * SQLite 向量库。
     *
     * <p>与 Qdrant 侧的 {@code VectorStore} 不同，这里不加
     * {@code @ConditionalOnMissingBean(VectorStore.class)}：{@link #knowledgeBaseProbe}
     * 与 {@link #sqliteInitializer} 按具体类型 {@link SqliteVectorStore} 注入，
     * 条件跳过会让这两个 Bean 缺依赖。SQLite 模式下不存在第二个 VectorStore 来源：
     * {@code spring.ai.vectorstore.type} 与 {@code rag.vector-store.type} 的一致性由
     * {@link CommonRagConfig} 在启动前校验。
     */
    @Bean
    public SqliteVectorStore sqliteVectorStore(RagProperties properties, EmbeddingModel embeddingModel,
            ReentrantLock sqliteWriteLock, ObjectMapper objectMapper) {
        log.info("向量库后端: sqlite {}", properties.getVectorStore().getSqlite().getPath());
        return new SqliteVectorStore(properties, embeddingModel, sqliteWriteLock, objectMapper);
    }

    /**
     * 文档 point 底层操作端口：SQL 枚举/删除/父块取回/孤儿清理。
     */
    @Bean
    public DocumentPointsPort sqliteDocumentPointsPort(RagProperties properties,
            ReentrantLock sqliteWriteLock) {
        return new SqliteDocumentPointsPort(
                properties.getVectorStore().getSqlite().getPath(), sqliteWriteLock);
    }

    /**
     * chunk 目录：供图查询与 Agent 面编辑工具枚举 chunk。
     */
    @Bean
    public ChunkCatalog sqliteChunkCatalog(RagProperties properties, ObjectMapper objectMapper) {
        return new SqliteChunkCatalog(properties.getVectorStore().getSqlite().getPath(), objectMapper);
    }

    /**
     * 重建任务状态后端：任务状态写入同一数据库文件的 {@code reindex_state} 表。
     */
    @Bean
    public ReindexStateBackend sqliteReindexStateBackend(ObjectMapper objectMapper,
            RagProperties properties, ReentrantLock sqliteWriteLock) {
        return new SqliteReindexStateBackend(objectMapper,
                properties.getVectorStore().getSqlite().getPath(), sqliteWriteLock);
    }

    /**
     * 知识库为空时短路，避免为一次注定无结果的检索调用 Embedding 模型。
     */
    @Bean
    public KnowledgeBaseProbe knowledgeBaseProbe(SqliteVectorStore sqliteVectorStore) {
        return () -> {
            try {
                return sqliteVectorStore.countChunks() == 0L;
            } catch (Exception e) {
                if (Thread.currentThread().isInterrupted()) {
                    // 与 Qdrant 探活一致：中断是取消信号，不能降级成“继续检索”
                    Thread.currentThread().interrupt();
                    throw new IllegalStateException("SQLite 探活被中断", e);
                }
                // SQLite 不可用：不短路，交给真实检索去暴露错误
                log.debug("SQLite 探活失败，继续走检索: {}", e.toString());
                return false;
            }
        };
    }

    /**
     * 启动时创建 schema 并校验维度；失败直接阻断启动。
     */
    @Bean
    public SmartInitializingSingleton sqliteInitializer(SqliteVectorStore sqliteVectorStore) {
        return sqliteVectorStore::ensureReady;
    }
}
