package com.smallrag.ragmcp.config;

import java.net.URI;
import java.net.URISyntaxException;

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
            uri = new URI(baseUrl.strip());
        } catch (URISyntaxException e) {
            // 只取 reason：getMessage() 会回显原始输入，含 userinfo 口令时不得进日志/异常
            return "不是合法的 URL（" + e.getReason() + "）";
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
        // 用原始（未解码）路径判定：SDK 实际请求用原始 path，解码后形如 /v1 的
        // 编码形态（如 /v1%2F、/v%31）运行期必然 404，必须在启动时拒绝（F-1-5）
        String path = uri.getRawPath();
        if (path == null || path.isEmpty()) {
            return "缺少 /v1 路径段";
        }
        path = normalize(path);
        if (!path.endsWith("/v1")) {
            return "路径必须以 /v1 段结尾（当前路径: " + path + "）";
        }
        return null;
    }

    /**
     * 规范化 URL/路径：去掉首尾空白与尾部斜杠（三处历史实现统一到这里）。
     *
     * <p>保留单个 {@code "/"}（长度下限 1），与 Chat SDK 传参及 {@link #problem} 路径
     * 判定的现行行为一致；全部由斜杠构成的输入返回 {@code "/"} 而非空串。
     *
     * @param baseUrl 配置值，可为 null
     * @return 规范化后的值；null 输入返回空串
     */
    static String normalize(String baseUrl) {
        String normalized = baseUrl == null ? "" : baseUrl.strip();
        while (normalized.length() > 1 && normalized.endsWith("/")) {
            normalized = normalized.substring(0, normalized.length() - 1);
        }
        return normalized;
    }

    /**
     * 脱敏展示 URL：把 authority 中的 userinfo（{@code user:pass@}）替换为 {@code ***@}，
     * 供日志与异常消息使用；无 userinfo 时原样返回，路径中的 {@code @} 不受影响。
     *
     * <p>无 {@code //} 的畸形形态（如 {@code user:pass@host/v1}、
     * {@code http:user:pass@host/v1}）没有 authority 起点：其首段（第一个 {@code /}、
     * {@code ?}、{@code #} 之前）含 {@code @} 时同样把 {@code @} 前内容整体替换为
     * {@code ***}，输出与正常形态一致的 {@code ***@host...}（保留 host 与路径便于排障，
     * 且不回显原文口令）；首段无 {@code @} 时原样返回，路径中的 {@code @} 不受影响。
     *
     * @param baseUrl 配置值，可为 null
     * @return 脱敏后的值；null 输入返回 null
     */
    static String redacted(String baseUrl) {
        if (baseUrl == null) {
            return null;
        }
        String value = baseUrl.strip();
        int authorityStart = value.indexOf("//");
        int segmentStart = authorityStart < 0 ? 0 : authorityStart + 2;
        int segmentEnd = value.length();
        for (int i = segmentStart; i < value.length(); i++) {
            char c = value.charAt(i);
            if (c == '/' || c == '?' || c == '#') {
                segmentEnd = i;
                break;
            }
        }
        int at = segmentEnd == 0 ? -1 : value.lastIndexOf('@', segmentEnd - 1);
        if (at < segmentStart) {
            return value;
        }
        String prefix = (authorityStart < 0 ? "" : value.substring(0, segmentStart)) + "***";
        return prefix + value.substring(at);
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
