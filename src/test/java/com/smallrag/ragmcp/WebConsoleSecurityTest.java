package com.smallrag.ragmcp;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import tools.jackson.databind.ObjectMapper;

import java.net.CookieManager;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Web 控制台安全链路端到端：CSRF 令牌 → 表单登录 → 受保护 API → 登出。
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
        "rag.web.password=secret-pass"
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
    void loginProtectsApiAndLogoutEndsSession() throws Exception {
        HttpClient client = HttpClient.newBuilder().cookieHandler(new CookieManager()).build();
        String base = "http://127.0.0.1:" + port;

        // 未登录：API 返回 401 JSON，而不是登录页
        HttpResponse<String> unauthenticated = client.send(
                HttpRequest.newBuilder(URI.create(base + "/api/auth/me")).GET().build(),
                HttpResponse.BodyHandlers.ofString());
        assertThat(unauthenticated.statusCode()).isEqualTo(401);
        assertThat(unauthenticated.body()).contains("未登录");

        // 取 CSRF 令牌（同时写入 XSRF-TOKEN Cookie）
        String csrf = csrfToken(client, base);
        assertThat(csrf).isNotBlank();

        // 缺少 CSRF 头的登录被拒绝
        HttpResponse<String> withoutCsrf = client.send(loginRequest(base, null), HttpResponse.BodyHandlers.ofString());
        assertThat(withoutCsrf.statusCode()).isEqualTo(403);

        // 正确凭据 + CSRF：登录成功
        HttpResponse<String> login = client.send(loginRequest(base, csrf), HttpResponse.BodyHandlers.ofString());
        assertThat(login.statusCode()).isEqualTo(200);
        assertThat(login.body()).contains("tester");

        HttpResponse<String> me = client.send(
                HttpRequest.newBuilder(URI.create(base + "/api/auth/me")).GET().build(),
                HttpResponse.BodyHandlers.ofString());
        assertThat(me.statusCode()).isEqualTo(200);
        assertThat(me.body()).contains("tester");

        // 受保护的 Wiki API 可访问（空归档）
        HttpResponse<String> wiki = client.send(
                HttpRequest.newBuilder(URI.create(base + "/api/wiki/pages")).GET().build(),
                HttpResponse.BodyHandlers.ofString());
        assertThat(wiki.statusCode()).isEqualTo(200);
        assertThat(wiki.body()).contains("\"total\":0");

        // 登录后 CSRF 令牌会轮换：重新获取再登出
        String rotated = csrfToken(client, base);
        HttpResponse<String> logout = client.send(
                HttpRequest.newBuilder(URI.create(base + "/api/auth/logout"))
                        .header("X-XSRF-TOKEN", rotated)
                        .POST(HttpRequest.BodyPublishers.noBody())
                        .build(),
                HttpResponse.BodyHandlers.ofString());
        assertThat(logout.statusCode()).isEqualTo(200);

        HttpResponse<String> afterLogout = client.send(
                HttpRequest.newBuilder(URI.create(base + "/api/auth/me")).GET().build(),
                HttpResponse.BodyHandlers.ofString());
        assertThat(afterLogout.statusCode()).isEqualTo(401);
    }

    private String csrfToken(HttpClient client, String base) throws Exception {
        HttpResponse<String> response = client.send(
                HttpRequest.newBuilder(URI.create(base + "/api/auth/csrf")).GET().build(),
                HttpResponse.BodyHandlers.ofString());
        assertThat(response.statusCode()).isEqualTo(200);
        return objectMapper.readTree(response.body()).get("token").asText();
    }

    private static HttpRequest loginRequest(String base, String csrf) {
        String form = "username=" + URLEncoder.encode("tester", StandardCharsets.UTF_8)
                + "&password=" + URLEncoder.encode("secret-pass", StandardCharsets.UTF_8);
        HttpRequest.Builder builder = HttpRequest.newBuilder(URI.create(base + "/api/auth/login"))
                .header("Content-Type", "application/x-www-form-urlencoded")
                .POST(HttpRequest.BodyPublishers.ofString(form));
        if (csrf != null) {
            builder.header("X-XSRF-TOKEN", csrf);
        }
        return builder.build();
    }
}
