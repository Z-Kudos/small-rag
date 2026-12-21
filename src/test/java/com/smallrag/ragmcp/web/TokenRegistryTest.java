package com.smallrag.ragmcp.web;

import com.smallrag.ragmcp.web.TokenRegistry.Kind;
import com.smallrag.ragmcp.web.TokenRegistry.TokenRecord;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import tools.jackson.databind.ObjectMapper;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;

/**
 * 令牌登记表：创建 / 查询 / 撤销 / 过期 / 持久化 / 损坏文件降级。
 *
 * @author zjk
 */
class TokenRegistryTest {

    @TempDir
    Path tempDir;

    private final ObjectMapper objectMapper = new ObjectMapper();

    private TokenRegistry registry() {
        return new TokenRegistry(tempDir.resolve("auth/tokens.json"), objectMapper);
    }

    @Test
    void createsFindsAndRevokesTokens() {
        TokenRegistry registry = registry();

        TokenRecord permanent = registry.create(Kind.PERMANENT, "MCP", null);

        assertThat(registry.findActive(permanent.id(), Kind.PERMANENT)).isPresent();
        // 用途必须匹配：刷新令牌 id 不能当永久令牌用
        assertThat(registry.findActive(permanent.id(), Kind.REFRESH)).isEmpty();
        assertThat(registry.list()).extracting(TokenRecord::id).containsExactly(permanent.id());

        assertThat(registry.revoke(permanent.id())).isTrue();
        assertThat(registry.findActive(permanent.id(), Kind.PERMANENT)).isEmpty();
        assertThat(registry.revoke(permanent.id())).isFalse();
    }

    @Test
    void expiredTokensAreNotActive() {
        TokenRegistry registry = registry();

        TokenRecord expired = registry.create(Kind.REFRESH, "old", Duration.ofSeconds(-1));

        assertThat(registry.findActive(expired.id(), Kind.REFRESH)).isEmpty();
        assertThat(registry.list()).isEmpty();
    }

    @Test
    void recordsSurviveRestart() {
        TokenRegistry first = registry();
        TokenRecord permanent = first.create(Kind.PERMANENT, "MCP", null);
        TokenRecord refresh = first.create(Kind.REFRESH, "session", Duration.ofDays(1));

        TokenRegistry second = registry();

        assertThat(second.findActive(permanent.id(), Kind.PERMANENT)).isPresent();
        assertThat(second.findActive(refresh.id(), Kind.REFRESH)).isPresent();
        assertThat(second.list()).hasSize(2);
    }

    @Test
    void corruptedFileStartsEmptyWithoutFailing() throws Exception {
        Path file = tempDir.resolve("auth/tokens.json");
        Files.createDirectories(file.getParent());
        Files.writeString(file, "{not json");

        assertThatCode(() -> {
            TokenRegistry registry = new TokenRegistry(file, objectMapper);
            assertThat(registry.list()).isEmpty();
        }).doesNotThrowAnyException();
    }

    @Test
    void fileContainsNoTokenMaterial() throws Exception {
        TokenRegistry registry = registry();
        registry.create(Kind.PERMANENT, "MCP", null);

        String json = Files.readString(tempDir.resolve("auth/tokens.json"));

        // 只登记 jti 与元数据；这里没有令牌原文（JWT 以 eyJ 开头），泄露文件也无法伪造令牌
        assertThat(json).contains("PERMANENT").contains("MCP").doesNotContain("eyJ");
        assertThat(objectMapper.readTree(json).get("tokens")).hasSize(1);
        List<String> fields = List.copyOf(
                objectMapper.readTree(json).get("tokens").get(0).propertyNames());
        assertThat(fields).containsExactlyInAnyOrder("id", "name", "kind", "createdAt",
                "lastUsedAt", "expiresAt");
    }
}
