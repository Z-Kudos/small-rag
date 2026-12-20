package com.smallrag.ragmcp.web;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.http.HttpHeaders;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.jwt.JwtException;
import org.springframework.security.web.authentication.WebAuthenticationDetailsSource;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;
import java.util.List;

/**
 * Bearer JWT 认证过滤器：从 {@code Authorization: Bearer <token>} 解析并校验令牌，
 * 成功时写入 SecurityContext。
 *
 * <p>浏览器 WebSocket 握手无法自定义请求头，因此仅 {@code /ws/**} 额外接受
 * {@code access_token} 查询参数；其余端点只认 Authorization 头。
 * 无效令牌不直接报错，而是保持匿名，由安全入口统一返回 401。
 *
 * @author zjk
 */
public class JwtAuthenticationFilter extends OncePerRequestFilter {

    private static final String BEARER_PREFIX = "Bearer ";
    private static final String WS_PREFIX = "/ws/";
    private static final String ACCESS_TOKEN_PARAM = "access_token";

    private final JwtService jwtService;

    /**
     * @param jwtService 令牌服务
     */
    public JwtAuthenticationFilter(JwtService jwtService) {
        this.jwtService = jwtService;
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response,
            FilterChain filterChain) throws ServletException, IOException {
        String token = resolveToken(request);
        if (token != null && SecurityContextHolder.getContext().getAuthentication() == null) {
            try {
                Jwt jwt = jwtService.decode(token);
                UsernamePasswordAuthenticationToken authentication = new UsernamePasswordAuthenticationToken(
                        jwt.getSubject(), null, List.of(new SimpleGrantedAuthority("ROLE_USER")));
                authentication.setDetails(new WebAuthenticationDetailsSource().buildDetails(request));
                SecurityContextHolder.getContext().setAuthentication(authentication);
            } catch (JwtException | IllegalArgumentException e) {
                // 无效/过期令牌：保持匿名，由入口点返回 401
                SecurityContextHolder.clearContext();
            }
        }
        filterChain.doFilter(request, response);
    }

    private static String resolveToken(HttpServletRequest request) {
        String header = request.getHeader(HttpHeaders.AUTHORIZATION);
        if (header != null && header.startsWith(BEARER_PREFIX)) {
            String token = header.substring(BEARER_PREFIX.length()).trim();
            return token.isEmpty() ? null : token;
        }
        String path = request.getRequestURI();
        if (path != null && path.startsWith(WS_PREFIX)) {
            String token = request.getParameter(ACCESS_TOKEN_PARAM);
            return token == null || token.isBlank() ? null : token.trim();
        }
        return null;
    }
}
