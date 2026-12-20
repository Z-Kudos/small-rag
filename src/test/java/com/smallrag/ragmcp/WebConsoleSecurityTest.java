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

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Web 控制台安全链路端到端：JWT 登录 → 受保护 API / MCP → 无令牌或坏令牌被拒绝。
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
    }

    @Test
    void jwtProtectsWebApiAndMcp() throws Exception {
        HttpClient client = HttpClient.newHttpClient();
        String base = "http://127.0.0.1:" + port;

        // 无令牌：API 与 MCP 都是 401 JSON
        assertThat(get(client, base + "/api/auth/me").statusCode()).isEqualTo(401);
        HttpResponse<String> mcpWithoutToken = postJson(client, base + "/mcp", initializeRequest(), null);
        assertThat(mcpWithoutToken.statusCode()).isEqualTo(401);
        assertThat(mcpWithoutToken.headers().firstValue("WWW-Authenticate")).contains("Bearer");

        // 错误密码：401 且不泄露原因
        HttpResponse<String> badLogin = postJson(client, base + "/api/auth/login",
                "{\"username\":\"tester\",\"password\":\"wrong\"}", null);
        assertThat(badLogin.statusCode()).isEqualTo(401);
        assertThat(badLogin.body()).contains("用户名或密码错误");

        // 正确凭据：签发 JWT
        HttpResponse<String> login = postJson(client, base + "/api/auth/login",
                "{\"username\":\"tester\",\"password\":\"secret-pass\"}", null);
        assertThat(login.statusCode()).isEqualTo(200);
        JsonNode loginBody = objectMapper.readTree(login.body());
        String token = loginBody.get("token").asText();
        assertThat(token).isNotBlank();
        assertThat(loginBody.get("tokenType").asText()).isEqualTo("Bearer");

        // 令牌可访问 Web API
        HttpResponse<String> me = get(client, base + "/api/auth/me", token);
        assertThat(me.statusCode()).isEqualTo(200);
        assertThat(me.body()).contains("tester");

        HttpResponse<String> wiki = get(client, base + "/api/wiki/pages", token);
        assertThat(wiki.statusCode()).isEqualTo(200);
        assertThat(wiki.body()).contains("\"total\":0");

        // 同一枚令牌可访问 MCP 端点
        HttpResponse<String> mcp = postJson(client, base + "/mcp", initializeRequest(), token);
        assertThat(mcp.statusCode()).isNotIn(401, 403);

        // 坏令牌被拒绝
        assertThat(get(client, base + "/api/auth/me", "not-a-jwt").statusCode()).isEqualTo(401);
        assertThat(postJson(client, base + "/mcp", initializeRequest(), "not-a-jwt").statusCode())
                .isEqualTo(401);

        // 无状态登出：客户端丢弃令牌
        HttpResponse<String> logout = postJson(client, base + "/api/auth/logout", "{}", token);
        assertThat(logout.statusCode()).isEqualTo(200);
    }

    private static String initializeRequest() {
        return """
                {"jsonrpc":"2.0","id":1,"method":"initialize","params":{
                  "protocolVersion":"2025-03-26","capabilities":{},
                  "clientInfo":{"name":"test","version":"1"}}}""";
    }

    private HttpResponse<String> get(HttpClient client, String url) throws Exception {
        return get(client, url, null);
    }

    private HttpResponse<String> get(HttpClient client, String url, String token) throws Exception {
        HttpRequest.Builder builder = HttpRequest.newBuilder(URI.create(url)).GET();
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
