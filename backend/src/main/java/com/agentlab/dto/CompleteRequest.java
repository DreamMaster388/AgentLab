package com.agentlab.dto;

import com.fasterxml.jackson.annotation.JsonIgnore;
import com.fasterxml.jackson.databind.JsonNode;
import jakarta.validation.constraints.AssertTrue;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;
import lombok.Data;

/**
 * worker 回传结果的请求。
 *
 * <p>基础参数校验走 bean validation；未知字段忽略，结果体内部字段由对应执行器的
 * 结果校验器按需检查。
 */
@Data
public class CompleteRequest {

    @NotBlank
    @Size(max = 128)
    private String workerId;

    @NotNull
    @Min(1)
    private Integer attempt;

    @NotBlank
    @Pattern(regexp = "ok|error", message = "status 只能是 ok 或 error")
    private String status;

    @NotNull(message = "result 必填")
    private JsonNode result;

    @AssertTrue(message = "result 必须是 JSON 对象")
    @JsonIgnore
    public boolean isResultObject() {
        return result != null && result.isObject();
    }
}
