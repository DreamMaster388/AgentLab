package com.agentlab.dto;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;
import lombok.Data;

import java.util.Map;

/**
 * 管理端新增配置的请求体。
 *
 * <p>只校验必填与长度；未知字段由 Jackson 默认宽松忽略，
 * 调用方提交的编号与时间戳即使出现也不会被采用。
 */
@Data
public class CreateAgentConfigRequest {

    @NotBlank
    @Size(max = 128)
    private String name;

    @Size(max = 512)
    private String description;

    @NotNull
    private Map<String, Object> config;
}
