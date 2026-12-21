package com.smallrag.ragmcp;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Path;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 登录失败限速端到端：超过阈值后返回 429 + Retry-After，正确密码同样被暂时拒绝。
 *
 * <p>独立测试类 = 独立上下文：限速状态不会污染 {@link WebConsoleSecurityTest}。
 *
 * @author zjk
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "rag.vector-store.type=sqlite",
        "spring.ai.vectorstore.type=sqlite",
        "rag.web.username=tester",
        "rag.web.password=secret-pass",
        "rag.web.jwt-secret=0123456789abcdef0123456789abcdef",
        "rag.web.login-max-failures=2",
        "rag.web.login-window-seconds=900"
})
class LoginRateLimitTest {

    @TempDir
    static Path tempDir;

    @LocalServerPort
    private int port;

    @DynamicPropertySource
    static void properties(DynamicPropertyRegistry registry) {
        registry.add("rag.vector-store.sqlite.path",
                () -> tempDir.resolve("smallrag.sqlite").toString());
        registry.add("rag.archive-dir", () -> tempDir.resolve("archive").toString());
        registry.add("rag.web.token-store-file",
                () -> tempDir.resolve("auth-tokens.json").toString());
    }

    @Test
    void blocksAfterRepeatedFailures() throws Exception {
        HttpClient client = HttpClient.newHttpClient();
        String loginUrl = "http://127.0.0.1:" + port + "/api/auth/login";

        assertThat(post(client, loginUrl, "wrong").statusCode()).isEqualTo(401);
        assertThat(post(client, loginUrl, "wrong").statusCode()).isEqualTo(401);

        HttpResponse<String> limited = post(client, loginUrl, "wrong");
        assertThat(limited.statusCode()).isEqualTo(429);
        assertThat(limited.headers().firstValue("Retry-After")).isPresent();
        assertThat(limited.body()).contains("登录失败次数过多");

        // 限速期间即使密码正确也被拒绝（防暴力破解优先）
        assertThat(post(client, loginUrl, "secret-pass").statusCode()).isEqualTo(429);
    }

    private static HttpResponse<String> post(HttpClient client, String url, String password)
            throws Exception {
        String body = "{\"username\":\"tester\",\"password\":\"" + password + "\"}";
        return client.send(HttpRequest.newBuilder(URI.create(url))
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(body))
                .build(), HttpResponse.BodyHandlers.ofString());
    }
}
