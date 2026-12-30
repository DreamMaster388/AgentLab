package com.agentlab.validation;

import com.agentlab.common.BadRequestException;
import com.fasterxml.jackson.databind.JsonNode;
import org.springframework.stereotype.Component;

/**
 * {@code swebench_generate} 的结果校验器。
 *
 * <p>成功提交只需带字符串 {@code model_patch}：判分任务要靠它组装输入，缺了就建不出判分
 * 任务。结果与任务的对应关系由 {@code task_id} 本身就是唯一凭据，不再要求结果里重复
 * {@code instance_id}。
 */
@Component
public class SwebenchGenerateResultValidator implements ResultValidator {

    public static final String EXECUTOR = "swebench_generate";

    @Override
    public String executor() {
        return EXECUTOR;
    }

    @Override
    public void validate(String status, JsonNode result) {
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
