package com.agentlab.common;

/**
 * 租约已失效（任务已被标记 expired 或已完成）。由全局异常处理翻译成 410，
 * worker 应停止该任务并丢弃本次结果。
 */
public class LeaseLostException extends RuntimeException {

    public LeaseLostException(String message) {
        super(message);
    }
}
