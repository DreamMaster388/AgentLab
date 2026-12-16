package com.agentlab.validation;

import com.agentlab.common.BadRequestException;
import com.fasterxml.jackson.databind.JsonNode;
import org.springframework.stereotype.Component;

import java.util.LinkedHashSet;
import java.util.Set;

/**
 * complete 请求体的公共协议校验器。
 *
 * <p>只约束顶层四键，与执行器无关、不随任何结果校验器变化：{@code worker_id}（非空字符串、
 * 长度上限 128）、{@code attempt}（整数、至少 1）、{@code status}（{@code ok} /
 * {@code error} 二值）、{@code result}（必须是 JSON 对象）。多键或缺键一律 400，未知字段
 * 直接拒绝。
 *
 * <p><b>不校验结果体的内容</b>：{@code result} 里有那些键由平台按 {@code task.executor} 分派
 * 的「结果校验器」决定，见 {@code ResultValidator}。入参是 JSON 树而不是绑定对象，理由与其它
 * 校验器一致：绑定会静默丢弃未知字段，分不清「缺失」与「被忽略」。
 */
@Component
public class CompleteRequestValidator {

    private static final Set<String> KNOWN_FIELDS = new LinkedHashSet<>(Set.of(
            "worker_id", "attempt", "status", "result"));

    private static final int MAX_WORKER_ID = 128;

    /**
     * 校验顶层协议；不合规抛 {@link BadRequestException}。
     */
    public CompleteRequest validate(JsonNode body) {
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
        int attempt = requireAttempt(body.get("attempt"));
        String status = requireStatus(body.get("status"));
        JsonNode result = requireResult(body.get("result"));

        return new CompleteRequest(workerId, attempt, status, result);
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

    /** 只要求是 JSON 对象；空对象在协议层放行，内容归结果校验器管。 */
    private static JsonNode requireResult(JsonNode node) {
        if (node == null || node.isNull() || !node.isObject()) {
            throw new BadRequestException("result 必须是 JSON 对象");
        }
        return node;
    }

    /**
     * 协议校验通过的请求：{@code status = ok} 落任务终态 {@code succeeded}、{@code error} 落
     * {@code failed}；{@code result} 是结果体的 JSON 树，平台原样入库；{@code attempt} 是
     * worker 回传的尝试编号，与 {@code worker_id} 一起参与归属与租约判定。
     */
    public record CompleteRequest(String workerId, int attempt, String status, JsonNode result) {
    }
}
