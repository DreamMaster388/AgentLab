package com.agentlab.dto;

import lombok.Data;

/**
 * 管理端创建实验的请求体。
 *
 * <p>只认这六个字段：其余字段（含 {@code experiment_id}、{@code status}、{@code created_at}）
 * 由 Jackson 默认宽松忽略，与其它管理端请求体一致。字段级的非空与范围校验在服务层做，
 * 用受控文案的 400，不挂 bean validation。
 */
@Data
public class CreateExperimentRequest {

    private String name;

    private String description;

    private String agentConfigId;

    private String datasetId;

    /** 取数据集内前 N 条实例；必须 ≥ 1。 */
    private Integer instanceCount;

    /** 每条实例的重复轮数；必须 ≥ 1。 */
    private Integer repetitions;
}
