package com.agentlab.controller.worker;

import com.agentlab.dto.CompleteRequest;
import com.agentlab.service.TaskCompleteService;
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
 * 面向 worker 的结果回传接口。
 *
 * <p>响应是裸对象，两个键：{@code accepted} 与 {@code judge_task_id}——后者恒出现，
 * 无判分任务时为 {@code null}，生成任务首次或重复 {@code ok} 提交时给出判分任务编号。
 * 请求体绑定到 DTO 并用 bean validation 校验基础参数，多余字段忽略。
 */
@RestController
@RequestMapping("/api/tasks")
@RequiredArgsConstructor
public class WorkerTaskCompleteController {

    private final TaskCompleteService taskCompleteService;

    @PostMapping("/{taskId}/complete")
    public Map<String, Object> complete(@PathVariable String taskId,
                                        @Valid @RequestBody CompleteRequest request) {
        String judgeTaskId = taskCompleteService.complete(taskId, request);

        Map<String, Object> response = new LinkedHashMap<>();
        response.put("accepted", true);
        response.put("judge_task_id", judgeTaskId);
        return response;
    }
}
