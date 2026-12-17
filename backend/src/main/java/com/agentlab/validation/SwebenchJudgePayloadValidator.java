package com.agentlab.validation;

import com.agentlab.common.BadRequestException;
import org.springframework.stereotype.Component;

import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * {@code swebench_judge} 载荷的手写校验器：生成载荷八字段原样加上 {@code model_patch}。
 *
 * <p>判分任务不由管理端创建，载荷是从生成载荷与生成结果体拼出来的；这里仍然跑一遍严格校验，
 * 理由与 {@link SwebenchPayloadValidator} 一致——它是判分任务入队前的对称入站边界，拼错了
 * 就在事务里 400，而不是让 worker 领到一份缺字段的判分载荷。
 *
 * <p>规则与 {@code contracts/schemas/task-envelope.schema.json} 的
 * {@code $defs.swebench_judge_payload} 一一对应：九字段必填、类型正确、拒绝未知字段；
 * {@code model_patch} 是字符串、允许空串。
 */
@Component
public class SwebenchJudgePayloadValidator {

    /** 与生成载荷的 {@code instance_id} 同一条约束。 */
    private static final Pattern INSTANCE_ID = Pattern.compile("^[A-Za-z0-9_.-]+__[A-Za-z0-9_.-]+-[0-9]+$");

    private static final Set<String> REQUIRED_KEYS = new LinkedHashSet<>(List.of(
            "instance_id", "image", "problem_statement", "eval_script",
            "test_patch", "test_files", "FAIL_TO_PASS", "PASS_TO_PASS", "model_patch"));

    /**
     * 校验不通过时抛 {@link BadRequestException}，文案带上出问题的字段名。
     */
    public void validate(Map<String, Object> payload) {
        if (payload == null) {
            throw new BadRequestException("payload 必填");
        }

        for (String key : REQUIRED_KEYS) {
            if (!payload.containsKey(key)) {
                throw new BadRequestException("payload." + key + " 必填");
            }
        }

        for (String key : payload.keySet()) {
            if (!REQUIRED_KEYS.contains(key)) {
                throw new BadRequestException("payload." + key + " 是未知字段");
            }
        }

        requireNonBlankString(payload, "instance_id");
        String instanceId = String.valueOf(payload.get("instance_id"));
        if (!INSTANCE_ID.matcher(instanceId).matches()) {
            throw new BadRequestException(
                    "payload.instance_id 格式不合法，应形如 <owner>__<repo>-<pr_number>");
        }

        requireNonBlankString(payload, "image");
        requireNonBlankString(payload, "problem_statement");
        requireNonBlankString(payload, "eval_script");

        // test_patch 与 model_patch 都允许空串
        requireString(payload, "test_patch");
        requireString(payload, "model_patch");

        requireStringArray(payload, "test_files");
        requireStringArray(payload, "FAIL_TO_PASS");
        requireStringArray(payload, "PASS_TO_PASS");
    }

    private static void requireNonBlankString(Map<String, Object> payload, String key) {
        Object value = payload.get(key);
        if (!(value instanceof String text)) {
            throw new BadRequestException("payload." + key + " 必须是字符串");
        }
        if (text.isBlank()) {
            throw new BadRequestException("payload." + key + " 不能为空");
        }
    }

    private static void requireString(Map<String, Object> payload, String key) {
        if (!(payload.get(key) instanceof String)) {
            throw new BadRequestException("payload." + key + " 必须是字符串");
        }
    }

    private static void requireStringArray(Map<String, Object> payload, String key) {
        if (!(payload.get(key) instanceof List<?> items)) {
            throw new BadRequestException("payload." + key + " 必须是字符串数组");
        }
        for (Object item : items) {
            if (!(item instanceof String text) || text.isBlank()) {
                throw new BadRequestException("payload." + key + " 的元素必须是非空字符串");
            }
        }
    }
}
