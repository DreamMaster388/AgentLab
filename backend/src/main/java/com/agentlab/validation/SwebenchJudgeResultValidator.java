package com.agentlab.validation;

import com.agentlab.common.BadRequestException;
import com.fasterxml.jackson.databind.JsonNode;
import org.springframework.stereotype.Component;

/**
 * {@code swebench_judge} 的结果校验器。
 *
 * <p>{@code status = ok} 要求 {@code result.resolved} 是布尔值——判分结论就落在这一个字段上。
 * {@code status = error} 不要求结论，其余字段一律不校验、未知字段放行。
 */
@Component
public class SwebenchJudgeResultValidator implements ResultValidator {

    public static final String EXECUTOR = "swebench_judge";

    @Override
    public String executor() {
        return EXECUTOR;
    }

    @Override
    public void validate(String status, JsonNode result) {
        if ("ok".equals(status)) {
            requireResolved(result);
        }
    }

    private static void requireResolved(JsonNode result) {
        JsonNode resolved = result.get("resolved");
        if (resolved == null || resolved.isNull()) {
            throw new BadRequestException("result.resolved 必填");
        }
        if (!resolved.isBoolean()) {
            throw new BadRequestException("result.resolved 必须是布尔值");
        }
    }
}
