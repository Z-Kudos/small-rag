package com.smallrag.ragmcp.web;

import org.springframework.security.authentication.AuthenticationManager;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.security.Principal;
import java.util.Map;

/**
 * 登录接口：用户名/密码换 JWT，之后所有受保护端点（含 MCP）都用
 * {@code Authorization: Bearer <token>} 访问。
 *
 * <p>无状态：服务端不保存令牌，登出只是客户端丢弃；令牌过期后重新登录。
 *
 * @author zjk
 */
@RestController
@RequestMapping("/api/auth")
public class AuthController {

    private final AuthenticationManager authenticationManager;
    private final JwtService jwtService;

    /**
     * @param authenticationManager 登录认证管理器
     * @param jwtService             令牌服务
     */
    public AuthController(AuthenticationManager authenticationManager, JwtService jwtService) {
        this.authenticationManager = authenticationManager;
        this.jwtService = jwtService;
    }

    /**
     * 校验凭据并签发 JWT。
     *
     * @param request 用户名与密码
     * @return 令牌、类型、过期时间与用户名
     */
    @PostMapping("/login")
    public LoginResponse login(@RequestBody LoginRequest request) {
        if (request == null || request.username() == null || request.username().isBlank()
                || request.password() == null || request.password().isEmpty()) {
            throw new IllegalArgumentException("username 与 password 不能为空");
        }
        Authentication authentication = authenticationManager.authenticate(
                new UsernamePasswordAuthenticationToken(request.username().trim(), request.password()));
        JwtService.IssuedToken issued = jwtService.issue(authentication.getName());
        return new LoginResponse(issued.token(), "Bearer", issued.expiresAt().toString(),
                authentication.getName());
    }

    /**
     * 当前令牌对应的用户；无令牌或令牌无效时由安全入口返回 401。
     *
     * @param principal 已认证用户
     * @return 用户名
     */
    @GetMapping("/me")
    public Map<String, String> me(Principal principal) {
        return Map.of("username", principal.getName());
    }

    /**
     * 无状态登出：服务端不保存令牌，客户端丢弃即可；保留接口让前端有一致的调用点。
     *
     * @return 固定回执
     */
    @PostMapping("/logout")
    public Map<String, Boolean> logout() {
        return Map.of("loggedOut", true);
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
     * 登录响应。
     *
     * @param token      JWT
     * @param tokenType  固定 {@code Bearer}
     * @param expiresAt  过期时间（ISO-8601）
     * @param username   用户名
     */
    public record LoginResponse(String token, String tokenType, String expiresAt, String username) {
    }
}
