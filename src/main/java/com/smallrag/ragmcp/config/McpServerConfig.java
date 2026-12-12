package com.smallrag.ragmcp.config;

import com.smallrag.ragmcp.mcp.RagChatMcpTools;
import com.smallrag.ragmcp.mcp.RagMcpTools;
import com.smallrag.ragmcp.mcp.RetentionMcpTools;
import com.smallrag.ragmcp.mcp.TagMcpTools;
import com.smallrag.ragmcp.rag.IndexActivityGuard;
import com.smallrag.ragmcp.rag.RagService;
import com.smallrag.ragmcp.rag.chat.ChatService;
import com.smallrag.ragmcp.rag.edit.ChunkEditService;
import com.smallrag.ragmcp.rag.metadata.TagService;
import com.smallrag.ragmcp.rag.retention.RetentionCleanupService;
import com.smallrag.ragmcp.rag.reindex.ReindexTaskService;
import com.smallrag.ragmcp.rag.sources.SourceSyncService;
import com.smallrag.ragmcp.rag.vectorstore.ChunkCatalog;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import tools.jackson.databind.ObjectMapper;

/**
 * MCP Server 显式配置：集中注册暴露给 Agent 的工具。
 *
 * <p>服务端 name / version / protocol / instructions 通过
 * {@code spring.ai.mcp.server.*} 配置项设置（见 application.yml）。
 * 不使用 {@code McpSyncServerCustomizer}，因为该扩展点为单例，
 * 已由 WebMVC 传输的自动配置占用。
 *
 * @author zjk
 */
@Configuration(proxyBeanMethods = false)
public class McpServerConfig {

    @Bean
    public RagMcpTools ragMcpTools(RagService ragService,
            ReindexTaskService reindexTaskService,
            SourceSyncService sourceSyncService,
            ChunkEditService chunkEditService,
            ChunkCatalog chunkCatalog,
            ObjectMapper objectMapper,
            IndexActivityGuard activity) {
        return new RagMcpTools(ragService, reindexTaskService, sourceSyncService,
                chunkEditService, chunkCatalog, objectMapper, activity);
    }

    @Bean
    public TagMcpTools tagMcpTools(TagService tagService, ObjectMapper objectMapper, IndexActivityGuard activity) {
        return new TagMcpTools(tagService, objectMapper, activity);
    }

    @Bean
    public RetentionMcpTools retentionMcpTools(RetentionCleanupService cleanupService, ObjectMapper objectMapper) {
        return new RetentionMcpTools(cleanupService, objectMapper);
    }

    /**
     * 可选对话工具：仅当 {@code rag.chat.enabled=true} 时注册，默认工具数保持 23。
     *
     * @param chatService  条件装配的对话服务
     * @param objectMapper JSON 序列化器
     * @return rag_chat 工具
     */
    @Bean
    @ConditionalOnProperty(name = "rag.chat.enabled", havingValue = "true")
    public RagChatMcpTools ragChatMcpTools(ChatService chatService, ObjectMapper objectMapper) {
        return new RagChatMcpTools(chatService, objectMapper);
    }
}
