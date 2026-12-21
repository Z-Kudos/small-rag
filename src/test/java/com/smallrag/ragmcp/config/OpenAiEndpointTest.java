package com.smallrag.ragmcp.config;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * OpenAI 兼容端点校验：主机、端口与 {@code /v1} 路径段。
 *
 * @author zjk
 */
class OpenAiEndpointTest {

    @Test
    void acceptsValidHostsAndPorts() {
        assertThat(OpenAiEndpoint.problem("http://host/v1")).isNull();
        assertThat(OpenAiEndpoint.problem("https://host/v1/")).isNull();
        assertThat(OpenAiEndpoint.problem("http://host:11434/v1")).isNull();
        // 下划线主机名（Docker Compose 服务名）JDK 不解析为 server authority，端口仍须放行
        assertThat(OpenAiEndpoint.problem("http://embedding_service:11434/v1")).isNull();
        assertThat(OpenAiEndpoint.problem("http://[::1]:11434/v1")).isNull();
        assertThat(OpenAiEndpoint.problem("http://[::1]/v1")).isNull();
        // userinfo 里的冒号不是端口分隔符
        assertThat(OpenAiEndpoint.problem("http://user:pass@host/v1")).isNull();
    }

    @Test
    void rejectsNonNumericPort() {
        assertThat(OpenAiEndpoint.problem("http://host:abc/v1"))
                .contains("端口");
    }

    @Test
    void rejectsOutOfRangePort() {
        assertThat(OpenAiEndpoint.problem("http://host:99999/v1"))
                .contains("端口");
        assertThat(OpenAiEndpoint.problem("http://host:0/v1"))
                .contains("端口");
    }

    @Test
    void rejectsEmptyPort() {
        assertThat(OpenAiEndpoint.problem("http://host:/v1"))
                .contains("端口");
    }

    @Test
    void stillRejectsMissingHostOrPath() {
        assertThat(OpenAiEndpoint.problem("http://:11434/v1")).contains("主机名");
        // userinfo 之后的 authority 才是主机:端口；user@:11434 的主机名为空
        assertThat(OpenAiEndpoint.problem("http://user@:11434/v1")).contains("主机名");
        // 非 IPv6 的 host:1:2 不是合法 authority（旧实现只看最后一个冒号后的端口）
        assertThat(OpenAiEndpoint.problem("http://host:1:2/v1")).contains("端口");
        assertThat(OpenAiEndpoint.problem("http://host:11434")).contains("/v1");
        assertThat(OpenAiEndpoint.problem("host:11434/v1")).contains("//");
    }

    @Test
    void rejectsEncodedV1PathSegments() {
        // F-1-5：解码后是 /v1 但原始路径不是 /v1 段的端点必须拒绝，否则 SDK 实际请求会 404
        assertThat(OpenAiEndpoint.problem("http://host/v1%2F")).contains("/v1");
        assertThat(OpenAiEndpoint.problem("http://host/v%31")).contains("/v1");
        assertThat(OpenAiEndpoint.problem("http://host/proxy/v%31")).contains("/v1");
        // 原始路径确以 /v1 段结尾仍然放行
        assertThat(OpenAiEndpoint.problem("http://host/proxy/v1")).isNull();
        assertThat(OpenAiEndpoint.problem("http://host/v1/")).isNull();
    }

    @Test
    void normalizeStripsTrailingSlashesButKeepsRootSlash() {
        // 三处历史实现（Chat/Embedding/路径校验）统一到 OpenAiEndpoint.normalize：
        // 保留单个 "/"（Chat 与路径校验的现行行为），其余尾斜杠全部去掉
        assertThat(OpenAiEndpoint.normalize(null)).isEmpty();
        assertThat(OpenAiEndpoint.normalize("/")).isEqualTo("/");
        assertThat(OpenAiEndpoint.normalize("  http://host:11434/v1///  "))
                .isEqualTo("http://host:11434/v1");
        assertThat(OpenAiEndpoint.normalize("http://host:11434/v1/"))
                .isEqualTo("http://host:11434/v1");
        assertThat(OpenAiEndpoint.normalize("http://host:11434/v1"))
                .isEqualTo("http://host:11434/v1");
    }

    @Test
    void redactedStripsUserinfoPassword() {
        assertThat(OpenAiEndpoint.redacted("http://user:s3cr3t@host:11434/v1"))
                .isEqualTo("http://***@host:11434/v1")
                .doesNotContain("s3cr3t");
        // 无 userinfo 时原样返回，路径里的 "@" 不算 userinfo
        assertThat(OpenAiEndpoint.redacted("http://host:11434/v1/@me"))
                .isEqualTo("http://host:11434/v1/@me");
        assertThat(OpenAiEndpoint.redacted(null)).isNull();
    }

    @Test
    void redactedStripsUserinfoOnMalformedUrlsWithoutDoubleSlash() {
        // 无 "//" 的畸形形态：首段（第一个 /,?,# 之前）含 "@" 时，其前内容同样不得回显口令；
        // 输出与正常形态一致的 "***@host..." 形状，保留 host/路径便于排障
        assertThat(OpenAiEndpoint.redacted("user:s3cr3t@host/v1"))
                .isEqualTo("***@host/v1")
                .doesNotContain("s3cr3t");
        assertThat(OpenAiEndpoint.redacted("http:user:s3cr3t@host/v1"))
                .isEqualTo("***@host/v1")
                .doesNotContain("s3cr3t");
        // 路径中的 "@" 不在首段，不受影响
        assertThat(OpenAiEndpoint.redacted("host/v1/@me"))
                .isEqualTo("host/v1/@me");
        assertThat(OpenAiEndpoint.redacted("/v1/@me"))
                .isEqualTo("/v1/@me");
    }

    @Test
    void problemDoesNotLeakUserinfoForUnparseableUrl() {
        // 空格让 URI 解析失败：异常消息不得回显含口令的原始输入
        assertThat(OpenAiEndpoint.problem("http://user:s3cr3t@ho st/v1"))
                .contains("URL")
                .doesNotContain("s3cr3t");
    }

    @Test
    void rejectsNullBlankAndNonHttpSchemes() {
        assertThat(OpenAiEndpoint.problem(null)).contains("不能为空");
        assertThat(OpenAiEndpoint.problem("   ")).contains("不能为空");
        assertThat(OpenAiEndpoint.problem("ftp://host/v1")).contains("http");
    }
}
