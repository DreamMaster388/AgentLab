package com.agentlab.entity;

import lombok.Data;

/**
 * 完成判定所需的快照，由一条 {@code SELECT ... FOR UPDATE} 读出。
 *
 * <p>{@code leaseExpired} 由数据库时钟比较得出（{@code lease_expires_at <= NOW(3)}），
 * {@code instanceId} 取自载荷 JSON，不在应用侧反序列化整份载荷再取。
 */
@Data
public class TaskCompleteState {

    private String status;

    private String workerId;

    private String instanceId;

    /** 租约是否已到期（含恰好到期）；只有 {@code claimed} 的行才有值。 */
    private Boolean leaseExpired;
}
