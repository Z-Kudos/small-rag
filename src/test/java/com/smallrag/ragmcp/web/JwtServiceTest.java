package com.smallrag.ragmcp.web;

import org.junit.jupiter.api.Test;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.jwt.JwtException;

import javax.crypto.SecretKey;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.LinkedHashMap;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * JWT 签发与校验：令牌类型、subject、过期、篡改与错误密钥。
 *
 * @author zjk
 */
class JwtServiceTest {

    private static final SecretKey KEY = key("0123456789abcdef0123456789abcdef");
    private static final SecretKey OTHER_KEY = key("fedcba9876543210fedcba9876543210");

    private static SecretKey key(String secret) {
        return new SecretKeySpec(secret.getBytes(StandardCharsets.UTF_8), "HmacSHA256");
    }

    private static JwtService service(Duration accessTtl) {
        return new JwtService(KEY, accessTtl);
    }

    @Test
    void issuesAccessTokenWithTypeAndExpiry() {
        JwtService service = service(Duration.ofMinutes(15));

        JwtService.IssuedToken issued = service.issueAccess("alice");
        Jwt jwt = service.decode(issued.token());

        assertThat(jwt.getSubject()).isEqualTo("alice");
        assertThat(JwtService.type(jwt)).isEqualTo(JwtService.TYPE_ACCESS);
        assertThat(jwt.getExpiresAt()).isNotNull();
        assertThat(JwtService.isApiToken(jwt)).isTrue();
        assertThat(issued.expiresAt()).isAfter(Instant.now());
    }

    @Test
    void issuesRefreshTokenWithId() {
        JwtService service = service(Duration.ofMinutes(15));

        String token = service.issueRefresh("alice", "token-id", Duration.ofDays(30)).token();
        Jwt jwt = service.decode(token);

        assertThat(JwtService.type(jwt)).isEqualTo(JwtService.TYPE_REFRESH);
        assertThat(jwt.getId()).isEqualTo("token-id");
        // 刷新令牌不能直接访问业务端点
        assertThat(JwtService.isApiToken(jwt)).isFalse();
    }

    @Test
    void issuesPermanentTokenWithoutExpiry() {
        JwtService service = service(Duration.ofMinutes(15));

        String token = service.issuePermanent("alice", "permanent-id");
        Jwt jwt = service.decode(token);

        assertThat(JwtService.type(jwt)).isEqualTo(JwtService.TYPE_PERMANENT);
        assertThat(jwt.getId()).isEqualTo("permanent-id");
        assertThat(jwt.getExpiresAt()).isNull();
        assertThat(JwtService.isApiToken(jwt)).isTrue();
    }

    @Test
    void verifiesTokensSignedWithPreviousKeysDuringRotation() {
        JwtService oldIssuer = new JwtService(
                Map.of(JwtService.keyId(KEY), KEY), JwtService.keyId(KEY), Duration.ofMinutes(5));
        String oldToken = oldIssuer.issueAccess("alice").token();

        // 轮换：新密钥负责签发，旧密钥仍在密钥环里用于校验
        Map<String, SecretKey> ring = new LinkedHashMap<>();
        ring.put(JwtService.keyId(OTHER_KEY), OTHER_KEY);
        ring.put(JwtService.keyId(KEY), KEY);
        JwtService rotated = new JwtService(ring, JwtService.keyId(OTHER_KEY), Duration.ofMinutes(5));

        assertThat(rotated.decode(oldToken).getSubject()).isEqualTo("alice");
        Jwt fresh = rotated.decode(rotated.issueAccess("alice").token());
        assertThat(fresh.getHeaders()).containsEntry("kid", JwtService.keyId(OTHER_KEY));

        // 旧密钥移出密钥环后，旧令牌不再被接受
        JwtService onlyNew = new JwtService(
                Map.of(JwtService.keyId(OTHER_KEY), OTHER_KEY), JwtService.keyId(OTHER_KEY),
                Duration.ofMinutes(5));
        assertThatThrownBy(() -> onlyNew.decode(oldToken)).isInstanceOf(JwtException.class);
    }

    @Test
    void rejectsTamperedToken() {
        JwtService service = service(Duration.ofMinutes(5));
        String token = service.issueAccess("alice").token();
        char last = token.charAt(token.length() - 1);
        String tampered = token.substring(0, token.length() - 1) + (last == 'A' ? 'B' : 'A');

        assertThatThrownBy(() -> service.decode(tampered)).isInstanceOf(JwtException.class);
    }

    @Test
    void rejectsTokenSignedWithAnotherKey() {
        JwtService issuer = new JwtService(OTHER_KEY, Duration.ofMinutes(5));
        JwtService verifier = service(Duration.ofMinutes(5));

        String token = issuer.issueAccess("alice").token();

        assertThatThrownBy(() -> verifier.decode(token)).isInstanceOf(JwtException.class);
    }

    @Test
    void rejectsExpiredAccessToken() {
        // 两小时前签发、有效期 5 分钟：已过期（远超默认 60s 时钟容差）
        Clock past = Clock.fixed(Instant.now().minus(Duration.ofHours(2)), ZoneOffset.UTC);
        JwtService service = new JwtService(KEY, Duration.ofMinutes(5), past);

        String token = service.issueAccess("alice").token();

        assertThatThrownBy(() -> service.decode(token)).isInstanceOf(JwtException.class);
    }
}
