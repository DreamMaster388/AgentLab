package com.agentlab.entity;

import lombok.Data;

/**
 * 完成判定所需的快照，由一条 {@code SELECT ... FOR UPDATE} 读出。
 *
 * <p>{@code leaseExpired} 由数据库时钟比较得出（{@code lease_expires_at <= NOW(3)}）；
 * {@code attempt} 与请求里的 {@code attempt} 一起决定这次提交属于哪一次领取；{@code executor}
 * 用来挑选结果校验器。
 */
@Data
public class TaskCompleteState {

    private String status;

    private String workerId;

    /** 库里当前的尝试编号：幂等 200 与过期回收都要读它。 */
    private Integer attempt;

    private String executor;

    /** 租约是否已到期（含恰好到期）；只有 {@code claimed} 的行才有值。 */
    private Boolean leaseExpired;
}
