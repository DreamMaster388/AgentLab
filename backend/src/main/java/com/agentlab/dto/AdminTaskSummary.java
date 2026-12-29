package com.agentlab.dto;

import com.agentlab.entity.Task;
import lombok.Builder;
import lombok.Data;

import java.time.LocalDateTime;

/**
 * 任务列表项：任务管理视图去掉 {@code payload} 后的元数据。
 *
 * <p>不含 {@code agent_config_name}：列表不做配置 join；也不含 {@code lease_seconds}：
 * 租约是领取时的参数，不是任务固有属性。含 {@code attempt}：管理端看到 {@code exhausted}
 * 时需要能解释「尝试了几次」。
 */
@Data
@Builder
public class AdminTaskSummary {

    private String taskId;

    private String agentConfigId;

    /** 来源生成任务编号；生成任务为 {@code null}。 */
    private String sourceTaskId;

    /** 所属数据集编号。 */
    private String datasetId;

    /** 数据集内的实例编号。 */
    private String instanceId;

    /** 所属实验编号。 */
    private String experimentId;

    /** 重复轮次：同一实验、同一实例的第几条独立任务，从 1 开始。 */
    private Integer repetition;

    private String executor;

    private String status;

    /** 领取计数，{@code pending} 为 0，每次领取加一。 */
    private Integer attempt;

    private LocalDateTime createdAt;

    private LocalDateTime updatedAt;

    public static AdminTaskSummary from(Task entity) {
        return AdminTaskSummary.builder()
                .taskId(entity.getTaskId())
                .agentConfigId(entity.getAgentConfigId())
                .sourceTaskId(entity.getSourceTaskId())
                .datasetId(entity.getDatasetId())
                .instanceId(entity.getInstanceId())
                .experimentId(entity.getExperimentId())
                .repetition(entity.getRepetition())
                .executor(entity.getExecutor())
                .status(entity.getStatus())
                .attempt(entity.getAttempt())
                .createdAt(entity.getCreatedAt())
                .updatedAt(entity.getUpdatedAt())
                .build();
    }
}
