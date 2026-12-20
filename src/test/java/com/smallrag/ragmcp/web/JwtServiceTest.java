package com.smallrag.ragmcp.web;

import org.junit.jupiter.api.Test;
import org.springframework.security.oauth2.jwt.JwtException;

import javax.crypto.SecretKey;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * JWT 签发与校验：subject、过期、篡改与错误密钥。
 *
 * @author zjk
 */
class JwtServiceTest {

    private static final SecretKey KEY = key("0123456789abcdef0123456789abcdef");
    private static final SecretKey OTHER_KEY = key("fedcba9876543210fedcba9876543210");

    private static SecretKey key(String secret) {
        return new SecretKeySpec(secret.getBytes(StandardCharsets.UTF_8), "HmacSHA256");
    }

    @Test
    void issuesAndDecodesSubject() {
        JwtService service = new JwtService(KEY, Duration.ofMinutes(5));

        JwtService.IssuedToken issued = service.issue("alice");

        assertThat(service.decode(issued.token()).getSubject()).isEqualTo("alice");
        assertThat(issued.expiresAt()).isAfter(java.time.Instant.now());
    }

    @Test
    void rejectsTamperedToken() {
        JwtService service = new JwtService(KEY, Duration.ofMinutes(5));
        String token = service.issue("alice").token();
        char last = token.charAt(token.length() - 1);
        String tampered = token.substring(0, token.length() - 1) + (last == 'A' ? 'B' : 'A');

        assertThatThrownBy(() -> service.decode(tampered)).isInstanceOf(JwtException.class);
    }

    @Test
    void rejectsTokenSignedWithAnotherKey() {
        JwtService issuer = new JwtService(OTHER_KEY, Duration.ofMinutes(5));
        JwtService verifier = new JwtService(KEY, Duration.ofMinutes(5));

        String token = issuer.issue("alice").token();

        assertThatThrownBy(() -> verifier.decode(token)).isInstanceOf(JwtException.class);
    }

    @Test
    void rejectsExpiredToken() {
        // 两小时前签发、有效期 5 分钟：已过期（远超默认 60s 时钟容差）
        Clock past = Clock.fixed(Instant.now().minus(Duration.ofHours(2)), ZoneOffset.UTC);
        JwtService service = new JwtService(KEY, Duration.ofMinutes(5), past);

        String token = service.issue("alice").token();

        assertThatThrownBy(() -> service.decode(token)).isInstanceOf(JwtException.class);
    }
}
