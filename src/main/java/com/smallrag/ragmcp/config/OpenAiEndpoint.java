package com.smallrag.ragmcp.config;

import java.net.URI;

/**
 * OpenAI 兼容端点校验：Embedding 与 Chat 共用的 {@code /v1} 路径段判定。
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
     * 判断 base-url 的路径是否以 {@code /v1} 段结尾。
     *
     * @param baseUrl 配置值，可为 null/空白
     * @return true 表示路径规范化后等于 {@code /v1} 或以 {@code /v1} 结尾
     */
    static boolean hasV1Path(String baseUrl) {
        if (baseUrl == null || baseUrl.isBlank()) {
            return false;
        }
        URI uri;
        try {
            uri = URI.create(baseUrl.strip());
        } catch (IllegalArgumentException e) {
            return false;
        }
        if (uri.getScheme() == null || uri.getHost() == null) {
            return false;
        }
        String path = uri.getPath();
        if (path == null || path.isEmpty()) {
            return false;
        }
        while (path.length() > 1 && path.endsWith("/")) {
            path = path.substring(0, path.length() - 1);
        }
        return path.equals("/v1") || path.endsWith("/v1");
    }
}
