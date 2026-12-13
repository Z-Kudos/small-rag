package com.smallrag.ragmcp.config;

import java.net.URI;

/**
 * OpenAI 兼容端点校验：Embedding 与 Chat 共用的 URL 合法性与 {@code /v1} 路径段判定。
 *
 * <p>只按路径段匹配，不做子串匹配：{@code https://host/v1}、{@code https://host/v1/}
 * 与 {@code https://host/proxy/v1} 通过；{@code https://host/v10}、{@code https://host/v1beta}
 * 不通过。查询串与片段不参与判定。
 *
 * @author zjk
 */
final class OpenAiEndpoint {

    private OpenAiEndpoint() {
    }

    /**
     * 判断 base-url 是否是合法的 http(s) URL 且路径以 {@code /v1} 段结尾。
     *
     * @param baseUrl 配置值，可为 null/空白
     * @return true 表示 {@link #problem} 返回 null
     */
    static boolean hasV1Path(String baseUrl) {
        return problem(baseUrl) == null;
    }

    /**
     * 描述 base-url 不合法的具体原因；合法时返回 null。
     *
     * <p>与 {@link #hasV1Path} 分离，避免“缺少协议”也被提示为“请补 /v1 后缀”。
     *
     * @param baseUrl 配置值，可为 null/空白
     * @return 面向人的原因说明，或 null
     */
    static String problem(String baseUrl) {
        if (baseUrl == null || baseUrl.isBlank()) {
            return "不能为空";
        }
        URI uri;
        try {
            uri = URI.create(baseUrl.strip());
        } catch (IllegalArgumentException e) {
            return "不是合法的 URL（" + e.getMessage() + "）";
        }
        if (uri.isOpaque()) {
            // 例：localhost:11434/v1 被解析成 scheme=localhost 的 opaque URI
            return "缺少 //（应形如 http://host:port/v1）";
        }
        String scheme = uri.getScheme();
        if (scheme == null) {
            return "缺少协议前缀（如 http:// 或 https://）";
        }
        if (!scheme.equalsIgnoreCase("http") && !scheme.equalsIgnoreCase("https")) {
            return "协议必须是 http 或 https，当前为 " + scheme;
        }
        String authority = uri.getRawAuthority();
        // getHost() 对含下划线的主机名（如 Docker Compose 服务名 embedding_service）返回 null，
        // 但 authority 与 path 仍可解析：只要求 authority 有主机部分，不因主机名合法性误判。
        // authority 以 ':' 开头（如 http://:11434/v1）说明主机名为空，必须拒绝。
        if (authority == null || authority.isBlank() || authority.startsWith(":")) {
            return "缺少主机名";
        }
        String path = uri.getPath();
        if (path == null || path.isEmpty()) {
            return "缺少 /v1 路径段";
        }
        while (path.length() > 1 && path.endsWith("/")) {
            path = path.substring(0, path.length() - 1);
        }
        if (!path.equals("/v1") && !path.endsWith("/v1")) {
            return "路径必须以 /v1 段结尾（当前路径: " + path + "）";
        }
        return null;
    }
}
