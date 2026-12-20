package com.smallrag.ragmcp.web;

import com.smallrag.ragmcp.config.WebProperties;
import com.smallrag.ragmcp.web.TokenRegistry.Kind;
import com.smallrag.ragmcp.web.TokenRegistry.TokenRecord;
import org.springframework.security.authentication.AuthenticationManager;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.Authentication;
import org.springframework.security.oauth2.jwt.BadJwtException;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.jwt.JwtException;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.security.Principal;
import java.time.Duration;
import java.time.Instant;
import java.util.List;

/**
 * 认证与令牌管理接口。
 *
 * <p>令牌模型：登录换取短效 access + 长效 refresh；refresh 一次性轮换；
 * 永久令牌（permanent）用于 MCP 等长期客户端，可创建、列出、撤销。
 * 所有令牌都是同一密钥签发的 JWT，服务端只登记 jti 与元数据，不保存令牌原文。
 *
 * @author zjk
 */
@RestController
@RequestMapping("/api/auth")
public class AuthController {

    private static final String DEFAULT_PERMANENT_NAME = "MCP 客户端";

    private final AuthenticationManager authenticationManager;
    private final JwtService jwtService;
    private final TokenRegistry tokenRegistry;
    private final WebProperties properties;

    /**
     * @param authenticationManager 登录认证管理器
     * @param jwtService             令牌服务
     * @param tokenRegistry          刷新 / 永久令牌登记表
     * @param properties             Web 配置（刷新令牌有效期）
     */
    public AuthController(AuthenticationManager authenticationManager, JwtService jwtService,
            TokenRegistry tokenRegistry, WebProperties properties) {
        this.authenticationManager = authenticationManager;
        this.jwtService = jwtService;
        this.tokenRegistry = tokenRegistry;
        this.properties = properties;
    }

    /**
     * 校验凭据并签发访问令牌 + 刷新令牌。
     *
     * @param request 用户名与密码
     * @return 令牌对
     */
    @PostMapping("/login")
    public TokenResponse login(@RequestBody LoginRequest request) {
        if (request == null || request.username() == null || request.username().isBlank()
                || request.password() == null || request.password().isEmpty()) {
            throw new IllegalArgumentException("username 与 password 不能为空");
        }
        Authentication authentication = authenticationManager.authenticate(
                new UsernamePasswordAuthenticationToken(request.username().trim(), request.password()));
        return issueTokenPair(authentication.getName());
    }

    /**
     * 用刷新令牌换一对新令牌：旧的刷新令牌立即撤销（一次性轮换）。
     *
     * @param request 刷新令牌
     * @return 新的令牌对
     */
    @PostMapping("/refresh")
    public TokenResponse refresh(@RequestBody RefreshRequest request) {
        if (request == null || request.refreshToken() == null || request.refreshToken().isBlank()) {
            throw new IllegalArgumentException("refreshToken 不能为空");
        }
        Jwt jwt = jwtService.decode(request.refreshToken());
        if (!JwtService.TYPE_REFRESH.equals(JwtService.type(jwt))) {
            throw new BadJwtException("不是刷新令牌");
        }
        TokenRecord record = tokenRegistry
                .findActive(jwt.getId(), Kind.REFRESH)
                .orElseThrow(() -> new BadJwtException("刷新令牌已失效，请重新登录"));
        tokenRegistry.revoke(record.id());
        return issueTokenPair(jwt.getSubject());
    }

    /**
     * 当前令牌对应的用户；无令牌或令牌无效时由安全入口返回 401。
     *
     * @param principal 已认证用户
     * @return 用户名
     */
    @GetMapping("/me")
    public UserView me(Principal principal) {
        return new UserView(principal.getName());
    }

    /**
     * 登出：撤销请求体里的刷新令牌（可省略），访问令牌无状态、短效，自然过期。
     *
     * @param request 可选的刷新令牌
     * @return 固定回执
     */
    @PostMapping("/logout")
    public LogoutResponse logout(@RequestBody(required = false) RefreshRequest request) {
        if (request != null && request.refreshToken() != null && !request.refreshToken().isBlank()) {
            try {
                Jwt jwt = jwtService.decode(request.refreshToken());
                tokenRegistry.revoke(jwt.getId());
            } catch (JwtException | IllegalArgumentException ignored) {
                // 令牌本身已无效：登出仍然成功
            }
        }
        return new LogoutResponse(true);
    }

