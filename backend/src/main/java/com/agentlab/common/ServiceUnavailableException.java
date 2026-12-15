package com.agentlab.common;

/**
 * 依赖的下游暂时不可用（如数据库取不到连接）。由全局异常处理翻译成各端约定的错误体。
 *
 * <p>与 500 的区别在语义：500 表示平台自身有 bug，重试无益；本异常表示「现在不行，
 * 稍后按退避重试可能成功」，worker 侧据此决定是否重试。
 */
public class ServiceUnavailableException extends RuntimeException {

    public ServiceUnavailableException(String message) {
        super(message);
    }
}
