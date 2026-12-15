package com.agentlab.service;

import com.agentlab.common.BadRequestException;
import com.fasterxml.jackson.databind.JsonNode;
import org.springframework.stereotype.Component;

import java.math.BigDecimal;
import java.util.LinkedHashSet;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * 执行结果（{@code POST /api/tasks/{task_id}/complete} 请求体）的手写校验器。
 *
 * <p>规则与 {@code contracts/schemas/task-result.schema.json} 一一对应：九个字段必填、
 * 未知字段直接拒绝、{@code status} 与 {@code error} 的联动约束（{@code ok} 必须空串、
 * {@code error} 必须非空）。入参是 JSON 树，理由与其它校验器一致：绑定会静默丢弃未知字段，
 * 分不清「缺失」与「被忽略」。
 */
@Component
public class CompleteResultValidator {

    private static final Set<String> KNOWN_FIELDS = new LinkedHashSet<>(Set.of(
            "worker_id", "status", "instance_id", "model_patch", "error",
            "steps", "tokens", "total_cost", "duration_seconds"));

    private static final Pattern INSTANCE_ID = Pattern.compile("^[A-Za-z0-9_.-]+__[A-Za-z0-9_.-]+-[0-9]+$");

    private static final int MAX_WORKER_ID = 128;

    private static final BigDecimal MAX_TOTAL_COST = new BigDecimal("99999999.9999");

    /**
     * 校验并归一化；不合规抛 {@link BadRequestException}。
     */
    public CompleteResult validate(JsonNode body) {
        if (body == null || !body.isObject()) {
            throw new BadRequestException("请求体必须是 JSON 对象");
        }

        var fieldNames = body.fieldNames();
        while (fieldNames.hasNext()) {
            String field = fieldNames.next();
            if (!KNOWN_FIELDS.contains(field)) {
                throw new BadRequestException(field + " 是未知字段");
            }
        }
        for (String field : KNOWN_FIELDS) {
            if (!body.has(field)) {
                throw new BadRequestException(field + " 必填");
            }
        }

        String workerId = requireWorkerId(body.get("worker_id"));
        String status = requireStatus(body.get("status"));
        String instanceId = requireInstanceId(body.get("instance_id"));
        String modelPatch = requireString(body.get("model_patch"), "model_patch");
        String error = requireString(body.get("error"), "error");
        long steps = requireNonNegativeInteger(body.get("steps"), "steps", Integer.MAX_VALUE);
        long tokens = requireNonNegativeInteger(body.get("tokens"), "tokens", Long.MAX_VALUE);
        BigDecimal totalCost = requireNonNegativeNumber(body.get("total_cost"), "total_cost");
        BigDecimal durationSeconds = requireNonNegativeNumber(body.get("duration_seconds"), "duration_seconds");
        if (totalCost.compareTo(MAX_TOTAL_COST) > 0) {
            throw new BadRequestException("total_cost 超出可存储范围");
        }
        if (!Double.isFinite(durationSeconds.doubleValue())) {
            throw new BadRequestException("duration_seconds 超出可存储范围");
        }

        // status 与 error 的联动：ok 必须空串、error 必须非空，平台靠它区分「空补丁」与「执行失败」
        if ("ok".equals(status) && !error.isEmpty()) {
            throw new BadRequestException("status 为 ok 时 error 必须为空串");
        }
        if ("error".equals(status) && error.isEmpty()) {
            throw new BadRequestException("status 为 error 时 error 不能为空");
        }

        return new CompleteResult(workerId, status, instanceId, modelPatch, error,
                steps, tokens, totalCost, durationSeconds);
    }

    private static String requireWorkerId(JsonNode node) {
        if (!node.isTextual()) {
            throw new BadRequestException("worker_id 必须是字符串");
        }
        String workerId = node.textValue();
        if (workerId.isBlank()) {
            throw new BadRequestException("worker_id 不能为空");
        }
        if (workerId.length() > MAX_WORKER_ID) {
            throw new BadRequestException("worker_id 长度不能超过 " + MAX_WORKER_ID);
        }
        return workerId;
    }

    private static String requireStatus(JsonNode node) {
        if (!node.isTextual()) {
            throw new BadRequestException("status 必须是字符串");
        }
        String status = node.textValue();
        if (!"ok".equals(status) && !"error".equals(status)) {
            throw new BadRequestException("status 只能是 ok 或 error");
        }
        return status;
    }

    private static String requireInstanceId(JsonNode node) {
        if (!node.isTextual()) {
            throw new BadRequestException("instance_id 必须是字符串");
        }
        String instanceId = node.textValue();
        if (instanceId.isEmpty()) {
            throw new BadRequestException("instance_id 不能为空");
        }
        if (!INSTANCE_ID.matcher(instanceId).matches()) {
            throw new BadRequestException("instance_id 格式不合法，应形如 <owner>__<repo>-<pr_number>");
        }
        return instanceId;
    }

    private static String requireString(JsonNode node, String field) {
        if (node.isNull() || !node.isTextual()) {
            throw new BadRequestException(field + " 必须是字符串");
        }
        return node.textValue();
    }

    private static long requireNonNegativeInteger(JsonNode node, String field, long max) {
        if (node.isNull() || !node.isIntegralNumber()) {
            throw new BadRequestException(field + " 必须是整数");
        }
        if (!node.canConvertToLong()) {
            throw new BadRequestException(field + " 超出可存储范围");
        }
        long value = node.longValue();
        if (value < 0) {
            throw new BadRequestException(field + " 不能为负数");
        }
        if (value > max) {
            throw new BadRequestException(field + " 超出可存储范围");
        }
        return value;
    }

    private static BigDecimal requireNonNegativeNumber(JsonNode node, String field) {
        if (node.isNull() || !node.isNumber()) {
            throw new BadRequestException(field + " 必须是数字");
        }
        BigDecimal value;
        try {
            value = node.decimalValue();
        } catch (NumberFormatException ex) {
            throw new BadRequestException(field + " 数值超出范围");
        }
        if (value.signum() < 0) {
            throw new BadRequestException(field + " 不能为负数");
        }
        return value;
    }

    /**
     * 校验通过的执行结果。{@code error} 在 {@code status = ok} 时是空串，落库时再转成 NULL。
     */
    public record CompleteResult(String workerId,
                                 String status,
                                 String instanceId,
                                 String modelPatch,
                                 String error,
                                 long steps,
                                 long tokens,
                                 BigDecimal totalCost,
                                 BigDecimal durationSeconds) {
    }
}
