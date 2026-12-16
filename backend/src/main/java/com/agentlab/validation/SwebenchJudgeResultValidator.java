package com.agentlab.validation;

import com.agentlab.common.BadRequestException;
import com.agentlab.entity.Task;
import com.fasterxml.jackson.databind.JsonNode;
import org.springframework.stereotype.Component;

/**
 * {@code swebench_judge} 的结果校验器。
 *
 * <p>{@code result.instance_id} 恒校验：非空字符串且等于任务载荷里的那个。{@code status = ok}
 * 还要求 {@code result.resolved} 是布尔值——判分结论就落在这一个字段上，缺它或类型错等于
 * 没有判分结论；{@code status = error} 只校验 {@code instance_id}（判分没跑完时本来就可能
 * 没有结论）。其余字段一律不校验、未知字段放行。
 */
@Component
public class SwebenchJudgeResultValidator implements ResultValidator {

    public static final String EXECUTOR = "swebench_judge";

    @Override
    public String executor() {
        return EXECUTOR;
    }

    @Override
    public void validate(Task task, String status, JsonNode result) {
        JsonNode instanceId = result.get("instance_id");
        if (instanceId == null || instanceId.isNull()) {
            throw new BadRequestException("result.instance_id 必填");
        }
        if (!instanceId.isTextual()) {
            throw new BadRequestException("result.instance_id 必须是字符串");
        }
        String submitted = instanceId.textValue();
        if (submitted.isBlank()) {
            throw new BadRequestException("result.instance_id 不能为空");
        }
        Object payloadInstanceId = task.getPayload() == null ? null : task.getPayload().get("instance_id");
        if (!(payloadInstanceId instanceof String expected) || !submitted.equals(expected)) {
            throw new BadRequestException("result.instance_id 与任务载荷不一致");
        }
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
