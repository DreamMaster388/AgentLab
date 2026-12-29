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

    private Map<String, Object> payload;

    private String status;

    /** 领取计数，{@code pending} 为 0，每次领取加一。 */
    private Integer attempt;

    private LocalDateTime createdAt;

    private LocalDateTime updatedAt;

    public static AdminTaskView from(Task entity) {
        return AdminTaskView.builder()
                .taskId(entity.getTaskId())
                .agentConfigId(entity.getAgentConfigId())
                .sourceTaskId(entity.getSourceTaskId())
                .datasetId(entity.getDatasetId())
                .instanceId(entity.getInstanceId())
                .experimentId(entity.getExperimentId())
                .repetition(entity.getRepetition())
                .executor(entity.getExecutor())
                .payload(entity.getPayload())
                .status(entity.getStatus())
                .attempt(entity.getAttempt())
                .createdAt(entity.getCreatedAt())
                .updatedAt(entity.getUpdatedAt())
                .build();
    }
}
