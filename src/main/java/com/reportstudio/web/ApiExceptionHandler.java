package com.reportstudio.web;

import cn.dev33.satoken.exception.NotLoginException;
import com.reportstudio.observability.RequestContext;
import com.reportstudio.service.LoginFailedException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.NoSuchElementException;

@RestControllerAdvice
public class ApiExceptionHandler {
    private static final Logger LOG = LoggerFactory.getLogger(ApiExceptionHandler.class);

    @ExceptionHandler(NotLoginException.class)
    public ResponseEntity<Map<String, Object>> notLogin(NotLoginException ex) {
        return error(HttpStatus.UNAUTHORIZED, "未登录", "AUTH_REQUIRED", false);
    }

    @ExceptionHandler(LoginFailedException.class)
    public ResponseEntity<Map<String, Object>> loginFailed(LoginFailedException ex) {
        return error(HttpStatus.UNAUTHORIZED, ex.getMessage(), "LOGIN_FAILED", false);
    }

    @ExceptionHandler(HttpMessageNotReadableException.class)
    public ResponseEntity<Map<String, Object>> unreadable(HttpMessageNotReadableException ex) {
        return error(HttpStatus.BAD_REQUEST, "请求格式不正确", "INVALID_REQUEST", false);
    }

    @ExceptionHandler(IllegalArgumentException.class)
    public ResponseEntity<Map<String, Object>> badRequest(IllegalArgumentException ex) {
        return error(HttpStatus.BAD_REQUEST, ex.getMessage(), "INVALID_REQUEST", false);
    }

    @ExceptionHandler(NoSuchElementException.class)
    public ResponseEntity<Map<String, Object>> notFound(NoSuchElementException ex) {
        return error(HttpStatus.NOT_FOUND, ex.getMessage(), "NOT_FOUND", false);
    }

    @ExceptionHandler(Exception.class)
    public ResponseEntity<Map<String, Object>> unknown(Exception ex) {
        LOG.error("请求处理失败", ex);
        return error(HttpStatus.INTERNAL_SERVER_ERROR, "服务器错误", "INTERNAL_ERROR", false);
    }

    private static ResponseEntity<Map<String, Object>> error(
            HttpStatus status,
            String message,
            String errorCode,
            boolean retryable
    ) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("message", message == null || message.isBlank() ? "服务器错误" : message);
        body.put("errorCode", errorCode);
        body.put("retryable", retryable);
        String requestId = RequestContext.current();
        if (requestId != null && !requestId.isBlank()) {
            body.put("requestId", requestId);
        }
        return ResponseEntity.status(status).body(body);
    }
}
