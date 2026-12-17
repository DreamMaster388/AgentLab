package com.agentlab.validation;

import com.agentlab.common.BadRequestException;
import org.springframework.stereotype.Component;

import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * {@code swebench_generate} 载荷的手写校验器。
 *
 * <p>规则与 {@code contracts/schemas/task-envelope.schema.json} 的
 * {@code $defs.swebench_generate_payload} 一一对应：十六个字段必填、类型正确、
 * {@code instance_id} 有格式约束、拒绝未知字段（含金标 {@code patch} 与判分输入
 * {@code model_patch}）。允许空串的只有 {@code test_patch} / {@code hints_text} /
 * {@code difficulty}；两个测试数组允许空数组但元素必须是空字符串以外。
 *
 * <p>校验通过后载荷原样入库，不裁剪键、不做归一化。
 */
@Component
public class SwebenchPayloadValidator {

    /** {@code <owner>__<repo>-<pr_number>}，与契约的 pattern 完全一致。 */
    private static final Pattern INSTANCE_ID = Pattern.compile("^[A-Za-z0-9_.-]+__[A-Za-z0-9_.-]+-[0-9]+$");

    /** 必须是非空字符串的字段（image / 文本 / 仓库与版本信息 / 时间）。 */
    private static final List<String> NON_BLANK_STRINGS = List.of(
            "instance_id", "image", "problem_statement", "eval_script",
            "repo", "version", "log_parser", "eval_type",
            "base_commit", "environment_setup_commit", "created_at");

    /** 允许空串的字符串字段：部分数据集记录没有这些内容。 */
    private static final List<String> BLANKABLE_STRINGS = List.of(
            "test_patch", "hints_text", "difficulty");

    /** 允许空数组、但元素必须是非空字符串的字符串数组字段。 */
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
