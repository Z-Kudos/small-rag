package com.smallrag.ragmcp.web;

import com.nimbusds.jose.jwk.source.ImmutableSecret;
import org.springframework.security.oauth2.jose.jws.MacAlgorithm;
import org.springframework.security.oauth2.jwt.JwsHeader;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.jwt.JwtClaimsSet;
import org.springframework.security.oauth2.jwt.JwtDecoder;
import org.springframework.security.oauth2.jwt.JwtEncoder;
import org.springframework.security.oauth2.jwt.JwtEncoderParameters;
import org.springframework.security.oauth2.jwt.JwtValidators;
import org.springframework.security.oauth2.jwt.NimbusJwtDecoder;
import org.springframework.security.oauth2.jwt.NimbusJwtEncoder;

import javax.crypto.SecretKey;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;

/**
 * JWT 签发与校验（HMAC-SHA256）：Web API、WebSocket 与 MCP 共用同一枚令牌。
 *
 * <p>令牌只携带 subject（用户名）、签发时间与过期时间，并校验 issuer；无刷新令牌，
 * 过期后重新登录。密钥由 {@code SMALL_RAG_JWT_SECRET} 提供（至少 32 字节）。
 *
 * @author zjk
 */
public class JwtService {

    /**
     * 令牌签发者，同时用于校验。
     */
    static final String ISSUER = "small-rag";

    private final JwtEncoder encoder;
    private final JwtDecoder decoder;
    private final Duration ttl;
    private final Clock clock;

    /**
     * @param key HMAC 密钥（至少 256 位）
     * @param ttl 有效期
     */
    public JwtService(SecretKey key, Duration ttl) {
        this(key, ttl, Clock.systemUTC());
    }

    /**
     * 可注入时钟的构造器（测试过期时间用）。
     *
     * @param key   HMAC 密钥
     * @param ttl   有效期
     * @param clock 时钟
     */
    JwtService(SecretKey key, Duration ttl, Clock clock) {
        this.clock = clock;
        this.encoder = new NimbusJwtEncoder(new ImmutableSecret<>(key));
        NimbusJwtDecoder decoder = NimbusJwtDecoder.withSecretKey(key)
                .macAlgorithm(MacAlgorithm.HS256)
                .build();
        decoder.setJwtValidator(JwtValidators.createDefaultWithIssuer(ISSUER));
        this.decoder = decoder;
        this.ttl = ttl;
    }

    /**
     * 为已认证用户签发令牌。
     *
     * @param username 用户名
     * @return 令牌与过期时间
     */
    public IssuedToken issue(String username) {
        Instant now = Instant.now(clock);
        Instant expiresAt = now.plus(ttl);
        JwtClaimsSet claims = JwtClaimsSet.builder()
                .issuer(ISSUER)
                .subject(username)
                .issuedAt(now)
                .expiresAt(expiresAt)
                .build();
        JwsHeader header = JwsHeader.with(MacAlgorithm.HS256).build();
        String token = encoder.encode(JwtEncoderParameters.from(header, claims)).getTokenValue();
        return new IssuedToken(token, expiresAt);
    }

    /**
     * 校验并解析令牌（签名、issuer、过期时间）。
     *
     * @param token JWT
     * @return 解析后的令牌
     * @throws org.springframework.security.oauth2.jwt.JwtException 无效或已过期
     */
    public Jwt decode(String token) {
        return decoder.decode(token);
    }

    /**
     * 签发结果。
     *
     * @param token     令牌
     * @param expiresAt 过期时间
     */
    public record IssuedToken(String token, Instant expiresAt) {
    }
}
