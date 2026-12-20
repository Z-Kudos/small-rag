package com.smallrag.ragmcp.config;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.MediaType;
import org.springframework.security.config.Customizer;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.annotation.web.configuration.EnableWebSecurity;
import org.springframework.security.core.userdetails.User;
import org.springframework.security.core.userdetails.UserDetailsService;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.security.provisioning.InMemoryUserDetailsManager;
import org.springframework.security.web.AuthenticationEntryPoint;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.authentication.AuthenticationFailureHandler;
import org.springframework.security.web.authentication.AuthenticationSuccessHandler;
import org.springframework.security.web.csrf.CookieCsrfTokenRepository;
import org.springframework.security.web.csrf.CsrfTokenRequestAttributeHandler;
import org.springframework.security.web.authentication.logout.LogoutSuccessHandler;
import tools.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.security.SecureRandom;
import java.util.Base64;
import java.util.Map;

/**
 * 单用户密码登录：Spring Security 会话认证，只做身份认证，不做权限管理。
 *
 * <p>浏览器端走表单登录（{@code POST /api/auth/login}）并持有会话 Cookie；
 * API 客户端也可用 HTTP Basic。CSRF 采用 Cookie 仓库（{@code XSRF-TOKEN}，
 * 前端把它回填到 {@code X-XSRF-TOKEN} 头），MCP 端点豁免（客户端不带 CSRF）。
 * MCP 端点默认不要求登录，{@code rag.web.protect-mcp=true} 时可改为需要认证。
 * WebSocket 握手复用同一会话，由握手拦截器校验登录状态。
 *
 * @author zjk
 */
@Slf4j
@Configuration(proxyBeanMethods = false)
@EnableWebSecurity
@EnableConfigurationProperties(WebProperties.class)
public class SecurityConfig {

    /**
     * 未配置密码时生成的一次性密码长度（Base64url 字符数）。
     */
    private static final int GENERATED_PASSWORD_BYTES = 18;

    private static final String CSRF_HEADER = "X-XSRF-TOKEN";

    /**
     * 认证过滤器链。
     *
     * @param http       HttpSecurity
     * @param properties Web 配置
     * @param mapper     JSON 序列化（登录/登出/未认证响应）
     * @return 过滤器链
     * @throws Exception 配置失败
     */
    @Bean
    SecurityFilterChain securityFilterChain(HttpSecurity http, WebProperties properties,
            ObjectMapper mapper) throws Exception {
        CookieCsrfTokenRepository csrfRepository = CookieCsrfTokenRepository.withHttpOnlyFalse();
        csrfRepository.setHeaderName(CSRF_HEADER);
        // 使用原始 token：Cookie 中的值可直接作为请求头回传（默认 XOR 处理器需要额外解码）
        CsrfTokenRequestAttributeHandler csrfHandler = new CsrfTokenRequestAttributeHandler();

        http
                .csrf(csrf -> csrf
                        .csrfTokenRepository(csrfRepository)
                        .csrfTokenRequestHandler(csrfHandler)
                        // MCP 客户端不走浏览器，没有 CSRF 令牌；WebSocket 握手是 GET，不需要令牌
                        .ignoringRequestMatchers("/mcp", "/mcp/**"))
                .authorizeHttpRequests(auth -> {
                    auth.requestMatchers("/api/auth/csrf", "/actuator/health", "/error").permitAll()
                            // SPA 壳与静态资源公开；数据接口在 /api/** 下另行保护
                            .requestMatchers("/", "/index.html", "/assets/**", "/favicon.*",
                                    "/login", "/chat", "/wiki", "/config").permitAll()
                            // 握手本身放行，ChatWebSocketHandler 在握手阶段校验登录
                            .requestMatchers("/ws/**").permitAll();
                    if (!properties.isProtectMcp()) {
                        auth.requestMatchers("/mcp", "/mcp/**").permitAll();
                    }
                    auth.requestMatchers("/api/**").authenticated()
                            .anyRequest().permitAll();
                })
                .formLogin(form -> form
                        .loginPage("/login")
                        .loginProcessingUrl("/api/auth/login")
                        .successHandler(loginSuccess(mapper))
                        .failureHandler(loginFailure(mapper))
                        .permitAll())
                .logout(logout -> logout
                        .logoutUrl("/api/auth/logout")
                        .logoutSuccessHandler(logoutSuccess(mapper)))
                .exceptionHandling(handling -> handling.authenticationEntryPoint(entryPoint(mapper)))
                .httpBasic(Customizer.withDefaults());
        return http.build();
    }

    /**
     * 单用户内存认证：BCrypt 存储密码，未配置时生成一次性随机密码。
     *
     * @param properties Web 配置
     * @return 单用户详情服务
     */
    @Bean
    UserDetailsService userDetailsService(WebProperties properties) {
        String password = properties.getPassword();
        if (password == null || password.isBlank()) {
            password = generatePassword();
            log.warn("SMALL_RAG_PASSWORD 未设置，已生成本次启动的随机登录密码: {}（重启失效）", password);
        }
        String username = properties.getUsername() == null || properties.getUsername().isBlank()
                ? "admin"
                : properties.getUsername().trim();
        return new InMemoryUserDetailsManager(User.withUsername(username)
                .password(passwordEncoder().encode(password))
                .roles("USER")
                .build());
    }

    /**
     * 密码编码器：BCrypt（自带随机盐）。
     *
     * @return BCrypt 编码器
     */
    @Bean
    PasswordEncoder passwordEncoder() {
        return new BCryptPasswordEncoder();
    }

    private static String generatePassword() {
        byte[] bytes = new byte[GENERATED_PASSWORD_BYTES];
        new SecureRandom().nextBytes(bytes);
        return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
    }

    private static AuthenticationSuccessHandler loginSuccess(ObjectMapper mapper) {
        return (request, response, authentication) ->
                writeJson(response, HttpServletResponse.SC_OK, mapper, Map.of("username", authentication.getName()));
    }

    private static AuthenticationFailureHandler loginFailure(ObjectMapper mapper) {
        return (request, response, exception) ->
                writeJson(response, HttpServletResponse.SC_UNAUTHORIZED, mapper, Map.of("error", "用户名或密码错误"));
    }

    private static LogoutSuccessHandler logoutSuccess(ObjectMapper mapper) {
        return (request, response, authentication) ->
                writeJson(response, HttpServletResponse.SC_OK, mapper, Map.of("loggedOut", true));
    }

    /**
     * 未认证入口：API / WebSocket 返回 401 JSON，页面请求跳转登录页。
     */
    private static AuthenticationEntryPoint entryPoint(ObjectMapper mapper) {
        return (request, response, exception) -> {
            if (isApiRequest(request)) {
                writeJson(response, HttpServletResponse.SC_UNAUTHORIZED, mapper,
                        Map.of("error", "未登录或会话已过期"));
            } else {
                response.sendRedirect("/login");
            }
        };
    }

    private static boolean isApiRequest(HttpServletRequest request) {
        String path = request.getRequestURI();
        if (path != null && (path.startsWith("/api/") || path.startsWith("/ws/"))) {
            return true;
        }
        String accept = request.getHeader("Accept");
        return accept != null && accept.contains(MediaType.APPLICATION_JSON_VALUE);
    }

    private static void writeJson(HttpServletResponse response, int status, ObjectMapper mapper,
            Map<String, ?> body) throws IOException {
        response.setStatus(status);
        response.setContentType(MediaType.APPLICATION_JSON_VALUE);
        response.setCharacterEncoding("UTF-8");
        mapper.writeValue(response.getWriter(), body);
    }
}
