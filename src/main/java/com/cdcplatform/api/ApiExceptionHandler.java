package com.cdcplatform.api;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.*;
import org.springframework.web.bind.MethodArgumentNotValidException;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;

import java.time.Instant;
import java.util.Map;

@RestControllerAdvice
public class ApiExceptionHandler {
    private static final Logger log = LoggerFactory.getLogger(ApiExceptionHandler.class);

    @ExceptionHandler({IllegalArgumentException.class, MethodArgumentNotValidException.class, HttpMessageNotReadableException.class})
    ResponseEntity<?> badRequest(Exception e) { return error(HttpStatus.BAD_REQUEST, e.getMessage()); }
    @ExceptionHandler(IllegalStateException.class)
    ResponseEntity<?> conflict(Exception e) { return error(HttpStatus.CONFLICT, e.getMessage()); }
    @ExceptionHandler(ResponseStatusException.class)
    ResponseEntity<?> responseStatus(ResponseStatusException e) { return error(HttpStatus.valueOf(e.getStatusCode().value()), e.getReason()); }
    @ExceptionHandler(Exception.class)
    ResponseEntity<?> serverError(Exception e, HttpServletRequest request, HttpServletResponse response) {
        // An SSE request may fail during async redispatch after its response has
        // already been committed. Do not try to serialize a JSON error into the
        // text/event-stream response; that creates a second converter failure.
        if (response.isCommitted() || "text/event-stream".equalsIgnoreCase(response.getContentType())
                || "/api/runtime/events".equals(request.getRequestURI())
                || request.getRequestURI().startsWith("/api/agent/messages/") )
            return ResponseEntity.status(HttpStatus.INTERNAL_SERVER_ERROR).build();
        // 500 绝不回显原始异常消息：SQLException 常带表名、列名、SQL 片段甚至连接串，
        // 等于把 schema 送给调用方。详细堆栈进日志，用 request-id 把两者串起来。
        String requestId = String.valueOf(request.getAttribute("request-id"));
        log.error("未处理异常 requestId={} {} {}", requestId, request.getMethod(), request.getRequestURI(), e);
        String hint = "null".equals(requestId) || requestId.isBlank() ? "" : "（追踪号 " + requestId + "）";
        return error(HttpStatus.INTERNAL_SERVER_ERROR, "服务内部错误，请稍后重试" + hint);
    }
    private ResponseEntity<?> error(HttpStatus status, String message) {
        return ResponseEntity.status(status).body(Map.of("timestamp", Instant.now(), "status", status.value(), "error", message == null ? status.getReasonPhrase() : message));
    }
}
