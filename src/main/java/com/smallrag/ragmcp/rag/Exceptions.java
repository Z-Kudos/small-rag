package com.smallrag.ragmcp.rag;

import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.Set;

/**
 * 异常信息工具：沿 cause 链取最内层消息。
 *
 * <p>MCP 工具回执、来源同步、重建任务与 RAG 门面共用同一实现，避免四处循环各自漂移；
 * 用身份集合而不是“cause != cause”只防自环，循环引用（A → B → A）同样不会死循环。
 *
 * @author zjk
 */
public final class Exceptions {

    private Exceptions() {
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
