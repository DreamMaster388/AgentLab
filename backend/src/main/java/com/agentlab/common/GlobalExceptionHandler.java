package com.agentlab.common;

import jakarta.servlet.http.HttpServletRequest;
import lombok.extern.slf4j.Slf4j;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.validation.FieldError;
import org.springframework.web.HttpRequestMethodNotSupportedException;
import org.springframework.web.bind.MethodArgumentNotValidException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.method.HandlerMethod;
import org.springframework.web.method.annotation.MethodArgumentTypeMismatchException;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.stream.Collectors;

/**
 * 全局错误形状。
 *
 * <p>管理端与 worker 端的错误体不同，分流依据是<b>处理该请求的控制器所属包</b>，
 * 不是 URL 前缀——这样某个端点换路径时不会串形状：
 *
 * <ul>
 *   <li>{@code com.agentlab.controller.admin} → {@link ApiResult} 包装体</li>
 *   <li>{@code com.agentlab.controller.worker} → 只含 {@code detail} 的裸对象</li>
 * </ul>
 */
@Slf4j
@RestControllerAdvice
public class GlobalExceptionHandler {

    private static final String ADMIN_PACKAGE = "com.agentlab.controller.admin";

    @ExceptionHandler(NotFoundException.class)
    public ResponseEntity<Object> handleNotFound(NotFoundException ex, HandlerMethod handlerMethod) {
        return error(HttpStatus.NOT_FOUND, ex.getMessage(), handlerMethod);
    }

    @ExceptionHandler(ConflictException.class)
    public ResponseEntity<Object> handleConflict(ConflictException ex, HandlerMethod handlerMethod) {
        return error(HttpStatus.CONFLICT, ex.getMessage(), handlerMethod);
    }

    @ExceptionHandler(LeaseLostException.class)
    public ResponseEntity<Object> handleLeaseLost(LeaseLostException ex, HandlerMethod handlerMethod) {
        return error(HttpStatus.GONE, ex.getMessage(), handlerMethod);
    }

    @ExceptionHandler(BadRequestException.class)
    public ResponseEntity<Object> handleBadRequest(BadRequestException ex, HandlerMethod handlerMethod) {
        return error(HttpStatus.BAD_REQUEST, ex.getMessage(), handlerMethod);
    }

    /**
     * 下游暂时不可用：worker 应按退避重试，不能当成致命错误退出。
     */
    @ExceptionHandler(ServiceUnavailableException.class)
    public ResponseEntity<Object> handleServiceUnavailable(ServiceUnavailableException ex,
                                                            HandlerMethod handlerMethod) {
        return error(HttpStatus.SERVICE_UNAVAILABLE, ex.getMessage(), handlerMethod);
    }

    @ExceptionHandler(MethodArgumentNotValidException.class)
    public ResponseEntity<Object> handleInvalidBody(MethodArgumentNotValidException ex, HandlerMethod handlerMethod) {
        String message = ex.getBindingResult().getFieldErrors().stream()
                .map(GlobalExceptionHandler::describe)
                .collect(Collectors.joining("; "));
        return error(HttpStatus.BAD_REQUEST, message.isBlank() ? "请求体不合法" : message, handlerMethod);
    }

    @ExceptionHandler(HttpMessageNotReadableException.class)
    public ResponseEntity<Object> handleUnreadableBody(HttpMessageNotReadableException ex, HandlerMethod handlerMethod) {
        return error(HttpStatus.BAD_REQUEST, "请求体不合法", handlerMethod);
    }

    /**
     * 查询参数类型不匹配（如 {@code page=abc}）是调用方错误，不能落到 500。
     */
    @ExceptionHandler(MethodArgumentTypeMismatchException.class)
    public ResponseEntity<Object> handleTypeMismatch(MethodArgumentTypeMismatchException ex,
                                                     HandlerMethod handlerMethod) {
        return error(HttpStatus.BAD_REQUEST, "参数 " + ex.getName() + " 不合法", handlerMethod);
    }

    @ExceptionHandler(HttpRequestMethodNotSupportedException.class)
    public ResponseEntity<Object> handleMethodNotSupported(HttpRequestMethodNotSupportedException ex,
                                                           HttpServletRequest request) {
        // 方法不匹配发生在处理器方法选中之前，拿不到 HandlerMethod；按管理端 URL 前缀定错误体形状
        boolean admin = request.getRequestURI().startsWith("/api/admin/");
        return error(HttpStatus.METHOD_NOT_ALLOWED, "请求方法不支持", admin);
    }

    @ExceptionHandler(Exception.class)
    public ResponseEntity<Object> handleUnexpected(Exception ex, HandlerMethod handlerMethod) {
        log.error("未预期的错误", ex);
        return error(HttpStatus.INTERNAL_SERVER_ERROR, "服务器内部错误", handlerMethod);
    }

    private static String describe(FieldError error) {
        String reason = error.getDefaultMessage() == null ? "不合法" : error.getDefaultMessage();
        return error.getField() + " " + reason;
    }

    /**
     * 按控制器所属包决定错误体形状。
     */
    private static ResponseEntity<Object> error(HttpStatus status, String message, HandlerMethod handlerMethod) {
        return error(status, message, handlerMethod != null && isAdmin(handlerMethod));
    }

    private static ResponseEntity<Object> error(HttpStatus status, String message, boolean admin) {
        Object body;
        if (admin) {
            body = ApiResult.fail(status.value(), message);
        } else {
            Map<String, Object> detail = new LinkedHashMap<>();
            detail.put("detail", message);
            body = detail;
        }
        return ResponseEntity.status(status).body(body);
    }

    private static boolean isAdmin(HandlerMethod handlerMethod) {
        return handlerMethod.getBeanType().getPackageName().startsWith(ADMIN_PACKAGE);
    }
}
