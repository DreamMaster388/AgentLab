package com.agentlab.service;

import com.agentlab.common.BadRequestException;
import com.fasterxml.jackson.databind.JsonNode;
import org.springframework.stereotype.Component;

import java.util.LinkedHashSet;
import java.util.Set;

/**
 * 心跳请求体（{@code POST /api/tasks/{task_id}/heartbeat}）的手写校验器。
 *
 * <p>与能力声明同一条路线：以 JSON 树接收再按 schema 语义逐字段校验，不夹紧也不忽略，
 * 未知字段直接拒绝（Jackson 绑定会静默忽略未知字段，绑定后再校验就分不清是缺失还是被丢掉）。
 * 契约里 {@code HeartbeatRequest} 有两个字段：{@code worker_id} 与 {@code attempt}。
 */
@Component
public class HeartbeatValidator {

    private static final Set<String> KNOWN_FIELDS = new LinkedHashSet<>(Set.of("worker_id", "attempt"));

    private static final int MAX_WORKER_ID = 128;

    /** 协议校验通过的心跳请求：{@code attempt} 是 worker 回传的尝试编号。 */
    public record Heartbeat(String workerId, int attempt) {
    }

    /**
     * 校验并返回 {@code worker_id} 与 {@code attempt}；不合规抛 {@link BadRequestException}。
     */
    public Heartbeat validate(JsonNode body) {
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

        return new Heartbeat(requireWorkerId(body.get("worker_id")), requireAttempt(body.get("attempt")));
    }

    /**
     * 尝试编号：必须是 JSON 整数且至少 1（{@code pending} 的 0 永远不会被领取过，
     * 因此不可能由 worker 回传）。小数、字符串、布尔、null 一律拒绝。
     */
    private static int requireAttempt(JsonNode node) {
        if (node == null || node.isNull()) {
            throw new BadRequestException("attempt 必填");
        }
        if (!node.isIntegralNumber()) {
            throw new BadRequestException("attempt 必须是整数");
        }
        if (!node.canConvertToInt()) {
            throw new BadRequestException("attempt 超出可表示范围");
        }
        int attempt = node.intValue();
        if (attempt < 1) {
            throw new BadRequestException("attempt 必须大于 0");
        }
        return attempt;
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
}
