package com.smallrag.ragmcp.config;

import lombok.Data;
import lombok.ToString;
import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * Web 控制台配置（{@code rag.web.*}）：单用户凭据与 JWT 令牌参数。
 *
 * <p>这是单用户系统，只需要身份认证，不做权限模型：一个用户名 + 一个密码换一枚 JWT，
 * Web API、WebSocket 与 MCP 端点都校验同一枚令牌。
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
     * JWT HMAC 签名密钥（env {@code SMALL_RAG_JWT_SECRET}），至少 32 字节。
     * 空白时启动生成随机密钥并打印告警：重启后旧令牌全部失效。toString 不输出。
     */
    @ToString.Exclude
    private String jwtSecret = "";

    /**
     * JWT 有效期（秒，env {@code SMALL_RAG_JWT_TTL_SECONDS}），默认 12 小时。
     */
    private long jwtTtlSeconds = 43_200;
}
