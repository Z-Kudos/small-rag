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
     * 描述 base-url 不合法的具体原因；合法时返回 null。
     *
     * <p>返回具体原因而不是布尔值：调用方可原样提示用户，避免“缺少协议”
     * 也被笼统提示为“请补 /v1 后缀”。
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
        if (authority == null || authority.isBlank()) {
            return "缺少主机名";
        }
        // userinfo 不属于主机:端口；先剥掉，否则 user@:11434 会被当成有主机
        String hostPart = authority.substring(authority.lastIndexOf('@') + 1);
        if (hostPart.isBlank() || hostPart.startsWith(":")) {
            return "缺少主机名";
        }
        // 不用 URI.getPort()：主机名含下划线（Docker Compose 服务名）时 JDK 不解析 server
        // authority，getPort() 恒为 -1，合法端口会被误判。直接解析冒号后的端口段。
        // 非 IPv6 的 authority 最多一个冒号（host:port），host:1:2 必须整体拒绝。
        if (!hostPart.startsWith("[") && hostPart.indexOf(':') != hostPart.lastIndexOf(':')) {
            return "主机名或端口不合法（非 IPv6 地址只能有一个冒号）: " + hostPart;
        }
        String portPart = explicitPort(hostPart);
        if (portPart != null) {
            if (portPart.isEmpty()) {
                return "端口不能为空";
            }
            try {
                int port = Integer.parseInt(portPart);
                if (port < 1 || port > 65535) {
                    return "端口必须在 1..65535 之间，当前为 " + port;
                }
            } catch (NumberFormatException e) {
                return "端口必须是 1..65535 之间的数字: " + portPart;
            }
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

    /**
     * authority 中显式携带的端口段（可能为空串）。
     *
     * <p>用户信息里的 {@code :}（{@code user:pass@host}）与 IPv6 字面量
     * （{@code [::1]}）中的冒号不算端口分隔符。
     *
     * @param authority 原始 authority（可能含 userinfo）
     * @return 端口段原文；没有显式端口时为 null
     */
    private static String explicitPort(String authority) {
        int at = authority.lastIndexOf('@');
        int bracket = authority.lastIndexOf(']');
        int colon = authority.lastIndexOf(':');
        return colon > Math.max(at, bracket) ? authority.substring(colon + 1) : null;
    }
}
