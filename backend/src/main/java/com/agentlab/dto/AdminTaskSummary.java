package com.agentlab.dto;

import com.agentlab.entity.Task;
import lombok.Builder;
import lombok.Data;

import java.time.LocalDateTime;

/**
 * 任务列表项：任务管理视图去掉 {@code payload} 后的元数据。
 *
 * <p>不含 {@code agent_config_name}：列表不做配置 join；也不含 {@code lease_seconds}：
 * 租约是领取时的参数，不是任务固有属性。
 */
@Data
@Builder
public class AdminTaskSummary {

    private String taskId;

    private String agentConfigId;

    private String executor;

    private String status;

    private LocalDateTime createdAt;

    private LocalDateTime updatedAt;

    public static AdminTaskSummary from(Task entity) {
        return AdminTaskSummary.builder()
                .taskId(entity.getTaskId())
                .agentConfigId(entity.getAgentConfigId())
                .executor(entity.getExecutor())
                .status(entity.getStatus())
                .createdAt(entity.getCreatedAt())
                .updatedAt(entity.getUpdatedAt())
                .build();
    }
}
