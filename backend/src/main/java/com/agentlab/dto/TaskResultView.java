package com.agentlab.dto;

import com.agentlab.entity.TaskResult;
import lombok.Builder;
import lombok.Data;

import java.math.BigDecimal;
import java.time.LocalDateTime;

/**
 * 结果视图：管理端查看某条任务执行结果的输出形状，等于 {@code task_result} 表的九个字段。
 *
 * <p>不含 {@code status}（看任务管理视图的 {@code task.status}），不含 {@code worker_id}
 * （看任务管理视图的归属）。不并进任务管理视图：详情不应给每条任务都背上一段大补丁。
 */
@Data
@Builder
public class TaskResultView {

    private String taskId;

    private String instanceId;

    private String modelPatch;

    private String error;

    private Integer steps;

    private Long tokens;

    private BigDecimal totalCost;

    private Double durationSeconds;

    private LocalDateTime completedAt;

    public static TaskResultView from(TaskResult entity) {
        return TaskResultView.builder()
                .taskId(entity.getTaskId())
                .instanceId(entity.getInstanceId())
                .modelPatch(entity.getModelPatch())
                .error(entity.getError())
                .steps(entity.getSteps())
                .tokens(entity.getTokens())
                .totalCost(entity.getTotalCost())
                .durationSeconds(entity.getDurationSeconds())
                .completedAt(entity.getCompletedAt())
                .build();
    }
}
