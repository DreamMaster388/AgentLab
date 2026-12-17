package com.agentlab.validation;

import com.agentlab.common.BadRequestException;
import com.agentlab.entity.Task;
import com.fasterxml.jackson.databind.JsonNode;
import org.springframework.stereotype.Component;

/**
 * {@code swebench_generate} 的结果校验器。
 *
 * <p>只要求结果体里的 {@code instance_id} 是非空字符串且等于任务载荷里的那个；其余字段一律
 * 不校验、未知字段放行。返回同一个实例编号是最小的一致性要求：结果与任务错配比结果缺字段更
 * 难在事后发现。格式正则不再跑——比对相等已经足够。
 */
@Component
public class SwebenchGenerateResultValidator implements ResultValidator {

    public static final String EXECUTOR = "swebench_generate";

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
            requireModelPatch(result);
        }
    }

    /**
     * {@code status = ok} 的提交必须带字符串 {@code model_patch}（允许空串，空补丁是有效结果）：
     * 判分任务的输入就来自它，缺字段是 worker 的 bug，不能静默按空补丁继续。
     * {@code status = error} 不要求该字段——失败时本来就可能产不出补丁。
     */
    private static void requireModelPatch(JsonNode result) {
        JsonNode modelPatch = result.get("model_patch");
        if (modelPatch == null || modelPatch.isNull()) {
            throw new BadRequestException("result.model_patch 必填");
        }
        if (!modelPatch.isTextual()) {
            throw new BadRequestException("result.model_patch 必须是字符串");
        }
    }
}
