package com.agentlab.dto;

import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;
import lombok.Data;

/**
 * 管理端创建实验的请求体。
 *
 * <p>只认这六个字段：其余字段（含 {@code experiment_id}、{@code status}、{@code created_at}）
 * 由 Jackson 默认宽松忽略，与其它管理端请求体一致。基础参数校验走 bean validation。
 */
@Data
public class CreateExperimentRequest {

    @NotBlank
    @Size(max = 128)
    private String name;

    private String description;

    @NotBlank
    private String agentConfigId;

    @NotBlank
    private String datasetId;

    /** 取数据集内前 N 条实例；必须 ≥ 1。 */
    @NotNull
    @Min(1)
    private Integer instanceCount;

    /** 每条实例的重复轮数；必须 ≥ 1。 */
    @NotNull
    @Min(1)
    private Integer repetitions;
}
