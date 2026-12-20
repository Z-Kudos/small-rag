package com.smallrag.ragmcp.web;

import org.springframework.security.oauth2.jose.jws.MacAlgorithm;
import org.springframework.security.oauth2.jwt.JwsHeader;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.jwt.JwtClaimsSet;
import org.springframework.security.oauth2.jwt.JwtDecoder;
import org.springframework.security.oauth2.jwt.JwtEncoder;
import org.springframework.security.oauth2.jwt.JwtEncoderParameters;
import org.springframework.security.oauth2.jwt.JwtValidators;
import org.springframework.security.oauth2.jwt.BadJwtException;
import org.springframework.security.oauth2.jwt.JwtException;
import org.springframework.security.oauth2.jwt.NimbusJwtDecoder;
import org.springframework.security.oauth2.jwt.NimbusJwtEncoder;

import javax.crypto.SecretKey;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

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
 * <p>密钥轮换：可同时配置多枚密钥，签发只用当前密钥（JWS 头带 {@code kid}），
 * 校验接受全部已配置密钥。轮换时把新密钥设为当前、旧密钥放入 previous 列表，
 * 旧令牌在过期前仍然有效。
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
    /**
     * 每个 kid 一个校验器：按密钥逐个尝试（通常只有 1~2 枚）。
     */
    private final List<JwtDecoder> decoders;
    private final String currentKeyId;
    private final Duration accessTtl;
    private final Clock clock;

    /**
     * 单密钥构造器。
     *
     * @param key       HMAC 密钥（至少 256 位）
     * @param accessTtl 访问令牌有效期
     */
    public JwtService(SecretKey key, Duration accessTtl) {
        this(Map.of(keyId(key), key), keyId(key), accessTtl, Clock.systemUTC());
    }

    /**
     * 可注入时钟的单密钥构造器（测试过期时间用）。
     *
     * @param key       HMAC 密钥
     * @param accessTtl 访问令牌有效期
     * @param clock     时钟
     */
    JwtService(SecretKey key, Duration accessTtl, Clock clock) {
        this(Map.of(keyId(key), key), keyId(key), accessTtl, clock);
    }

    /**
     * 多密钥构造器：{@code keys} 按 kid 索引，{@code currentKeyId} 指定签发密钥。
     *
     * @param keys         kid → 密钥（含当前与历史密钥）
     * @param currentKeyId 当前签发密钥的 kid
     * @param accessTtl    访问令牌有效期
     */
    public JwtService(Map<String, SecretKey> keys, String currentKeyId, Duration accessTtl) {
        this(keys, currentKeyId, accessTtl, Clock.systemUTC());
    }

    /**
     * 多密钥构造器：{@code keys} 按 kid 索引，{@code currentKeyId} 指定签发密钥。
     *
     * @param keys         kid → 密钥（含当前与历史密钥）
     * @param currentKeyId 当前签发密钥的 kid
     * @param accessTtl    访问令牌有效期
     * @param clock        时钟
     */
    JwtService(Map<String, SecretKey> keys, String currentKeyId, Duration accessTtl, Clock clock) {
        if (!keys.containsKey(currentKeyId)) {
            throw new IllegalArgumentException("当前 JWT 密钥 id 不在密钥集合中: " + currentKeyId);
        }
        this.clock = clock;
        this.accessTtl = accessTtl;
        this.currentKeyId = currentKeyId;
        this.encoder = NimbusJwtEncoder.withSecretKey(keys.get(currentKeyId))
                .algorithm(MacAlgorithm.HS256)
                // kid 写进 JWS 头：轮换后能看出令牌由哪枚密钥签发
                .jwkPostProcessor(jwk -> jwk.keyID(currentKeyId))
                .build();
        List<JwtDecoder> decoders = new ArrayList<>();
        for (SecretKey key : keys.values()) {
            NimbusJwtDecoder decoder = NimbusJwtDecoder.withSecretKey(key)
                    .macAlgorithm(MacAlgorithm.HS256)
                    .build();
            decoder.setJwtValidator(JwtValidators.createDefaultWithIssuer(ISSUER));
            decoders.add(decoder);
        }
        this.decoders = List.copyOf(decoders);
    }

    /**
     * 密钥指纹：SHA-256 前 8 字节的十六进制，作为 JWS 的 {@code kid}。
     *
     * @param key 密钥
     * @return kid
     */
    public static String keyId(SecretKey key) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(key.getEncoded());
            return HexFormat.of().formatHex(digest, 0, 8);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("JDK 缺少 SHA-256", e);
        }
    }

    /**
     * @return 当前签发密钥的 kid（诊断用，不输出密钥）
     */
    public String currentKeyId() {
        return currentKeyId;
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
        JwsHeader header = JwsHeader.with(MacAlgorithm.HS256).header("kid", currentKeyId).build();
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
        JwtException last = null;
        for (JwtDecoder decoder : decoders) {
            try {
                return decoder.decode(token);
            } catch (JwtException e) {
                last = e;
            }
        }
        throw last != null ? last : new BadJwtException("没有配置 JWT 校验密钥");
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
     * 把“当前密钥 + 历史密钥”构造成 kid → 密钥表：当前密钥在前，历史密钥用于校验旧令牌。
     *
     * @param current  当前密钥，可为空（空时由调用方生成随机密钥）
     * @param previous 历史密钥（可为空列表），每项至少 32 字节
     * @return kid → 密钥（保持插入顺序）
     */
    public static Map<String, SecretKey> keyRing(String current, List<String> previous) {
        Map<String, SecretKey> keys = new LinkedHashMap<>();
        if (current != null && !current.isBlank()) {
            SecretKey key = hmacKey(current);
            keys.put(keyId(key), key);
        }
        if (previous != null) {
            for (String secret : previous) {
                if (secret == null || secret.isBlank()) {
                    continue;
                }
                SecretKey key = hmacKey(secret);
                keys.putIfAbsent(keyId(key), key);
            }
        }
        return keys;
    }

    /**
     * 把配置字符串转成 HMAC 密钥并校验长度。
     *
     * @param secret 配置的密钥
     * @return HMAC-SHA256 密钥
     */
    public static SecretKey hmacKey(String secret) {
        byte[] bytes = secret.getBytes(StandardCharsets.UTF_8);
        if (bytes.length < 32) {
            throw new IllegalStateException(
                    "JWT 密钥至少需要 32 字节（当前 " + bytes.length + "）；请检查 SMALL_RAG_JWT_SECRET / "
                            + "SMALL_RAG_JWT_PREVIOUS_SECRETS");
        }
        return new javax.crypto.spec.SecretKeySpec(bytes, "HmacSHA256");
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
