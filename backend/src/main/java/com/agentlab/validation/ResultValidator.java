package com.agentlab.validation;

import com.agentlab.entity.Task;
import com.fasterxml.jackson.databind.JsonNode;

/**
 * 结果校验器：按执行器分派的结果体校验子类。
 *
 * <p>一个执行器对应一个实现，实现类用 {@link #executor()} 声明自己负责的 {@code task.executor}
 * 取值，由容器自动收集成 {@link ResultValidatorRegistry}。校验只约束结果体的形状，不碰
 * {@code worker_id}、{@code status}、租约与幂等——那些在公共协议校验与归属判定里。
 *
 * <p>{@code task} 是锁行读出的任务记录，载荷原样带出：校验器若要读 {@code payload.payload}
 * 自己读，平台不替它预先掏出某一个键。
 */
public interface ResultValidator {

    /** 本校验器负责的 {@code task.executor} 取值。同一个取值被两个实现声明则启动即失败。 */
    String executor();

    /**
     * 校验结果体；不合规抛
     * {@link com.agentlab.common.BadRequestException}，一律 400，文案由子类给出。
     *
     * <p>{@code status} 是请求体的 {@code ok} / {@code error}，只作形状规则的入参：
     * 「{@code ok} 必须带某个字段」这类规则只能看着它判；校验器不改 {@code status}，
     * 也不决定任务终态。
     */
    void validate(Task task, String status, JsonNode result);
}
