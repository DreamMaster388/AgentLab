package com.agentlab.dto;

import jakarta.validation.constraints.DecimalMax;
import jakarta.validation.constraints.DecimalMin;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotEmpty;
import jakarta.validation.constraints.Size;
import lombok.Data;

import java.math.BigDecimal;
import java.util.List;

/**
 * worker 领取任务的能力声明。
 *
 * <p>基础参数校验走 bean validation；未知字段、未知执行器与重复执行器
 * 都不拒绝（查询匹配不到就返回 204）。
 */
@Data
public class ClaimRequest {

    @NotBlank
    @Size(max = 128)
    private String workerId;

    @NotEmpty
    private List<@NotBlank String> executors;

    /** 可缺省，缺省值 30 秒。 */
    @DecimalMin("0")
    @DecimalMax("60")
    private BigDecimal waitSeconds;

    public BigDecimal waitSecondsOrDefault() {
        return waitSeconds == null ? BigDecimal.valueOf(30) : waitSeconds;
    }
}
