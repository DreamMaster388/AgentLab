package com.agentlab.common;

/**
 * 状态冲突（如被引用而禁止删除）。由全局异常处理翻译成 409。
 */
public class ConflictException extends RuntimeException {

    public ConflictException(String message) {
        super(message);
    }
}
