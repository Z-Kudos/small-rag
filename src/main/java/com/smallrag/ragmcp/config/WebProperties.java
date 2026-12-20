package com.smallrag.ragmcp.config;

import jakarta.annotation.PostConstruct;
import lombok.Data;
import lombok.ToString;
import org.springframework.boot.context.properties.ConfigurationProperties;

import java.util.ArrayList;
import java.util.List;

/**
 * Web 控制台配置（{@code rag.web.*}）：单用户凭据、JWT 参数与令牌登记表位置。
 *
 * <p>这是单用户系统，只需要身份认证，不做权限模型：一个用户名 + 一个密码换一对
 * 短效访问令牌与长效刷新令牌，Web API、WebSocket 与 MCP 端点都校验访问令牌。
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
     * 轮换期间仍接受校验的历史密钥（env {@code SMALL_RAG_JWT_PREVIOUS_SECRETS}，逗号分隔）。
     * 新令牌只用当前密钥签发；旧密钥用于让已签发令牌在过期前继续有效。toString 不输出。
     */
    @ToString.Exclude
    private List<String> jwtPreviousSecrets = new ArrayList<>();

    /**
     * 访问令牌有效期（秒，env {@code SMALL_RAG_ACCESS_TTL_SECONDS}），默认 15 分钟。
     */
    private long accessTtlSeconds = 900;

    /**
     * 刷新令牌有效期（秒，env {@code SMALL_RAG_REFRESH_TTL_SECONDS}），默认 30 天。
     */
    private long refreshTtlSeconds = 2_592_000;

    /**
     * 登录失败限速：窗口内允许的失败次数（env {@code SMALL_RAG_LOGIN_MAX_FAILURES}），
     * 默认 5；{@code <= 0} 关闭限速。
     */
    private int loginMaxFailures = 5;

    /**
     * 登录失败限速的滑动窗口（秒，env {@code SMALL_RAG_LOGIN_WINDOW_SECONDS}），默认 15 分钟。
     */
    private long loginWindowSeconds = 900;

    /**
     * 刷新令牌 / 永久令牌登记表文件（env {@code SMALL_RAG_TOKEN_STORE_FILE}）。
     * 只保存令牌 id 与元数据，不保存令牌本身；容器内建议放在持久卷上。
     */
    private String tokenStoreFile = "./data/auth-tokens.json";

    /**
     * 绑定后立即校验：非法值应在启动时失败，而不是运行期表现为“令牌立刻过期”或文件写入失败。
     */
    @PostConstruct
    void validate() {
        if (accessTtlSeconds <= 0) {
            throw new IllegalStateException(
                    "rag.web.access-ttl-seconds 必须为正数（当前 " + accessTtlSeconds + "）");
        }
        if (refreshTtlSeconds <= 0) {
            throw new IllegalStateException(
                    "rag.web.refresh-ttl-seconds 必须为正数（当前 " + refreshTtlSeconds + "）");
        }
        if (tokenStoreFile == null || tokenStoreFile.isBlank()) {
            throw new IllegalStateException("rag.web.token-store-file 不能为空");
        }
        if (loginWindowSeconds <= 0) {
            throw new IllegalStateException(
                    "rag.web.login-window-seconds 必须为正数（当前 " + loginWindowSeconds + "）");
        }
    }
}
