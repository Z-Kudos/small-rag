package com.smallrag.ragmcp.web;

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
 * JWT 签发与校验（HMAC-SHA256）：Web API、WebSocket 与 MCP 共用同一套令牌。
 *
 * <p>三种令牌由 {@code typ} 声明区分：
 * <ul>
 *   <li>{@code access}：短效（默认 15 分钟），无状态校验，用于日常 API/对话。</li>
 *   <li>{@code refresh}：长效（默认 30 天），带 {@code jti}，由 {@link TokenRegistry}
 *       登记并在刷新时一次性轮换，可撤销。</li>
 *   <li>{@code permanent}：不过期，带 {@code jti}，用于 MCP 等长期客户端，可撤销。</li>
 * </ul>
 * 只有 access / permanent 能访问业务端点；refresh 只能换新令牌。
 *
 * @author zjk
 */
public class JwtService {

    /**
     * 令牌签发者，同时用于校验。
     */
    static final String ISSUER = "small-rag";

    /**
     * 令牌用途声明名。
     */
    public static final String TYPE_CLAIM = "typ";

    public static final String TYPE_ACCESS = "access";
    public static final String TYPE_REFRESH = "refresh";
    public static final String TYPE_PERMANENT = "permanent";

    private final JwtEncoder encoder;
    private final JwtDecoder decoder;
    private final Duration accessTtl;
    private final Clock clock;

    /**
     * @param key       HMAC 密钥（至少 256 位）
     * @param accessTtl 访问令牌有效期
     */
    public JwtService(SecretKey key, Duration accessTtl) {
        this(key, accessTtl, Clock.systemUTC());
    }

    /**
     * 可注入时钟的构造器（测试过期时间用）。
     *
     * @param key       HMAC 密钥
     * @param accessTtl 访问令牌有效期
     * @param clock     时钟
     */
    JwtService(SecretKey key, Duration accessTtl, Clock clock) {
        this.clock = clock;
        this.accessTtl = accessTtl;
        this.encoder = new NimbusJwtEncoder(new com.nimbusds.jose.jwk.source.ImmutableSecret<>(key));
        NimbusJwtDecoder decoder = NimbusJwtDecoder.withSecretKey(key)
                .macAlgorithm(MacAlgorithm.HS256)
                .build();
        decoder.setJwtValidator(JwtValidators.createDefaultWithIssuer(ISSUER));
        this.decoder = decoder;
    }

    /**
     * 签发短效访问令牌。
     *
     * @param username 用户名
     * @return 令牌与过期时间
     */
    public IssuedToken issueAccess(String username) {
        return issue(username, TYPE_ACCESS, null, accessTtl);
    }

    /**
     * 签发刷新令牌（需要在登记表中先创建对应记录）。
     *
     * @param username 用户名
     * @param tokenId  登记记录 id（写入 jti）
     * @param ttl      有效期
     * @return 令牌与过期时间
     */
    public IssuedToken issueRefresh(String username, String tokenId, Duration ttl) {
        return issue(username, TYPE_REFRESH, tokenId, ttl);
    }

    /**
     * 签发永久令牌（不过期，需要在登记表中先创建对应记录）。
     *
     * @param username 用户名
     * @param tokenId  登记记录 id（写入 jti）
     * @return 令牌
     */
    public String issuePermanent(String username, String tokenId) {
        return issue(username, TYPE_PERMANENT, tokenId, null).token();
    }

    private IssuedToken issue(String username, String type, String tokenId, Duration ttl) {
        Instant now = Instant.now(clock);
        Instant expiresAt = ttl == null ? null : now.plus(ttl);
        JwtClaimsSet.Builder claims = JwtClaimsSet.builder()
                .issuer(ISSUER)
                .subject(username)
                .issuedAt(now)
                .claim(TYPE_CLAIM, type);
        if (tokenId != null) {
            claims.id(tokenId);
        }
        if (expiresAt != null) {
            claims.expiresAt(expiresAt);
        }
        JwsHeader header = JwsHeader.with(MacAlgorithm.HS256).build();
        String token = encoder.encode(JwtEncoderParameters.from(header, claims.build())).getTokenValue();
        return new IssuedToken(token, expiresAt);
    }

    /**
     * 校验并解析令牌（签名、issuer、过期时间；永久令牌无 exp）。
     *
     * @param token JWT
     * @return 解析后的令牌
     * @throws org.springframework.security.oauth2.jwt.JwtException 无效或已过期
     */
    public Jwt decode(String token) {
        return decoder.decode(token);
    }

    /**
     * @param jwt 令牌
     * @return {@code typ} 声明值，可能为 null
     */
    public static String type(Jwt jwt) {
        return jwt.getClaimAsString(TYPE_CLAIM);
    }

    /**
     * @param jwt 令牌
     * @return 是否可用于访问业务端点（access / permanent）
     */
    public static boolean isApiToken(Jwt jwt) {
        String type = type(jwt);
        return TYPE_ACCESS.equals(type) || TYPE_PERMANENT.equals(type);
    }

    /**
     * 签发结果。
     *
     * @param token     令牌
     * @param expiresAt 过期时间；永久令牌为 null
     */
    public record IssuedToken(String token, Instant expiresAt) {
    }
}
