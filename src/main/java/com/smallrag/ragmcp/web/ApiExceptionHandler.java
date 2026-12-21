package com.smallrag.ragmcp.web;

import com.smallrag.ragmcp.rag.Exceptions;
import com.smallrag.ragmcp.rag.QueryUnavailableException;
import com.smallrag.ragmcp.rag.chat.ChatUnavailableException;
import lombok.extern.slf4j.Slf4j;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.AuthenticationException;
import org.springframework.security.oauth2.jwt.JwtException;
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
     * 登录失败：固定提示，不区分“用户不存在”与“密码错误”。
     *
     * @param exception 认证异常
     * @return 401
     */
    @ExceptionHandler(AuthenticationException.class)
    public ResponseEntity<Map<String, String>> unauthorized(AuthenticationException exception) {
        log.debug("登录失败: {}", exception.getClass().getSimpleName());
        return ResponseEntity.status(HttpStatus.UNAUTHORIZED).body(Map.of("error", "用户名或密码错误"));
    }

    /**
     * 对话 / 检索模型暂时不可用（功能未启用或熔断打开）：503，提示稍后重试或补配置。
     *
     * @param exception 不可用异常
     * @return 503 + 根因消息
     */
    @ExceptionHandler({ChatUnavailableException.class, QueryUnavailableException.class})
    public ResponseEntity<Map<String, String>> unavailable(RuntimeException exception) {
        return error(HttpStatus.SERVICE_UNAVAILABLE, exception);
    }

    /**
     * 登录失败次数过多：429 + Retry-After。
     *
     * @param exception 限速异常
     * @return 429
     */
    @ExceptionHandler(LoginRateLimitedException.class)
    public ResponseEntity<Map<String, String>> rateLimited(LoginRateLimitedException exception) {
        return ResponseEntity.status(HttpStatus.TOO_MANY_REQUESTS)
                .header(HttpHeaders.RETRY_AFTER, String.valueOf(exception.retryAfterSeconds()))
                .body(Map.of("error", exception.getMessage()));
    }

    /**
     * 令牌无效或过期：与未认证入口保持同一语义。
     *
     * @param exception JWT 校验异常
     * @return 401
     */
    @ExceptionHandler(JwtException.class)
    public ResponseEntity<Map<String, String>> invalidToken(JwtException exception) {
        return ResponseEntity.status(HttpStatus.UNAUTHORIZED)
                .body(Map.of("error", "令牌无效或已过期"));
    }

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
