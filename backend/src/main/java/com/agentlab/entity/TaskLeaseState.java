package com.agentlab.entity;

import lombok.Data;

/**
 * 续租判定所需的租约快照，由一条 {@code SELECT ... FOR UPDATE} 读出。
 *
 * <p>只取判定要用的值：{@code leaseExpired} 由数据库时钟比较得出
 * （{@code lease_expires_at <= NOW(3)}），不在应用侧再算一次，避免两个时钟给出两个结论。
 * {@code attempt} 与请求里的 {@code attempt} 一起决定这次心跳属于哪一次领取。
 */
@Data
public class TaskLeaseState {

    private String status;

    private String workerId;

    /** 库里当前的尝试编号：过期回收与请求判定都要读它。 */
    private Integer attempt;

    /** 租约是否已到期（含恰好到期）；只有 {@code claimed} 的行才有值。 */
    private Boolean leaseExpired;
}
