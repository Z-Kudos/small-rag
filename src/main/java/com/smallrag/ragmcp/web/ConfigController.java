package com.smallrag.ragmcp.web;

import com.smallrag.ragmcp.config.QdrantProperties;
import com.smallrag.ragmcp.config.RagProperties;
import com.smallrag.ragmcp.config.WebProperties;
import com.smallrag.ragmcp.rag.Exceptions;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.embedding.EmbeddingModel;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.core.env.Environment;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.ArrayList;
import java.util.List;

/**
 * 配置查看与连通性自检接口。
 *
 * <p>模型端点、模型名、维度等在启动时装配为 Bean，运行期不可更改；本接口只读展示
 * 当前生效配置（密钥永远不返回，只返回是否已配置），并提供用户主动触发的连通性测试。
 * 修改配置请修改环境变量后重启，页面不提供写入，避免“改了但不生效”的假配置。
 *
 * @author zjk
 */
@RestController
@RequestMapping("/api/config")
public class ConfigController {

    private final RagProperties properties;
    private final QdrantProperties qdrantProperties;
    private final WebProperties webProperties;
    private final EmbeddingModel embeddingModel;
    private final ObjectProvider<ChatModel> chatModel;
    private final Environment environment;

    /**
     * @param properties        RAG 配置
     * @param qdrantProperties  Qdrant 配置（维度展示）
     * @param webProperties     Web/安全配置
     * @param embeddingModel    Embedding 模型（连通性测试）
     * @param chatModel         可选 Chat 模型（连通性测试）
     * @param environment       读取版本号
     */
    public ConfigController(RagProperties properties, QdrantProperties qdrantProperties,
            WebProperties webProperties, EmbeddingModel embeddingModel,
            ObjectProvider<ChatModel> chatModel, Environment environment) {
        this.properties = properties;
        this.qdrantProperties = qdrantProperties;
        this.webProperties = webProperties;
        this.embeddingModel = embeddingModel;
        this.chatModel = chatModel;
        this.environment = environment;
    }

    /**
     * 当前生效配置（只读，密钥只报告是否已配置）。
     *
     * @return 配置视图
     */
    @GetMapping
    public ConfigView view() {
        RagProperties.Chat chat = properties.getChat();
        int dimension = properties.getVectorStore().isSqlite()
                ? properties.getVectorStore().getSqlite().getDimension()
                : qdrantProperties.getDimension();
        return new ConfigView(
                environment.getProperty("spring.ai.mcp.server.version", "unknown"),
                properties.getVectorStore().getType(),
                new EmbeddingView(properties.getEmbedding().getBaseUrl(),
                        properties.getEmbedding().getModel(), dimension,
                        // Embedding 密钥由 Spring AI 的 openai 客户端持有，不在 rag.embedding 下
                        configured(environment.getProperty("spring.ai.openai.api-key"))),
                new ChatView(chat.isEnabled(), chat.getBaseUrl(), chat.getModel(),
                        chat.getTemperature(), configured(chat.getApiKey())),
                new ChunkingView(properties.getChunking().getStrategy().name(),
                        properties.getChunkSize(), properties.getChunkOverlap()),
                new RetrievalView(properties.getDefaultTopK(), properties.getMaxTopK(),
                        properties.getMinScore(), properties.getMmrLambda()),
                new SecurityView(webProperties.getUsername(),
                        webProperties.getAccessTtlSeconds(), webProperties.getRefreshTtlSeconds()));
    }

    /**
     * 连通性测试：对 Embedding 发一个最小请求；Chat 开启时同样测试。
     * 由用户主动触发，会产生一次真实模型调用。
     *
     * @return 各项检查结果
     */
    @PostMapping("/test")
    public ConnectionReport test() {
        List<ConnectionCheck> checks = new ArrayList<>();
        checks.add(check("embedding", () -> embeddingModel.embed("ping")));
        ChatModel chat = chatModel.getIfAvailable();
        if (chat != null) {
            checks.add(check("chat", () -> chat.call("ping")));
        }
        return new ConnectionReport(checks);
    }

    private static ConnectionCheck check(String name, Runnable call) {
        long start = System.nanoTime();
        try {
            call.run();
            return new ConnectionCheck(name, true, elapsedMillis(start), null);
        } catch (RuntimeException e) {
            return new ConnectionCheck(name, false, elapsedMillis(start),
                    Exceptions.redactSecrets(Exceptions.rootMessage(e)));
        }
    }

    private static long elapsedMillis(long startNanos) {
        return (System.nanoTime() - startNanos) / 1_000_000L;
    }

    private static boolean configured(String secret) {
        return secret != null && !secret.isBlank();
    }

    /**
     * 配置视图。
     *
     * @param version         应用版本
     * @param vectorStoreType 向量库后端
     * @param embedding       Embedding 配置
     * @param chat            Chat 配置
     * @param chunking        切分配置
     * @param retrieval       检索配置
     * @param security        登录配置
     */
    public record ConfigView(String version, String vectorStoreType, EmbeddingView embedding,
            ChatView chat, ChunkingView chunking, RetrievalView retrieval, SecurityView security) {
    }

    /**
     * Embedding 配置（不含密钥）。
     */
    public record EmbeddingView(String baseUrl, String model, int dimension, boolean apiKeyConfigured) {
    }

    /**
     * Chat 配置（不含密钥）。
     */
    public record ChatView(boolean enabled, String baseUrl, String model, double temperature,
            boolean apiKeyConfigured) {
    }

    /**
     * 切分配置。
     */
    public record ChunkingView(String strategy, int chunkSize, int chunkOverlap) {
    }

    /**
     * 检索配置。
     */
    public record RetrievalView(int defaultTopK, int maxTopK, double minScore, double mmrLambda) {
    }

    /**
     * 登录配置。
     *
     * @param username          登录用户名
     * @param accessTtlSeconds  访问令牌有效期（秒）
     * @param refreshTtlSeconds 刷新令牌有效期（秒）
     */
    public record SecurityView(String username, long accessTtlSeconds, long refreshTtlSeconds) {
    }

    /**
     * 单项连通性结果。
     */
    public record ConnectionCheck(String name, boolean ok, long latencyMs, String error) {
    }

    /**
     * 连通性汇总。
     */
    public record ConnectionReport(List<ConnectionCheck> checks) {
    }
}
