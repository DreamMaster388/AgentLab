package com.agentlab.service;

import com.agentlab.common.BadRequestException;
import com.fasterxml.jackson.databind.JsonNode;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/**
 * 能力声明（{@code POST /api/tasks/claim} 请求体）的手写校验器。
 *
 * <p>规则与 {@code contracts/schemas/capability.schema.json} 一一对应，但不夹紧也不忽略：
 * 未知字段、重复执行器、越界的 {@code wait_seconds} 一律拒绝。之所以不用 bean validation，
 * 与载荷校验器同因（ADR 0004）：注解表达不了「未知字段直接拒绝」，且通用错误文案与契约对不上。
 *
 * <p>入参是已反序列化的 JSON 树，因此能分辨「字段缺失」「类型不对」「值越界」三种情况，
 * 分不清就无法给出与契约一致的 400 文案。
 */
@Component
@RequiredArgsConstructor
public class CapabilityValidator {

    /** 与契约 {@code $defs.executor} 的枚举一致；本轮队列只产生前者。 */
    private static final Set<String> EXECUTORS = new LinkedHashSet<>(List.of("swebench_generate", "swebench_judge"));

    private static final Set<String> KNOWN_FIELDS = new LinkedHashSet<>(List.of("worker_id", "executors", "wait_seconds"));

    private static final int MAX_WORKER_ID = 128;

    private static final BigDecimal MAX_WAIT_SECONDS = BigDecimal.valueOf(60);

    /**
     * 校验并归一化成 {@link Capability}；不合规抛 {@link BadRequestException}。
     */
    public Capability validate(JsonNode body) {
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

        String workerId = requireWorkerId(body.get("worker_id"));
        List<String> executors = requireExecutors(body.get("executors"));
        BigDecimal waitSeconds = requireWaitSeconds(body.get("wait_seconds"));

        return new Capability(workerId, executors, waitSeconds);
    }

    private static String requireWorkerId(JsonNode node) {
        if (node == null || node.isNull()) {
            throw new BadRequestException("worker_id 必填");
        }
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

    private static List<String> requireExecutors(JsonNode node) {
        if (node == null || node.isNull()) {
            throw new BadRequestException("executors 必填");
        }
        if (!node.isArray()) {
            throw new BadRequestException("executors 必须是数组");
        }
        if (node.isEmpty()) {
            throw new BadRequestException("executors 至少包含一个执行器");
        }

        List<String> executors = new ArrayList<>();
        for (JsonNode item : node) {
            if (!item.isTextual()) {
                throw new BadRequestException("executors 的元素必须是字符串");
            }
            String executor = item.textValue();
            if (!EXECUTORS.contains(executor)) {
                throw new BadRequestException("executors 含未知执行器: " + executor);
            }
            if (executors.contains(executor)) {
                throw new BadRequestException("executors 不能重复: " + executor);
            }
            executors.add(executor);
        }
        return List.copyOf(executors);
    }

    /**
     * {@code wait_seconds} 可缺省（默认 30），允许小数，闭区间 0～60；越界拒绝而不夹紧，
     * 因为夹紧会让调用方以为自己的配置生效了。
     */
    private static BigDecimal requireWaitSeconds(JsonNode node) {
        if (node == null) {
            return BigDecimal.valueOf(30);
        }
        if (!node.isNumber()) {
            throw new BadRequestException("wait_seconds 必须是数字");
        }
        BigDecimal waitSeconds;
        try {
            waitSeconds = node.decimalValue();
        } catch (NumberFormatException ex) {
            // 1e309 这类超出 double 表示范围的 JSON 数字会解析成 Infinity，无法转成 BigDecimal
            throw new BadRequestException("wait_seconds 必须在 0 到 60 之间");
        }
        if (waitSeconds.signum() < 0 || waitSeconds.compareTo(MAX_WAIT_SECONDS) > 0) {
            throw new BadRequestException("wait_seconds 必须在 0 到 60 之间");
        }
        return waitSeconds;
    }

    /**
     * 校验通过的能力声明。{@code waitSeconds} 保留小数，由调用方决定精度。
     */
    public record Capability(String workerId, List<String> executors, BigDecimal waitSeconds) {
    }
}
