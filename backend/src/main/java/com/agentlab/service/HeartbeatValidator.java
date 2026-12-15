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
 * 契约里 {@code HeartbeatRequest} 只有 {@code worker_id} 一个字段。
 */
@Component
public class HeartbeatValidator {

    private static final Set<String> KNOWN_FIELDS = new LinkedHashSet<>(Set.of("worker_id"));

    private static final int MAX_WORKER_ID = 128;

    /**
     * 校验并返回 {@code worker_id}；不合规抛 {@link BadRequestException}。
     */
    public String validate(JsonNode body) {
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

        return requireWorkerId(body.get("worker_id"));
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