    /**
     * 创建永久令牌：返回值中的令牌原文只出现这一次。
     *
     * @param request   名称（可省略）
     * @param principal 当前用户
     * @return 新令牌
     */
    @PostMapping("/tokens")
    public CreatedToken createToken(@RequestBody(required = false) CreateTokenRequest request,
            Principal principal) {
        String name = request == null || request.name() == null || request.name().isBlank()
                ? DEFAULT_PERMANENT_NAME
                : request.name().trim();
        TokenRecord record = tokenRegistry.create(Kind.PERMANENT, name, null);
        String token = jwtService.issuePermanent(principal.getName(), record.id());
        return new CreatedToken(record.id(), record.name(), record.createdAt().toString(), token);
    }

    /**
     * 列出刷新令牌与永久令牌（不含令牌原文）。
     *
     * @return 记录列表
     */
    @GetMapping("/tokens")
    public List<TokenView> tokens() {
        return tokenRegistry.list().stream().map(TokenView::of).toList();
    }

    /**
     * 撤销一条令牌：永久令牌立即失效，刷新令牌对应的登录无法再续期。
     *
     * @param id 记录 id
     * @return 是否确实撤销
     */
    @DeleteMapping("/tokens/{id}")
    public RevokeResponse revoke(@PathVariable("id") String id) {
        return new RevokeResponse(tokenRegistry.revoke(id));
    }

    private TokenResponse issueTokenPair(String username) {
        JwtService.IssuedToken access = jwtService.issueAccess(username);
        Duration refreshTtl = Duration.ofSeconds(properties.getRefreshTtlSeconds());
        TokenRecord refreshRecord = tokenRegistry.create(Kind.REFRESH, "登录会话", refreshTtl);
        JwtService.IssuedToken refresh = jwtService.issueRefresh(username, refreshRecord.id(), refreshTtl);
        return new TokenResponse(access.token(), refresh.token(), "Bearer",
                access.expiresAt().toString(), refresh.expiresAt().toString(), username);
    }

    /**
     * 登录请求。
     *
     * @param username 用户名
     * @param password 密码
     */
    public record LoginRequest(String username, String password) {
    }

    /**
     * 刷新 / 登出请求。
     *
     * @param refreshToken 刷新令牌
     */
    public record RefreshRequest(String refreshToken) {
    }

    /**
     * 创建永久令牌请求。
     *
     * @param name 展示名
     */
    public record CreateTokenRequest(String name) {
    }

    /**
     * 令牌对。
     *
     * @param accessToken      短效访问令牌
     * @param refreshToken     长效刷新令牌
     * @param tokenType        固定 {@code Bearer}
     * @param accessExpiresAt  访问令牌过期时间（ISO-8601）
     * @param refreshExpiresAt 刷新令牌过期时间（ISO-8601）
     * @param username         用户名
     */
    public record TokenResponse(String accessToken, String refreshToken, String tokenType,
            String accessExpiresAt, String refreshExpiresAt, String username) {
    }

    /**
     * 当前用户。
     *
     * @param username 用户名
     */
    public record UserView(String username) {
    }

    /**
     * 登出回执。
     *
     * @param loggedOut 固定 true
     */
    public record LogoutResponse(boolean loggedOut) {
    }

    /**
     * 新建的永久令牌。
     *
     * @param id        记录 id
     * @param name      展示名
     * @param createdAt 创建时间
     * @param token     令牌原文（只显示一次）
     */
    public record CreatedToken(String id, String name, String createdAt, String token) {
    }

    /**
     * 令牌记录视图（不含令牌原文）。
     *
     * @param id         记录 id
     * @param name       展示名
     * @param kind       {@code REFRESH} / {@code PERMANENT}
     * @param createdAt  创建时间
     * @param lastUsedAt 最近使用时间，可为 null
     * @param expiresAt  过期时间，永久令牌为 null
     */
    public record TokenView(String id, String name, String kind, String createdAt,
            String lastUsedAt, String expiresAt) {

        static TokenView of(TokenRecord record) {
            return new TokenView(record.id(), record.name(), record.kind().name(),
                    record.createdAt().toString(),
                    record.lastUsedAt() == null ? null : record.lastUsedAt().toString(),
                    record.expiresAt() == null ? null : record.expiresAt().toString());
        }
    }

    /**
     * 撤销回执。
     *
     * @param revoked 是否确实撤销
     */
    public record RevokeResponse(boolean revoked) {
    }
}
