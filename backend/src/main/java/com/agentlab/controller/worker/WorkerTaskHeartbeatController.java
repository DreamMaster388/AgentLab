package com.agentlab.controller.worker;

import com.agentlab.service.HeartbeatValidator;
import com.agentlab.service.TaskHeartbeatService;
import com.fasterxml.jackson.databind.JsonNode;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 面向 worker 的任务续租接口。
 *
 * <p>响应是裸对象，只含 {@code lease_seconds} 一个键；错误体由全局异常处理按包分流成
 * 只含 {@code detail} 的对象。请求体以 JSON 树接收再校验，理由与领取一致：契约要求未知
 * 字段直接拒绝，绑定时会被静默忽略。
 */
@RestController
@RequestMapping("/api/tasks")
@RequiredArgsConstructor
public class WorkerTaskHeartbeatController {

    private final HeartbeatValidator heartbeatValidator;

    private final TaskHeartbeatService taskHeartbeatService;

    @PostMapping("/{taskId}/heartbeat")
    public Map<String, Object> heartbeat(@PathVariable String taskId,
                                         @RequestBody(required = false) JsonNode body) {
        HeartbeatValidator.Heartbeat heartbeat = heartbeatValidator.validate(body);
        int leaseSeconds = taskHeartbeatService.renew(taskId, heartbeat.workerId(), heartbeat.attempt());

        Map<String, Object> response = new LinkedHashMap<>();
        response.put("lease_seconds", leaseSeconds);
        return response;
    }
}
