package com.agentlab.controller.worker;

import com.agentlab.dto.ClaimRequest;
import com.agentlab.service.TaskClaimService;
import jakarta.validation.Valid;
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
 * <p>请求体绑定到 DTO 并用 bean validation 校验基础参数；未知字段忽略。
 */
@RestController
@RequestMapping("/api/tasks")
@RequiredArgsConstructor
public class WorkerTaskClaimController {

    private final TaskClaimService taskClaimService;

    @PostMapping("/claim")
    public ResponseEntity<Map<String, Object>> claim(@Valid @RequestBody ClaimRequest request) {
        Map<String, Object> envelope = taskClaimService.claim(
                request.getWorkerId(), request.getExecutors(), request.waitSecondsOrDefault());
        if (envelope == null) {
            return ResponseEntity.noContent().build();
        }
        return ResponseEntity.ok(envelope);
    }
}
