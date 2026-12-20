package com.smallrag.ragmcp;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Web 控制台安全链路端到端：JWT 登录 → 访问 / 刷新 / 永久令牌 → MCP → 撤销。
 *
 * <p>用 JDK HttpClient 走真实端口，不引入额外的测试客户端依赖；
 * 后端用 SQLite + 临时归档目录，不依赖外部服务。
 *
 * @author zjk
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "rag.vector-store.type=sqlite",
        "spring.ai.vectorstore.type=sqlite",
        "rag.web.username=tester",
        "rag.web.password=secret-pass",
        "rag.web.jwt-secret=0123456789abcdef0123456789abcdef"
})
class WebConsoleSecurityTest {

    @TempDir
    static Path tempDir;

    @LocalServerPort
    private int port;

    private final ObjectMapper objectMapper = new ObjectMapper();

    @DynamicPropertySource
    static void properties(DynamicPropertyRegistry registry) {
        registry.add("rag.vector-store.sqlite.path",
                () -> tempDir.resolve("smallrag.sqlite").toString());
        registry.add("rag.archive-dir", () -> tempDir.resolve("archive").toString());
        registry.add("rag.web.token-store-file",
                () -> tempDir.resolve("auth-tokens.json").toString());
    }

    @Test
    void jwtLifecycleProtectsWebApiAndMcp() throws Exception {
        HttpClient client = HttpClient.newHttpClient();
        String base = "http://127.0.0.1:" + port;

        // 无令牌：API 与 MCP 都是 401 JSON
        assertThat(get(client, base + "/api/auth/me", null).statusCode()).isEqualTo(401);
        HttpResponse<String> mcpWithoutToken = postJson(client, base + "/mcp", initializeRequest(), null);
        assertThat(mcpWithoutToken.statusCode()).isEqualTo(401);
        assertThat(mcpWithoutToken.headers().firstValue("WWW-Authenticate")).contains("Bearer");

        // 错误密码：401 且不泄露原因
        HttpResponse<String> badLogin = postJson(client, base + "/api/auth/login",
                "{\"username\":\"tester\",\"password\":\"wrong\"}", null);
        assertThat(badLogin.statusCode()).isEqualTo(401);
        assertThat(badLogin.body()).contains("用户名或密码错误");

        // 正确凭据：access + refresh
        JsonNode pair = login(client, base);
        String access = pair.get("accessToken").asText();
        String refresh = pair.get("refreshToken").asText();
        assertThat(access).isNotBlank();
        assertThat(refresh).isNotBlank().isNotEqualTo(access);
        assertThat(pair.get("accessExpiresAt").asText()).isNotBlank();
        assertThat(pair.get("refreshExpiresAt").asText()).isNotBlank();

        // access 可访问 Web API 与 MCP
        assertThat(get(client, base + "/api/auth/me", access).body()).contains("tester");
        assertThat(get(client, base + "/api/wiki/pages", access).statusCode()).isEqualTo(200);
        assertThat(postJson(client, base + "/mcp", initializeRequest(), access).statusCode())
                .isNotIn(401, 403);

        // refresh 只能换令牌，不能访问业务端点
        assertThat(get(client, base + "/api/auth/me", refresh).statusCode()).isEqualTo(401);
        assertThat(postJson(client, base + "/mcp", initializeRequest(), refresh).statusCode())
                .isEqualTo(401);

        // 刷新：轮换新的一对，旧刷新令牌立即失效（一次性）
        HttpResponse<String> refreshed = postJson(client, base + "/api/auth/refresh",
                "{\"refreshToken\":\"" + refresh + "\"}", null);
        assertThat(refreshed.statusCode()).isEqualTo(200);
        JsonNode newPair = objectMapper.readTree(refreshed.body());
        String newAccess = newPair.get("accessToken").asText();
        String newRefresh = newPair.get("refreshToken").asText();
        assertThat(newRefresh).isNotEqualTo(refresh);
        assertThat(get(client, base + "/api/auth/me", newAccess).statusCode()).isEqualTo(200);
        assertThat(postJson(client, base + "/api/auth/refresh",
                "{\"refreshToken\":\"" + refresh + "\"}", null).statusCode()).isEqualTo(401);

        // 永久令牌：创建 → MCP 可用 → 撤销后立即 401
        HttpResponse<String> created = postJson(client, base + "/api/auth/tokens",
                "{\"name\":\"MCP 客户端\"}", newAccess);
        assertThat(created.statusCode()).isEqualTo(200);
        JsonNode createdToken = objectMapper.readTree(created.body());
        String permanent = createdToken.get("token").asText();
        String permanentId = createdToken.get("id").asText();
        assertThat(postJson(client, base + "/mcp", initializeRequest(), permanent).statusCode())
                .isNotIn(401, 403);

        JsonNode tokens = objectMapper.readTree(get(client, base + "/api/auth/tokens", newAccess).body());
        assertThat(textValues(tokens, "kind")).contains("PERMANENT", "REFRESH");
        assertThat(textValues(tokens, "name")).contains("MCP 客户端");

        HttpResponse<String> revoked = delete(client, base + "/api/auth/tokens/" + permanentId, newAccess);
        assertThat(revoked.statusCode()).isEqualTo(200);
        assertThat(revoked.body()).contains("true");
        assertThat(postJson(client, base + "/mcp", initializeRequest(), permanent).statusCode())
                .isEqualTo(401);

        // 撤销刷新令牌后无法续期
        String refreshId = null;
        for (JsonNode token : tokens) {
            if ("REFRESH".equals(token.get("kind").asText())) {
                refreshId = token.get("id").asText();
            }
        }
        assertThat(refreshId).isNotNull();
        assertThat(delete(client, base + "/api/auth/tokens/" + refreshId, newAccess).statusCode())
                .isEqualTo(200);
        assertThat(postJson(client, base + "/api/auth/refresh",
                "{\"refreshToken\":\"" + newRefresh + "\"}", null).statusCode()).isEqualTo(401);

        // 无状态登出
        assertThat(postJson(client, base + "/api/auth/logout", "{}", newAccess).statusCode())
                .isEqualTo(200);
    }

