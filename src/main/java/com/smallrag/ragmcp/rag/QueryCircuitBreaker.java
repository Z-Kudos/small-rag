package com.smallrag.ragmcp.rag;

import com.smallrag.ragmcp.config.RagProperties;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

/**
 * 检索路径熔断器（单机版）：{@link ResilientCallBreaker} 的检索配置。
 *
 * <p>只包住 {@code rag_search} / {@code rag_query} 的检索调用（Embedding + 向量库查询）。
 * 滑动窗口内的失败率或慢调用率达到阈值后打开熔断，后续请求快速失败，避免线程被慢调用占满；
 * 入库与重建不经过这里，仍按原有的重试/续接策略处理。熔断打开时抛
 * {@link QueryUnavailableException}。
 *
 * @author zjk
 */
@Component
public class QueryCircuitBreaker extends ResilientCallBreaker {

    private static final String NAME = "ragQuery";

    /**
     * @param properties RAG 配置（读取 {@code rag.query-breaker.*}）
     */
    // 两个构造器并存（下方测试入口），@Autowired 不可省：Spring 需要用它选定注入构造器
    @Autowired
    public QueryCircuitBreaker(RagProperties properties) {
        this(properties.getQueryBreaker());
    }

    /**
     * 测试入口。
     *
     * @param properties 熔断配置
     */
    QueryCircuitBreaker(RagProperties.QueryBreaker properties) {
        super(properties, NAME,
                cause -> new QueryUnavailableException("知识库检索暂时不可用（熔断已打开，请稍后重试）", cause),
                properties.isEnabled());
    }
}
