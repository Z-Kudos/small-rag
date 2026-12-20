package com.smallrag.ragmcp;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.net.CookieManager;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Path;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Web 控制台安全链路端到端：JWT 登录（刷新令牌走 HttpOnly Cookie）→ 访问 / 轮换 /
 * 永久令牌 → MCP → 撤销 → 登出。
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

    private static final String REFRESH_COOKIE = "smallrag_refresh";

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
        HttpClient client = HttpClient.newBuilder().cookieHandler(new CookieManager()).build();
        String base = "http://127.0.0.1:" + port;

        // 无令牌：API 与 MCP 都是 401 JSON
        assertThat(get(client, base + "/api/auth/me", null).statusCode()).isEqualTo(401);
        HttpResponse<String> mcpWithoutToken = postJson(client, base + "/mcp", initializeRequest(), null);
        assertThat(mcpWithoutToken.statusCode()).isEqualTo(401);
        assertThat(mcpWithoutToken.headers().firstValue("WWW-Authenticate")).contains("Bearer");

        // 静态页面带 CSP（纵深防御 XSS）
        HttpResponse<String> index = get(client, base + "/", null);
        assertThat(index.statusCode()).isEqualTo(200);
        assertThat(index.headers().firstValue("Content-Security-Policy"))
                .hasValueSatisfying(policy -> assertThat(policy).contains("script-src 'self'"));

        // 错误密码：401 且不泄露原因
        HttpResponse<String> badLogin = postJson(client, base + "/api/auth/login",
                "{\"username\":\"tester\",\"password\":\"wrong\"}", null);
        assertThat(badLogin.statusCode()).isEqualTo(401);
        assertThat(badLogin.body()).contains("用户名或密码错误");

        // 正确凭据：返回 access，刷新令牌只进 HttpOnly Cookie
        HttpResponse<String> login = postJson(client, base + "/api/auth/login",
                "{\"username\":\"tester\",\"password\":\"secret-pass\",\"device\":\"Chrome · Linux\"}", null);
        assertThat(login.statusCode()).isEqualTo(200);
        JsonNode loginBody = objectMapper.readTree(login.body());
        String access = loginBody.get("accessToken").asText();
        assertThat(access).isNotBlank();
        assertThat(loginBody.has("refreshToken")).isFalse();
        String loginCookie = login.headers().firstValue("Set-Cookie").orElseThrow();
        assertThat(loginCookie).contains(REFRESH_COOKIE + "=")
                .contains("HttpOnly")
                .contains("SameSite=Strict")
                .contains("Path=/api/auth");
        String refresh = cookieValue(loginCookie);

        // access 可访问 Web API 与 MCP
        assertThat(get(client, base + "/api/auth/me", access).body()).contains("tester");
        assertThat(get(client, base + "/api/wiki/pages", access).statusCode()).isEqualTo(200);
        assertThat(postJson(client, base + "/mcp", initializeRequest(), access).statusCode())
                .isNotIn(401, 403);

        // 刷新令牌是 JWT，但不能当 access 用
        assertThat(get(client, base + "/api/auth/me", refresh).statusCode()).isEqualTo(401);
        assertThat(postJson(client, base + "/mcp", initializeRequest(), refresh).statusCode())
                .isEqualTo(401);

        // 刷新：Cookie 换新 access，并轮换 Cookie（旧令牌一次性）
        HttpResponse<String> refreshed = post(client, base + "/api/auth/refresh", null);
        assertThat(refreshed.statusCode()).isEqualTo(200);
        String newAccess = objectMapper.readTree(refreshed.body()).get("accessToken").asText();
        String newRefresh = cookieValue(refreshed.headers().firstValue("Set-Cookie").orElseThrow());
        assertThat(newRefresh).isNotEqualTo(refresh);
        assertThat(get(client, base + "/api/auth/me", newAccess).statusCode()).isEqualTo(200);

        // 旧刷新令牌重放：无 Cookie 罐的独立客户端，手动带旧 Cookie → 401
        HttpClient replayClient = HttpClient.newHttpClient();
        HttpResponse<String> replay = replayClient.send(HttpRequest.newBuilder(
                        URI.create(base + "/api/auth/refresh"))
                .header("Cookie", REFRESH_COOKIE + "=" + refresh)
                .POST(HttpRequest.BodyPublishers.noBody()).build(),
                HttpResponse.BodyHandlers.ofString());
        assertThat(replay.statusCode()).isEqualTo(401);

        // 令牌列表：刷新会话带设备名
        JsonNode tokens = objectMapper.readTree(get(client, base + "/api/auth/tokens", newAccess).body());
        assertThat(textValues(tokens, "name")).contains("Chrome · Linux");

        // 永久令牌：创建 → MCP 可用 → 撤销后立即 401
        HttpResponse<String> created = postJson(client, base + "/api/auth/tokens",
                "{\"name\":\"MCP 客户端\"}", newAccess);
        assertThat(created.statusCode()).isEqualTo(200);
        JsonNode createdToken = objectMapper.readTree(created.body());
        String permanent = createdToken.get("token").asText();
        String permanentId = createdToken.get("id").asText();
        assertThat(postJson(client, base + "/mcp", initializeRequest(), permanent).statusCode())
                .isNotIn(401, 403);

        JsonNode listed = objectMapper.readTree(get(client, base + "/api/auth/tokens", newAccess).body());
        assertThat(textValues(listed, "kind")).contains("PERMANENT", "REFRESH");
        assertThat(textValues(listed, "name")).contains("MCP 客户端");

        HttpResponse<String> revoked = delete(client, base + "/api/auth/tokens/" + permanentId, newAccess);
        assertThat(revoked.statusCode()).isEqualTo(200);
        assertThat(revoked.body()).contains("true");
        assertThat(postJson(client, base + "/mcp", initializeRequest(), permanent).statusCode())
                .isEqualTo(401);

        // 登出：撤销刷新令牌并清除 Cookie，之后无法续期
        assertThat(post(client, base + "/api/auth/logout", newAccess).statusCode()).isEqualTo(200);
        assertThat(post(client, base + "/api/auth/refresh", null).statusCode()).isEqualTo(401);
    }

    private static String cookieValue(String setCookie) {
        String prefix = REFRESH_COOKIE + "=";
        int start = setCookie.indexOf(prefix);
        assertThat(start).isGreaterThanOrEqualTo(0);
        int end = setCookie.indexOf(';', start);
        return setCookie.substring(start + prefix.length(), end < 0 ? setCookie.length() : end);
    }

    private static String initializeRequest() {
        return """
                {"jsonrpc":"2.0","id":1,"method":"initialize","params":{
                  "protocolVersion":"2025-03-26","capabilities":{},
                  "clientInfo":{"name":"test","version":"1"}}}""";
    }

    private static java.util.List<String> textValues(JsonNode array, String field) {
        java.util.List<String> values = new java.util.ArrayList<>();
        for (int i = 0; i < array.size(); i++) {
            values.add(array.get(i).get(field).asText());
        }
        return values;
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

    private HttpResponse<String> post(HttpClient client, String url, String token) throws Exception {
        HttpRequest.Builder builder = HttpRequest.newBuilder(URI.create(url))
                .POST(HttpRequest.BodyPublishers.noBody());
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
