package com.smallrag.ragmcp.web;

import org.springframework.security.web.csrf.CsrfToken;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.security.Principal;
import java.util.Map;

/**
 * 登录相关的浏览器端接口：登录/登出由 Spring Security 过滤器处理，
 * 这里只提供 CSRF 令牌与当前用户查询。
 *
 * @author zjk
 */
@RestController
@RequestMapping("/api/auth")
public class AuthController {

    /**
     * 读取（必要时生成）CSRF 令牌：Cookie {@code XSRF-TOKEN} 由仓库写入，
     * 前端把同一值放进 {@code X-XSRF-TOKEN} 请求头。
     *
     * @param token 当前请求的 CSRF 令牌
     * @return 令牌值与请求头名
     */
    @GetMapping("/csrf")
    public Map<String, String> csrf(CsrfToken token) {
        return Map.of("token", token.getToken(), "headerName", token.getHeaderName());
    }

    /**
     * 当前登录用户；未登录时由安全入口返回 401。
     *
     * @param principal 已认证用户
     * @return 用户名
     */
    @GetMapping("/me")
    public Map<String, String> me(Principal principal) {
        return Map.of("username", principal.getName());
    }
}
