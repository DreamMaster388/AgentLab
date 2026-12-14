package com.agentlab.controller.worker;

import com.agentlab.service.CapabilityValidator;
import com.agentlab.service.CapabilityValidator.Capability;
import com.agentlab.service.TaskClaimService;
import com.fasterxml.jackson.databind.JsonNode;
import lombok.RequiredArgsConstructor;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.Map;

/**
 * 面向 worker 的任务领取接口。
 *
 * <p>响应是裸对象：命中直接返回任务信封本身，不包管理端的 {@code {code, message, data}}；
 * 无任务 204；错误体由全局异常处理按包分流成只含 {@code detail} 的对象。
 *
 * <p>请求体以 JSON 树接收再校验，而不是绑定到 DTO：契约要求「未知字段直接拒绝」，
 * 而 Jackson 绑定时未知字段默认被忽略，绑定后再校验就分不清字段是缺失还是被丢掉了。
 */
@RestController
@RequestMapping("/api/tasks")
@RequiredArgsConstructor
public class WorkerTaskClaimController {

    private final CapabilityValidator capabilityValidator;

    private final TaskClaimService taskClaimService;

    @PostMapping("/claim")
    public ResponseEntity<Map<String, Object>> claim(@RequestBody(required = false) JsonNode body) {
        Capability capability = capabilityValidator.validate(body);

        Map<String, Object> envelope = taskClaimService.claim(
                capability.workerId(), capability.executors(), capability.waitSeconds());
        if (envelope == null) {
            return ResponseEntity.noContent().build();
        }
        return ResponseEntity.ok(envelope);
    }
}
