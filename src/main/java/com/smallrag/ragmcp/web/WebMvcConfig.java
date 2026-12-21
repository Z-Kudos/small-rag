package com.smallrag.ragmcp.web;

import org.springframework.context.annotation.Configuration;
import org.springframework.web.servlet.config.annotation.ViewControllerRegistry;
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer;

/**
 * SPA 路由回退：Vue Router 使用 history 模式，前端路由直接刷新时
 * 由后端转发到 {@code index.html}，由前端接管渲染。
 *
 * <p>只映射固定的前端路由；{@code /api/**}、{@code /mcp}、{@code /ws/**}
 * 与静态资源都不经过这里。
 *
 * @author zjk
 */
@Configuration(proxyBeanMethods = false)
public class WebMvcConfig implements WebMvcConfigurer {

    /**
     * 前端路由清单（新增页面时同步）。
     */
    private static final String[] SPA_ROUTES = {"/login", "/chat", "/wiki", "/chunks", "/config"};

    @Override
    public void addViewControllers(ViewControllerRegistry registry) {
        for (String route : SPA_ROUTES) {
            registry.addViewController(route).setViewName("forward:/index.html");
        }
    }
}
