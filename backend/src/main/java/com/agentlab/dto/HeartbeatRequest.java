package com.agentlab.dto;

import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;
import lombok.Data;

/**
 * worker 续租请求。基础参数校验走 bean validation，多余字段忽略。
 */
@Data
public class HeartbeatRequest {

    @NotBlank
    @Size(max = 128)
    private String workerId;

    @NotNull
    @Min(1)
    private Integer attempt;
}
