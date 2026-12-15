package com.smallrag.ragmcp.config;

import org.springframework.beans.factory.config.BeanFactoryPostProcessor;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.env.Environment;

import java.util.Locale;

/**
 * 两个向量库后端共享的配置：RagProperties 与 QdrantProperties
 * 始终注册，避免 RagService 等只关心命名空间的组件绑定到具体后端。
 *
 * @author zjk
 */
@Configuration(proxyBeanMethods = false)
@EnableConfigurationProperties({RagProperties.class, QdrantProperties.class})
public class CommonRagConfig {

    private static final String SPRING_AI_VECTOR_STORE_TYPE = "spring.ai.vectorstore.type";
    private static final String RAG_VECTOR_STORE_TYPE = "rag.vector-store.type";

    private static final String DEFAULT_VECTOR_STORE_TYPE = "qdrant";

    /**
     * 启动前校验两个向量库开关一致：{@code spring.ai.vectorstore.type} 决定 Spring AI
     * Qdrant 自动装配，{@code rag.vector-store.type} 决定本项目的 Qdrant/SQLite 配置类。
     * 两者分叉时会同时存在两个 {@code VectorStore}，启动只能以无关的注入歧义错误失败。
     *
     * <p>用 {@link BeanFactoryPostProcessor} 而不是普通 Bean 的 {@code @PostConstruct}：
     * 它在任何业务 Bean 实例化之前运行，保证错误信息指向真正的配置问题。空白/缺失
     * 一律视为默认 {@code qdrant}；非法值留给 {@link RagProperties} 与各后端配置报错。
     */
    @Bean
    static BeanFactoryPostProcessor vectorStoreTypeConsistencyValidator(Environment environment) {
        return beanFactory -> {
            String springAiType = normalizeVectorStoreType(
                    environment.getProperty(SPRING_AI_VECTOR_STORE_TYPE));
            String ragType = normalizeVectorStoreType(
                    environment.getProperty(RAG_VECTOR_STORE_TYPE));
            if (!isKnownVectorStoreType(springAiType) || !isKnownVectorStoreType(ragType)) {
                return;
            }
            if (!springAiType.equals(ragType)) {
                throw new IllegalStateException(
                        "向量库后端开关不一致: " + SPRING_AI_VECTOR_STORE_TYPE + "='" + springAiType
                                + "'（env SPRING_AI_VECTORSTORE_TYPE）与 " + RAG_VECTOR_STORE_TYPE
                                + "='" + ragType + "'（env VECTOR_STORE_TYPE）必须一致；"
                                + "缺省/空白视为 qdrant");
            }
        };
    }

    private static String normalizeVectorStoreType(String type) {
        // 与其他开关判定一致（equalsIgnoreCase / Spring Boot havingValue）：大小写不敏感
        return type == null || type.isBlank()
                ? DEFAULT_VECTOR_STORE_TYPE
                : type.trim().toLowerCase(Locale.ROOT);
    }

    private static boolean isKnownVectorStoreType(String type) {
        return "qdrant".equalsIgnoreCase(type) || "sqlite".equalsIgnoreCase(type);
    }
}
