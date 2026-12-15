package com.smallrag.ragmcp.config;

import lombok.Data;
import lombok.ToString;
import org.springframework.boot.context.properties.ConfigurationProperties;

import jakarta.annotation.PostConstruct;

/**
 * Qdrant 连接与集合配置，对应 {@code rag.qdrant.*}。
 *
 * @author zjk
 */
@Data
@ConfigurationProperties(prefix = "rag.qdrant")
public class QdrantProperties {

    private String host = "localhost";

    /**
     * Qdrant gRPC 端口（不是 REST 的 6333）。
     */
    private int port = 6334;

    /**
     * Qdrant API 密钥；toString 不输出，避免日志/异常泄露。
     */
    @ToString.Exclude
    private String apiKey = "";

    private String collectionName = "small_rag_text";

    private boolean useTls = false;

    /**
     * 集合向量维度，必须与 Embedding 模型输出维度一致。
     * text-embedding-3-small 默认 1536；切换模型后需同步修改并重建集合。
     */
    private int dimension = 1536;

    /**
     * 集合初始化 / 探活的 RPC 超时（毫秒）。
     */
    private int initTimeoutMs = 5000;

    /**
     * 常规 Qdrant RPC（写入/删除/检索）的 deadline（毫秒）。
     *
     * <p>与 {@link #initTimeoutMs} 分开：初始化要求快速失败，而批量写入
     * 可能远超 5 秒，过短的 deadline 会让大文档重建间歇性失败。
     */
    private long requestTimeoutMs = 30000;

    /**
     * 校验关键配置：非法值在启动时 fail-fast，而不是留给 Qdrant 运行期
     * 报难懂的连接/维度/超时错误。
     *
     * <p>挂在 {@code @PostConstruct}：即使 QdrantClient 由其他配置或测试提供、
     * {@link QdrantConfig} 的 Bean 方法未执行，属性绑定后也会立即校验。
     *
     * @throws IllegalStateException 任一配置非法时
     */
    @PostConstruct
    public void validate() {
        if (host == null || host.isBlank()) {
            throw new IllegalStateException("rag.qdrant.host 不能为空（QDRANT_HOST），当前值: " + host);
        }
        if (collectionName == null || collectionName.isBlank()) {
            throw new IllegalStateException(
                    "rag.qdrant.collection-name 不能为空（QDRANT_COLLECTION），当前值: " + collectionName);
        }
        if (dimension <= 0) {
            throw new IllegalStateException(
                    "rag.qdrant.dimension 必须大于 0（EMBEDDING_DIMENSION），当前值: " + dimension);
        }
        if (port <= 0 || port > 65535) {
            throw new IllegalStateException(
                    "rag.qdrant.port 必须在 1..65535（QDRANT_PORT），当前值: " + port);
        }
        if (initTimeoutMs <= 0) {
            throw new IllegalStateException(
                    "rag.qdrant.init-timeout-ms 必须大于 0（QDRANT_INIT_TIMEOUT_MS），当前值: " + initTimeoutMs);
        }
        if (requestTimeoutMs <= 0) {
            throw new IllegalStateException(
                    "rag.qdrant.request-timeout-ms 必须大于 0（QDRANT_REQUEST_TIMEOUT_MS），当前值: "
                            + requestTimeoutMs);
        }
    }
}
