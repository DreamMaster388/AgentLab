package com.agentlab.entity;

import lombok.Data;

/**
 * 完成判定所需的快照，由一条 {@code SELECT ... FOR UPDATE} 读出。
 *
 * <p>{@code leaseExpired} 由数据库时钟比较得出（{@code lease_expires_at <= NOW(3)}）；
 * {@code attempt} 与请求里的 {@code attempt} 一起决定这次提交属于哪一次领取；{@code executor}
 * 用来挑选结果校验器，{@code payload} 原样带出给校验器读，不在 SQL 里预先掏出某一个键——
 * 那是校验器自己的事。
 */
@Data
public class TaskCompleteState {

    private String status;

    private String workerId;

    /** 库里当前的尝试编号：幂等 200 与过期回收都要读它。 */
    private Integer attempt;

    private String executor;

    /** 任务的数据集编号与实例编号：判分入队时按这两列回读同一数据集实例。 */
    private String datasetId;

    private String instanceId;

    /** 任务的所属实验与重复轮次：判分任务继承来源生成任务的这一对值。 */
    private String experimentId;

    private Integer repetition;

    /** 任务的 JSON 载荷原样带出，供结果校验器读取。 */
    private String payload;

    /** 租约是否已到期（含恰好到期）；只有 {@code claimed} 的行才有值。 */
    private Boolean leaseExpired;
}
