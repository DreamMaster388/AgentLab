package com.agentlab.validation;

import com.agentlab.common.BadRequestException;
import org.springframework.stereotype.Component;

import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * {@code swebench_judge} 载荷的手写校验器：生成载荷十六字段原样加上 {@code model_patch}。
 *
 * <p>判分任务不由管理端创建，载荷是从数据集实例与生成结果体拼出来的；这里仍然跑一遍严格
 * 校验，理由与 {@link SwebenchPayloadValidator} 一致——它是判分任务入队前的入站边界，
 * 拼错了就在事务里 400，而不是让 worker 领到一份缺字段的判分载荷。
 *
 * <p>规则与 {@code contracts/schemas/task-envelope.schema.json} 的
 * {@code $defs.swebench_judge_payload} 一一对应：十七个字段必填、类型正确、拒绝未知字段；
 * {@code model_patch} 是字符串、允许空串。
 */
@Component
public class SwebenchJudgePayloadValidator {

    /** 与生成载荷的 {@code instance_id} 同一条约束。 */
    private static final Pattern INSTANCE_ID = Pattern.compile("^[A-Za-z0-9_.-]+__[A-Za-z0-9_.-]+-[0-9]+$");

    private static final List<String> NON_BLANK_STRINGS = List.of(
            "instance_id", "image", "problem_statement", "eval_script",
            "repo", "version", "log_parser", "eval_type",
            "base_commit", "environment_setup_commit", "created_at");

    /** {@code model_patch} 是判分专有的可空串字段，与 {@code test_patch} 同类。 */
    private static final List<String> BLANKABLE_STRINGS = List.of(
            "test_patch", "hints_text", "difficulty", "model_patch");

    private static final List<String> STRING_ARRAYS = List.of("FAIL_TO_PASS", "PASS_TO_PASS");

    private static final Set<String> REQUIRED_KEYS;

    static {
        Set<String> keys = new LinkedHashSet<>();
        keys.addAll(NON_BLANK_STRINGS);
        keys.addAll(BLANKABLE_STRINGS);
        keys.addAll(STRING_ARRAYS);
        REQUIRED_KEYS = Set.copyOf(keys);
    }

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

        for (String key : NON_BLANK_STRINGS) {
            requireNonBlankString(payload, key);
        }
        String instanceId = String.valueOf(payload.get("instance_id"));
        if (!INSTANCE_ID.matcher(instanceId).matches()) {
            throw new BadRequestException(
                    "payload.instance_id 格式不合法，应形如 <owner>__<repo>-<pr_number>");
        }

        for (String key : BLANKABLE_STRINGS) {
            requireString(payload, key);
        }

        for (String key : STRING_ARRAYS) {
            requireStringArray(payload, key);
        }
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
