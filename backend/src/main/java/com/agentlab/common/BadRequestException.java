package com.agentlab.common;

/**
 * 请求体不合法（业务校验层面的 400）。由全局异常处理翻译成各端约定的错误体。
 *
 * <p>与 bean validation 的 {@code MethodArgumentNotValidException} 并存：
 * 注解能表达的就用注解，表达不了的语义（如「未知字段直接拒绝」）用本异常。
 */
public class BadRequestException extends RuntimeException {

    public BadRequestException(String message) {
        super(message);
    }
}
