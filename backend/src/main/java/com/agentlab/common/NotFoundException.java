package com.agentlab.common;

/**
 * 资源不存在。由全局异常处理翻译成各端约定的错误体。
 */
public class NotFoundException extends RuntimeException {

    public NotFoundException(String message) {
        super(message);
    }
}
