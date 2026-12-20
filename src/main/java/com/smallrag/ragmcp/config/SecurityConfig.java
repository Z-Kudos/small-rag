package com.smallrag.ragmcp.config;

import com.smallrag.ragmcp.web.JwtAuthenticationFilter;
import com.smallrag.ragmcp.web.JwtService;
import com.smallrag.ragmcp.web.TokenRegistry;
import jakarta.servlet.http.HttpServletResponse;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.security.authentication.AuthenticationManager;
import org.springframework.security.authentication.ProviderManager;
import org.springframework.security.authentication.dao.DaoAuthenticationProvider;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.annotation.web.configuration.EnableWebSecurity;
import org.springframework.security.config.annotation.web.configurers.AbstractHttpConfigurer;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.core.userdetails.User;
import org.springframework.security.core.userdetails.UserDetailsService;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.security.provisioning.InMemoryUserDetailsManager;
import org.springframework.security.web.AuthenticationEntryPoint;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.authentication.UsernamePasswordAuthenticationFilter;
import tools.jackson.databind.ObjectMapper;

import javax.crypto.SecretKey;
import javax.crypto.spec.SecretKeySpec;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.security.SecureRandom;
import java.time.Duration;
import java.util.Map;

/**
 * 单用户 JWT 认证：Spring Security 无状态过滤器链，只做身份认证，不做权限管理。
 *
 * <p>登录 {@code POST /api/auth/login} 校验用户名/密码并签发 HMAC-SHA256 JWT；
 * Web API、WebSocket 与 MCP 端点（{@code /mcp}）都校验同一枚
 * {@code Authorization: Bearer} 令牌（WebSocket 握手用 {@code access_token} 查询参数）。
 * 无会话、无 Cookie，因此关闭 CSRF 与表单登录；未认证请求统一返回 401 JSON。
 *
 * @author zjk
 */
@Slf4j
@Configuration(proxyBeanMethods = false)
@EnableWebSecurity
@EnableConfigurationProperties(WebProperties.class)
public class SecurityConfig {

    /**
     * 未配置密码时生成的一次性密码字节数。
     */
    private static final int GENERATED_PASSWORD_BYTES = 18;

    /**
     * HMAC-SHA256 要求的最小密钥长度（字节）。
     */
    private static final int MIN_JWT_SECRET_BYTES = 32;

    /**
     * 无状态认证过滤器链。
     *
     * @param http         HttpSecurity
     * @param jwtService   令牌服务
     * @param mapper       JSON 序列化（401 响应）
     * @return 过滤器链
     * @throws Exception 配置失败
     */
    @Bean
    SecurityFilterChain securityFilterChain(HttpSecurity http, JwtService jwtService,
            TokenRegistry tokenRegistry, ObjectMapper mapper) throws Exception {
        http
                // 无 Cookie 会话：Bearer 令牌不会被浏览器自动携带，不存在 CSRF 面
                .csrf(AbstractHttpConfigurer::disable)
                .formLogin(AbstractHttpConfigurer::disable)
                .httpBasic(AbstractHttpConfigurer::disable)
                .logout(AbstractHttpConfigurer::disable)
                .sessionManagement(session -> session.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
                .authorizeHttpRequests(auth -> auth
                        .requestMatchers("/api/auth/login", "/api/auth/refresh", "/actuator/health", "/error").permitAll()
                        // SPA 壳与静态资源公开；数据接口与 MCP 端点都需要 JWT
                        .requestMatchers("/", "/index.html", "/assets/**", "/favicon.*",
                                "/login", "/chat", "/wiki", "/config").permitAll()
                        .requestMatchers("/api/**", "/mcp", "/mcp/**", "/ws/**").authenticated()
                        .anyRequest().permitAll())
                .exceptionHandling(handling -> handling.authenticationEntryPoint(entryPoint(mapper)))
                .addFilterBefore(new JwtAuthenticationFilter(jwtService, tokenRegistry),
                        UsernamePasswordAuthenticationFilter.class);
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
     * 登录用的认证管理器（用户名/密码 → 认证结果）。
     *
     * @param userDetailsService 单用户
     * @param passwordEncoder    密码编码器
     * @return 认证管理器
     */
    @Bean
    AuthenticationManager authenticationManager(UserDetailsService userDetailsService,
            PasswordEncoder passwordEncoder) {
        DaoAuthenticationProvider provider = new DaoAuthenticationProvider(userDetailsService);
        provider.setPasswordEncoder(passwordEncoder);
        return new ProviderManager(provider);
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

    /**
     * JWT 服务：密钥来自配置，空白时生成随机密钥（重启后旧令牌失效）。
     *
     * @param properties Web 配置
     * @return 令牌服务
     */
    @Bean
    JwtService jwtService(WebProperties properties) {
        String configured = properties.getJwtSecret();
        SecretKey key;
        if (configured == null || configured.isBlank()) {
            byte[] random = new byte[MIN_JWT_SECRET_BYTES];
            new SecureRandom().nextBytes(random);
            key = new SecretKeySpec(random, "HmacSHA256");
            log.warn("SMALL_RAG_JWT_SECRET 未设置，已生成本次启动的随机 JWT 密钥（重启后旧令牌失效）");
        } else {
            byte[] secret = configured.getBytes(StandardCharsets.UTF_8);
            if (secret.length < MIN_JWT_SECRET_BYTES) {
                throw new IllegalStateException("SMALL_RAG_JWT_SECRET 至少需要 " + MIN_JWT_SECRET_BYTES
                        + " 字节（当前 " + secret.length + "）");
            }
            key = new SecretKeySpec(secret, "HmacSHA256");
        }
        return new JwtService(key, Duration.ofSeconds(properties.getAccessTtlSeconds()));
    }

    /**
     * 刷新令牌与永久令牌登记表：持久化到单个 JSON 文件，重启后仍有效。
     *
     * @param properties   Web 配置
     * @param objectMapper JSON 序列化
     * @return 登记表
     */
    @Bean
    TokenRegistry tokenRegistry(WebProperties properties, ObjectMapper objectMapper) {
        return new TokenRegistry(Path.of(properties.getTokenStoreFile()), objectMapper);
    }

    private static String generatePassword() {
        byte[] bytes = new byte[GENERATED_PASSWORD_BYTES];
        new SecureRandom().nextBytes(bytes);
        return java.util.Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
    }

    /**
     * 未认证入口：401 JSON，并带 {@code WWW-Authenticate: Bearer}（MCP 客户端据此识别认证方式）。
     */
    private static AuthenticationEntryPoint entryPoint(ObjectMapper mapper) {
        return (request, response, exception) -> {
            response.setStatus(HttpServletResponse.SC_UNAUTHORIZED);
            response.setHeader(HttpHeaders.WWW_AUTHENTICATE, "Bearer");
            response.setContentType(MediaType.APPLICATION_JSON_VALUE);
            response.setCharacterEncoding("UTF-8");
            writeJson(response, mapper, Map.of("error", "未登录或令牌已过期"));
        };
    }

    private static void writeJson(HttpServletResponse response, ObjectMapper mapper,
            Map<String, ?> body) throws IOException {
        mapper.writeValue(response.getWriter(), body);
    }
}
