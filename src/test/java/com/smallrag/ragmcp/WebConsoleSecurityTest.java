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
import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Web 控制台安全链路端到端：JWT 保护 API / MCP、刷新令牌轮换、永久令牌管理。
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
    private static final String DEVICE = "Chrome · Linux";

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
    void requiresJwtForWebApiAndMcp() throws Exception {
        HttpClient client = newClient();
        String base = base();

        // 无令牌：API 与 MCP 都是 401 JSON
        assertThat(get(client, base + "/api/auth/me", null).statusCode()).isEqualTo(401);
        HttpResponse<String> mcpWithoutToken = postJson(client, base + "/mcp", initializeRequest(), null);
        assertThat(mcpWithoutToken.statusCode()).isEqualTo(401);
        assertThat(mcpWithoutToken.headers().firstValue("WWW-Authenticate")).contains("Bearer");

        // 静态页面带 CSP（XSS 纵深防御）
        HttpResponse<String> index = get(client, base + "/", null);
        assertThat(index.statusCode()).isEqualTo(200);
        assertThat(index.headers().firstValue("Content-Security-Policy"))
                .hasValueSatisfying(policy -> assertThat(policy).contains("script-src 'self'"));

        // 错误密码：401 且不泄露原因
        HttpResponse<String> badLogin = postJson(client, base + "/api/auth/login",
                "{\"username\":\"tester\",\"password\":\"wrong\"}", null);
        assertThat(badLogin.statusCode()).isEqualTo(401);
        assertThat(badLogin.body()).contains("用户名或密码错误");

        Session session = login(client, base);

        // access 可访问 Web API 与 MCP
        assertThat(get(client, base + "/api/auth/me", session.access()).body()).contains("tester");
        assertThat(get(client, base + "/api/wiki/pages", session.access()).statusCode()).isEqualTo(200);
        assertThat(postJson(client, base + "/mcp", initializeRequest(), session.access()).statusCode())
                .isNotIn(401, 403);

        // 刷新令牌是 JWT，但不能当 access 用
        assertThat(get(client, base + "/api/auth/me", session.refresh()).statusCode()).isEqualTo(401);
        assertThat(postJson(client, base + "/mcp", initializeRequest(), session.refresh()).statusCode())
                .isEqualTo(401);

        // 配置页不返回密钥
        HttpResponse<String> config = get(client, base + "/api/config", session.access());
        assertThat(config.statusCode()).isEqualTo(200);
        assertThat(config.body()).contains("embedding").doesNotContain("demo-key");

        // 未启用 Chat 时对话接口是 503（而不是 500/404）
        assertThat(postJson(client, base + "/api/chat", "{\"message\":\"hi\"}", session.access())
                .statusCode()).isEqualTo(503);
    }

    @Test
    void refreshTokenRotatesAndIsSingleUse() throws Exception {
        HttpClient client = newClient();
        String base = base();
        Session session = login(client, base);

        // 刷新：Cookie 换新 access，并轮换 Cookie
        HttpResponse<String> refreshed = post(client, base + "/api/auth/refresh", null);
        assertThat(refreshed.statusCode()).isEqualTo(200);
        String newAccess = objectMapper.readTree(refreshed.body()).get("accessToken").asText();
        String newRefresh = cookieValue(refreshed.headers().firstValue("Set-Cookie").orElseThrow());
        assertThat(newRefresh).isNotEqualTo(session.refresh());
        assertThat(get(client, base + "/api/auth/me", newAccess).statusCode()).isEqualTo(200);

        // 旧刷新令牌一次性：用无 Cookie 罐的独立客户端重放 → 401
        HttpClient replayClient = HttpClient.newHttpClient();
        HttpResponse<String> replay = replayClient.send(HttpRequest.newBuilder(
                        URI.create(base + "/api/auth/refresh"))
                .header("Cookie", REFRESH_COOKIE + "=" + session.refresh())
                .POST(HttpRequest.BodyPublishers.noBody()).build(),
                HttpResponse.BodyHandlers.ofString());
        assertThat(replay.statusCode()).isEqualTo(401);

        // 刷新会话在令牌列表里带设备名
        JsonNode tokens = objectMapper.readTree(
                get(client, base + "/api/auth/tokens", newAccess).body());
        assertThat(textValues(tokens, "name")).contains(DEVICE);
    }

    @Test
    void permanentTokensAreManagedAndRevocable() throws Exception {
        HttpClient client = newClient();
        String base = base();
        Session session = login(client, base);

        // 创建永久令牌 → MCP 可用
        HttpResponse<String> created = postJson(client, base + "/api/auth/tokens",
                "{\"name\":\"MCP 客户端\"}", session.access());
        assertThat(created.statusCode()).isEqualTo(200);
        JsonNode createdToken = objectMapper.readTree(created.body());
        String permanent = createdToken.get("token").asText();
        String permanentId = createdToken.get("id").asText();
        assertThat(postJson(client, base + "/mcp", initializeRequest(), permanent).statusCode())
                .isNotIn(401, 403);

        JsonNode listed = objectMapper.readTree(
                get(client, base + "/api/auth/tokens", session.access()).body());
        assertThat(textValues(listed, "kind")).contains("PERMANENT", "REFRESH");
        assertThat(textValues(listed, "name")).contains("MCP 客户端");

        // 撤销后立即 401
        HttpResponse<String> revoked = delete(client, base + "/api/auth/tokens/" + permanentId,
                session.access());
        assertThat(revoked.statusCode()).isEqualTo(200);
        assertThat(revoked.body()).contains("true");
        assertThat(postJson(client, base + "/mcp", initializeRequest(), permanent).statusCode())
                .isEqualTo(401);

        // 登出：清除刷新 Cookie，之后无法续期
        assertThat(post(client, base + "/api/auth/logout", session.access()).statusCode()).isEqualTo(200);
        assertThat(post(client, base + "/api/auth/refresh", null).statusCode()).isEqualTo(401);
    }

    private Session login(HttpClient client, String base) throws Exception {
        HttpResponse<String> login = postJson(client, base + "/api/auth/login",
                "{\"username\":\"tester\",\"password\":\"secret-pass\",\"device\":\"" + DEVICE + "\"}", null);
        assertThat(login.statusCode()).isEqualTo(200);
        JsonNode body = objectMapper.readTree(login.body());
        String cookie = login.headers().firstValue("Set-Cookie").orElseThrow();
        assertThat(cookie).contains(REFRESH_COOKIE + "=")
                .contains("HttpOnly")
                .contains("SameSite=Strict")
                .contains("Path=/api/auth");
        // 刷新令牌只走 Cookie，绝不出现在响应体
        assertThat(body.has("refreshToken")).isFalse();
        return new Session(body.get("accessToken").asText(), cookieValue(cookie));
    }

    private String base() {
        return "http://127.0.0.1:" + port;
    }

    private static HttpClient newClient() {
        return HttpClient.newBuilder().cookieHandler(new CookieManager()).build();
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

    private static List<String> textValues(JsonNode array, String field) {
        List<String> values = new ArrayList<>();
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

    /**
     * 登录结果：access 令牌与刷新 Cookie 原文（测试重放用）。
     */
    private record Session(String access, String refresh) {
    }
}
