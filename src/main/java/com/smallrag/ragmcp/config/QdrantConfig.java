package com.smallrag.ragmcp.config;

import com.smallrag.ragmcp.rag.KnowledgeBaseProbe;
import com.smallrag.ragmcp.rag.RagService;
import com.smallrag.ragmcp.rag.reindex.QdrantReindexStateBackend;
import com.smallrag.ragmcp.rag.reindex.ReindexStateBackend;
import com.smallrag.ragmcp.rag.vectorstore.ChunkCatalog;
import com.smallrag.ragmcp.rag.vectorstore.DocumentPointsPort;
import com.smallrag.ragmcp.rag.vectorstore.QdrantChunkCatalog;
import com.smallrag.ragmcp.rag.vectorstore.QdrantDocumentPointsPort;
import io.qdrant.client.QdrantClient;
import io.qdrant.client.QdrantGrpcClient;
import lombok.extern.slf4j.Slf4j;
import org.springframework.ai.embedding.EmbeddingModel;
import org.springframework.ai.vectorstore.VectorStore;
import org.springframework.ai.vectorstore.qdrant.QdrantVectorStore;
import org.springframework.beans.factory.SmartInitializingSingleton;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import tools.jackson.databind.ObjectMapper;

import java.time.Duration;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/**
 * Qdrant 向量库配置。
 *
 * <p>设计参考 whale 的 QdrantConfig：
 * <ul>
 *   <li>集合不存在时启动期自动创建（Cosine + 配置维度）；</li>
 *   <li>Qdrant 不可用只告警，不阻断应用启动（fail-soft），并由
 *       {@link QdrantCollectionManager} 在后台每 30 秒重试；</li>
 *   <li>集合已存在但维度与配置不一致时 fail-fast——这是配置错误，
 *       带病启动只会让所有写入在运行期失败且难以定位。</li>
 * </ul>
 *
 * @author zjk
 */
@Configuration(proxyBeanMethods = false)
@ConditionalOnProperty(name = "rag.vector-store.type", havingValue = "qdrant", matchIfMissing = true)
@Slf4j
public class QdrantConfig {

    @Bean(destroyMethod = "close")
    @ConditionalOnMissingBean(QdrantClient.class)
    public QdrantClient qdrantClient(QdrantProperties properties) {
        // 配置校验只在 CommonRagConfig 的校验器 Bean 执行一次（qdrant 模式），此处不重复
        QdrantGrpcClient.Builder builder = QdrantGrpcClient
                .newBuilder(properties.getHost(), properties.getPort(), properties.isUseTls())
                .withTimeout(Duration.ofMillis(properties.getRequestTimeoutMs()));
        if (properties.getApiKey() != null && !properties.getApiKey().isBlank()) {
            builder.withApiKey(properties.getApiKey());
        }
        log.info("Qdrant 客户端初始化完成: {}:{} (tls={})",
                properties.getHost(), properties.getPort(), properties.isUseTls());
        return new QdrantClient(builder.build());
    }

    @Bean
    @ConditionalOnMissingBean(VectorStore.class)
    public QdrantVectorStore vectorStore(QdrantClient qdrantClient,
                                         EmbeddingModel embeddingModel,
                                         QdrantProperties properties) {
        // initializeSchema=false：集合由下方 SmartInitializingSingleton 幂等创建，
        // 避免 Qdrant 不可用时 Bean 初始化阶段直接抛异常阻断启动。
        return QdrantVectorStore.builder(qdrantClient, embeddingModel)
                .collectionName(properties.getCollectionName())
                .contentFieldName(RagService.CONTENT_FIELD)
                .initializeSchema(false)
                .build();
    }

    /**
     * 知识库为空时短路，避免为一次注定无结果的检索调用 Embedding 模型。
     */
    @Bean
    public KnowledgeBaseProbe knowledgeBaseProbe(QdrantClient qdrantClient, QdrantProperties properties) {
        return () -> {
            Future<Long> countFuture = null;
            try {
                countFuture = qdrantClient.countAsync(properties.getCollectionName());
                Long count = countFuture.get(properties.getInitTimeoutMs(), TimeUnit.MILLISECONDS);
                return count != null && count == 0L;
            } catch (TimeoutException e) {
                // 与 QdrantFutures.await / QdrantCollectionManager.await 同一取消纪律（F-1-2）：
                // 超时只放弃等待不取消的话，慢 Qdrant 下每次探活都会留一个在途 count RPC。
                // QdrantFutures 在 vectorstore 包（包私有），此处在 config 包各自补取消。
                if (countFuture != null) {
                    countFuture.cancel(true);
                }
                log.debug("Qdrant 探活超时，继续走检索: collection={}", properties.getCollectionName());
                return false;
            } catch (InterruptedException e) {
                if (countFuture != null) {
                    countFuture.cancel(true);
                }
                // 中断不能被当作“Qdrant 不可用”吞掉：恢复标志并向上抛出
                Thread.currentThread().interrupt();
                throw new IllegalStateException("Qdrant 探活被中断: collection="
                        + properties.getCollectionName(), e);
            } catch (Exception e) {
                if (Thread.currentThread().isInterrupted()) {
                    // 与 InterruptedException 分支及 SQLite 探活一致：取消引起的失败
                    // （如 ExecutionException(CANCELLED)）不能降级成“继续检索”
                    throw new IllegalStateException("Qdrant 探活被中断: collection="
                            + properties.getCollectionName(), e);
                }
                // 集合不存在 / Qdrant 暂时不可用：不短路，交给真实检索去暴露错误
                log.debug("Qdrant 探活失败，继续走检索: {}", e.toString());
                return false;
            }
        };
    }

    /**
     * 文档 point 底层操作端口：枚举/删除/取回父块/孤儿片段清理。
     */
    @Bean
    public DocumentPointsPort documentPointsPort(QdrantClient qdrantClient, QdrantProperties properties) {
        return new QdrantDocumentPointsPort(qdrantClient, properties);
    }

    /**
     * chunk 目录：供图查询与 Agent 面编辑工具枚举 chunk。
     */
    @Bean
    public ChunkCatalog chunkCatalog(QdrantClient qdrantClient, QdrantProperties properties) {
        return new QdrantChunkCatalog(qdrantClient, properties);
    }

    /**
     * 重建任务状态后端：任务状态跟随 Qdrant 持久化。
     */
    @Bean
    public ReindexStateBackend reindexStateBackend(ObjectMapper objectMapper,
            QdrantProperties properties, QdrantClient client) {
        return new QdrantReindexStateBackend(objectMapper, properties, client);
    }

    /**
     * 集合生命周期管理器：持有后台重试调度器，应用关闭时由 {@code close()} 停止。
     */
    @Bean(destroyMethod = "close")
    public QdrantCollectionManager qdrantCollectionManager(QdrantClient qdrantClient,
            QdrantProperties properties) {
        return new QdrantCollectionManager(qdrantClient, properties);
    }

    /**
     * 集合初始化：启动时同步执行一次，连接类失败交给 daemon 线程周期重试。
     */
    @Bean
    public SmartInitializingSingleton qdrantCollectionInitializer(QdrantCollectionManager manager) {
        return manager::ensureAtStartup;
    }
}
