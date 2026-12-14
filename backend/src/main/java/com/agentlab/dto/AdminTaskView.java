package com.agentlab.dto;

import com.agentlab.entity.Task;
import lombok.Builder;
import lombok.Data;

import java.time.LocalDateTime;
import java.util.Map;

/**
 * 任务管理视图：列表项的字段加完整 {@code payload}。
 *
 * <p>与任务信封（下发 worker 的形状）不是同一个东西，不要合并：
 * 视图带 {@code status} / 时间戳，信封带 {@code lease_seconds}。
 */
@Data
@Builder
public class AdminTaskView {

    private String taskId;

    private String agentConfigId;

    private String executor;

    private Map<String, Object> payload;

    private String status;

    private LocalDateTime createdAt;

    private LocalDateTime updatedAt;

    public static AdminTaskView from(Task entity) {
        return AdminTaskView.builder()
                .taskId(entity.getTaskId())
                .agentConfigId(entity.getAgentConfigId())
                .executor(entity.getExecutor())
                .payload(entity.getPayload())
                .status(entity.getStatus())
                .createdAt(entity.getCreatedAt())
                .updatedAt(entity.getUpdatedAt())
                .build();
    }
}
