package com.smallrag.ragmcp.config;

import lombok.Data;
import lombok.ToString;
import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * Web 控制台配置（{@code rag.web.*}）：单用户登录与 MCP 端点保护开关。
 *
 * <p>这是单用户系统，只需要身份认证，不做权限模型：一个用户名 + 一个密码，
 * 登录后获得会话，所有 API 一视同仁。
 *
 * @author zjk
 */
@Data
@ConfigurationProperties(prefix = "rag.web")
public class WebProperties {

    /**
     * 登录用户名（env {@code SMALL_RAG_USERNAME}）。
     */
    private String username = "admin";

    /**
     * 登录密码（env {@code SMALL_RAG_PASSWORD}）。空白时启动生成一次性随机密码并打印到日志，
     * 重启即失效；生产部署必须显式设置。toString 不输出。
     */
    @ToString.Exclude
    private String password = "";

    /**
     * 是否要求 MCP 端点（{@code /mcp}）也登录。默认关闭以保持既有 MCP 客户端兼容；
     * 开启后 MCP 客户端需带 HTTP Basic 凭据。
     */
    private boolean protectMcp = false;
}
