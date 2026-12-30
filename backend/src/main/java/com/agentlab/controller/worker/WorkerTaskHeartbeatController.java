package com.agentlab.controller.worker;

import com.agentlab.dto.HeartbeatRequest;
import com.agentlab.service.TaskHeartbeatService;
import jakarta.validation.Valid;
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
 * 只含 {@code detail} 的对象。请求体绑定到 DTO 并用 bean validation 校验基础参数，
 * 多余字段忽略。
 */
@RestController
@RequestMapping("/api/tasks")
@RequiredArgsConstructor
public class WorkerTaskHeartbeatController {

    private final TaskHeartbeatService taskHeartbeatService;

    @PostMapping("/{taskId}/heartbeat")
    public Map<String, Object> heartbeat(@PathVariable String taskId,
                                         @Valid @RequestBody HeartbeatRequest request) {
        int leaseSeconds = taskHeartbeatService.renew(
                taskId, request.getWorkerId(), request.getAttempt());

        Map<String, Object> response = new LinkedHashMap<>();
        response.put("lease_seconds", leaseSeconds);
        return response;
    }
}
