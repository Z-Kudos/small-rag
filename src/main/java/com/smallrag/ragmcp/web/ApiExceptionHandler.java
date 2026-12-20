package com.smallrag.ragmcp.web;

import com.smallrag.ragmcp.rag.Exceptions;
import lombok.extern.slf4j.Slf4j;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;

import java.util.Map;

/**
 * Web API 的统一错误响应：只返回根因消息（已脱敏），不把堆栈和包装异常丢给前端。
 *
 * <p>参数错误（{@link IllegalArgumentException}）为 400，状态冲突
 * （{@link IllegalStateException}）为 409，其余为 500。
 *
 * @author zjk
 */
@Slf4j
@RestControllerAdvice
public class ApiExceptionHandler {

    /**
     * 非法参数：客户端可修正的输入错误。
     *
     * @param exception 异常
     * @return 400 + 根因消息
     */
    @ExceptionHandler(IllegalArgumentException.class)
    public ResponseEntity<Map<String, String>> badRequest(IllegalArgumentException exception) {
        return error(HttpStatus.BAD_REQUEST, exception);
    }

    /**
     * 状态冲突：当前配置或资源状态不允许该操作。
     *
     * @param exception 异常
     * @return 409 + 根因消息
     */
    @ExceptionHandler(IllegalStateException.class)
    public ResponseEntity<Map<String, String>> conflict(IllegalStateException exception) {
        return error(HttpStatus.CONFLICT, exception);
    }

    /**
     * 兜底：未预期异常记录日志并返回根因（脱敏），不暴露堆栈。
     *
     * @param exception 异常
     * @return 500 + 根因消息
     */
    @ExceptionHandler(Exception.class)
    public ResponseEntity<Map<String, String>> unexpected(Exception exception) {
        log.warn("Web API 请求失败: 原因={}", exception.toString());
        return error(HttpStatus.INTERNAL_SERVER_ERROR, exception);
    }

    private static ResponseEntity<Map<String, String>> error(HttpStatus status, Exception exception) {
        String message = Exceptions.redactSecrets(Exceptions.rootMessage(exception));
        return ResponseEntity.status(status)
                .body(Map.of("error", message == null || message.isBlank() ? status.getReasonPhrase() : message));
    }
}
