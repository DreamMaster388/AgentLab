package com.agentlab.controller.admin;

import com.agentlab.common.ApiResult;
import com.agentlab.common.NotFoundException;
import com.agentlab.dto.AdminTaskSummary;
import com.agentlab.dto.AdminTaskView;
import com.agentlab.dto.PageResult;
import com.agentlab.dto.TaskResultView;
import com.agentlab.service.TaskCompleteService;
import com.agentlab.service.TaskService;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * 面向管理端的任务接口。响应一律包 {@link ApiResult}。
 *
 * <p>没有创建入口：任务只能由创建实验展开（{@code POST /api/admin/experiments}）。
 */
@RestController
@RequestMapping("/api/admin/tasks")
@RequiredArgsConstructor
public class AdminTaskController {

    private final TaskService taskService;

    private final TaskCompleteService taskCompleteService;

    @GetMapping
    public ApiResult<PageResult<AdminTaskSummary>> list(
            @RequestParam(defaultValue = "1") int page,
            @RequestParam(defaultValue = "20") int size) {
        return ApiResult.ok(taskService.findPage(page, size));
    }

    @GetMapping("/{taskId}")
    public ApiResult<AdminTaskView> detail(@PathVariable String taskId) {
        AdminTaskView view = taskService.findById(taskId);
        if (view == null) {
            throw new NotFoundException("任务不存在");
        }
        return ApiResult.ok(view);
    }

    /**
     * 任务结果查询：只有已完成的任务才有结果，未完成（或任务不存在）一律 404
     * 「任务结果不存在」——「有没有结果」等价于「结果表有没有行」。
     */
    @GetMapping("/{taskId}/result")
    public ApiResult<TaskResultView> result(@PathVariable String taskId) {
        TaskResultView view = taskCompleteService.findResult(taskId);
        if (view == null) {
            throw new NotFoundException("任务结果不存在");
        }
        return ApiResult.ok(view);
    }
}
