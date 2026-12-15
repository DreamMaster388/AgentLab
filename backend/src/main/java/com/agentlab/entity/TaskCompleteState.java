package com.agentlab.entity;

import lombok.Data;

/**
 * 完成判定所需的快照，由一条 {@code SELECT ... FOR UPDATE} 读出。
 *
 * <p>{@code leaseExpired} 由数据库时钟比较得出（{@code lease_expires_at <= NOW(3)}）；
 * {@code executor} 用来挑选结果校验器，{@code payload} 原样带出给校验器读，不在 SQL 里
 * 预先掏出某一个键——那是校验器自己的事。
 */
@Data
public class TaskCompleteState {

    private String status;

    private String workerId;

    private String executor;

    /** 任务的 JSON 载荷原样带出，供结果校验器读取。 */
    private String payload;

    /** 租约是否已到期（含恰好到期）；只有 {@code claimed} 的行才有值。 */
    private Boolean leaseExpired;
}
