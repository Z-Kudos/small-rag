package com.smallrag.ragmcp.config;

import com.smallrag.ragmcp.rag.archive.DocumentArchive;
import com.smallrag.ragmcp.rag.wiki.WikiService;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * Web 控制台业务服务装配：Wiki 页面服务以归档目录为唯一数据源。
 *
 * @author zjk
 */
@Configuration(proxyBeanMethods = false)
public class WebConfig {

    /**
     * @param archive 文档归档
     * @return Wiki 页面服务
     */
    @Bean
    public WikiService wikiService(DocumentArchive archive) {
        return new WikiService(archive);
    }
}