    private JsonNode login(HttpClient client, String base) throws Exception {
        HttpResponse<String> response = postJson(client, base + "/api/auth/login",
                "{\"username\":\"tester\",\"password\":\"secret-pass\"}", null);
        assertThat(response.statusCode()).isEqualTo(200);
        return objectMapper.readTree(response.body());
    }

    private static List<String> textValues(JsonNode array, String field) {
        List<String> values = new ArrayList<>();
        for (int i = 0; i < array.size(); i++) {
            values.add(array.get(i).get(field).asText());
        }
        return values;
    }

    private static String initializeRequest() {
        return """
                {"jsonrpc":"2.0","id":1,"method":"initialize","params":{
                  "protocolVersion":"2025-03-26","capabilities":{},
                  "clientInfo":{"name":"test","version":"1"}}}""";
    }

    private HttpResponse<String> get(HttpClient client, String url, String token) throws Exception {
        HttpRequest.Builder builder = HttpRequest.newBuilder(URI.create(url)).GET();
        if (token != null) {
            builder.header("Authorization", "Bearer " + token);
        }
        return client.send(builder.build(), HttpResponse.BodyHandlers.ofString());
    }

    private HttpResponse<String> delete(HttpClient client, String url, String token) throws Exception {
        HttpRequest.Builder builder = HttpRequest.newBuilder(URI.create(url)).DELETE();
        if (token != null) {
            builder.header("Authorization", "Bearer " + token);
        }
        return client.send(builder.build(), HttpResponse.BodyHandlers.ofString());
    }

    private HttpResponse<String> postJson(HttpClient client, String url, String body, String token)
            throws Exception {
        HttpRequest.Builder builder = HttpRequest.newBuilder(URI.create(url))
                .header("Content-Type", "application/json")
                .header("Accept", "application/json, text/event-stream")
                .POST(HttpRequest.BodyPublishers.ofString(body));
        if (token != null) {
            builder.header("Authorization", "Bearer " + token);
        }
        return client.send(builder.build(), HttpResponse.BodyHandlers.ofString());
    }
}
