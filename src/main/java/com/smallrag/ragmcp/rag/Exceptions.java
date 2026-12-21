package com.smallrag.ragmcp.rag;

import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * 异常信息工具：沿 cause 链取最内层消息。
 *
 * <p>MCP 工具回执、来源同步、重建任务与 RAG 门面共用同一实现，避免四处循环各自漂移；
 * 用身份集合而不是“cause != cause”只防自环，循环引用（A → B → A）同样不会死循环。
 *
 * @author zjk
 */
public final class Exceptions {

    /**
     * 出口脱敏模式（F-2-4）：MCP 回执会进入客户端上下文与日志，底层 HTTP/模型客户端异常
     * 可能把凭据拼进消息（userinfo URL、错误体回显、token 形态文本）。在回执出口统一替换为
     * {@code ***}，覆盖 userinfo URL 的口令段、Bearer 令牌、secret 赋值（含引号值与下划线
     * 复合键）、{@code sk-*}（大小写不敏感）、AWS AKIA、Slack xox、JWT 与 40+ 字符长 token。
     * 36 字符的 UUID 不在长 token 规则内，正常诊断 id 不受影响。服务端日志仍保留原始异常
     * 文本供运维定位（回执才是出界边界）。
     *
     * <p>URL 模式的 scheme 总长限 32 并要求前置非 scheme 字符边界（负向后顾）：无界 scheme +
     * 逐位置回退在长无空格字母数字段上是 O(n²)（80k 段 REDoS 实测）；限长后每处尝试至多回退
     * 32 步、且段内位置被边界排除，整体线性。userinfo 段一直匹配到 authority 的最后一个
     * {@code @}（口令本身含 {@code @} 时也整体遮盖，与 {@code OpenAiEndpoint.redacted} 口径一致），
     * 段内不含空白与 {@code /}，失败回退仍被单个 authority 段长度约束。secret 赋值的前缀同样
     * 限长 32 并要求键首边界，复合键（{@code access_token}、{@code mysecret}）整体命中，
     * 长段内不逐位重试。
     */
    private static final Pattern URL_USERINFO = Pattern.compile(
            "(?<![A-Za-z0-9+.\\-])([a-zA-Z][a-zA-Z0-9+.\\-]{0,31}://)[^\\s/]+@");

    private static final Pattern BEARER_TOKEN =
            Pattern.compile("(?i)(Bearer\\s+)[A-Za-z0-9._~+/=\\-]{8,}");

    private static final Pattern SECRET_ASSIGNMENT = Pattern.compile(
            "(?i)(?<![A-Za-z0-9_-])"
                    + "([A-Za-z0-9_-]{0,32}?(?:api[_-]?key|x-api-key|apikey|secret|token|password|passwd|authorization)[\"']?)"
                    + "(\\s*[:=]\\s*[\"']?)([^\\s,;\"']+)");

    private static final Pattern SK_TOKEN = Pattern.compile("(?i)sk-[A-Za-z0-9_-]{8,}");

    private static final Pattern AWS_ACCESS_KEY = Pattern.compile("AKIA[0-9A-Z]{16}");

    private static final Pattern SLACK_TOKEN = Pattern.compile("xox[baprs]-[A-Za-z0-9-]{10,}");

    private static final Pattern JWT_TOKEN =
            Pattern.compile("eyJ[A-Za-z0-9_-]+\\.[A-Za-z0-9_-]+\\.[A-Za-z0-9_-]+");

    private static final Pattern LONG_TOKEN = Pattern.compile("[A-Za-z0-9_-]{40,}");

    private Exceptions() {
    }

    /**
     * 脱敏错误文本中的密钥形态片段（userinfo 口令、Bearer/sk-/JWT/长 token、secret 赋值）。
     *
     * <p>回执出口的单一来源：MCP 工具层（{@code McpToolSupport} 转发至此）与服务层直接返回的
     * 失败字符串 / 状态字段写入点（{@code RagService.query}、重建任务 error、目录导入
     * lastError、TTL 清理报告）共用同一实现，避免出口口径漂移（I-1）。
     *
     * @param text 原始错误文本，可为 null
     * @return 脱敏后的文本；null 输入返回 null；无命中时原样返回
     */
    public static String redactSecrets(String text) {
        if (text == null) {
            return null;
        }
        String redacted = URL_USERINFO.matcher(text).replaceAll("$1***@");
        redacted = BEARER_TOKEN.matcher(redacted).replaceAll("$1***");
        redacted = SECRET_ASSIGNMENT.matcher(redacted).replaceAll("$1$2***");
        redacted = SK_TOKEN.matcher(redacted).replaceAll("sk-***");
        redacted = AWS_ACCESS_KEY.matcher(redacted).replaceAll("***");
        redacted = SLACK_TOKEN.matcher(redacted).replaceAll("***");
        redacted = JWT_TOKEN.matcher(redacted).replaceAll("***");
        redacted = LONG_TOKEN.matcher(redacted).replaceAll("***");
        return redacted;
    }

    /**
     * @param throwable 任意异常，可为 null
     * @return 最内层 cause 的消息；消息空白时返回其简单类名，入参为 null 时返回 “未知错误”
     */
    public static String rootMessage(Throwable throwable) {
        if (throwable == null) {
            return "未知错误";
        }
        Throwable cause = throwable;
        Set<Throwable> seen = Collections.newSetFromMap(new IdentityHashMap<>());
        seen.add(cause);
        while (cause.getCause() != null && seen.add(cause.getCause())) {
            cause = cause.getCause();
        }
        String message = cause.getMessage();
        return (message == null || message.isBlank()) ? cause.getClass().getSimpleName() : message;
    }
}
