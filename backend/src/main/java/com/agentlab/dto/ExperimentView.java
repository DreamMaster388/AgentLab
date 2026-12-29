package com.agentlab.dto;

import com.agentlab.entity.Experiment;
import lombok.Builder;
import lombok.Data;

import java.time.LocalDateTime;

/**
 * 实验管理视图：实验的全部字段，列表项与创建响应共用这一份。
 */
@Data
@Builder
public class ExperimentView {

    private String experimentId;

    private String name;

    private String description;

    private String agentConfigId;

    private String datasetId;

    private Integer instanceCount;

    private Integer repetitions;

    private String status;

    private LocalDateTime createdAt;

    /** 完成时间，未完成时为 {@code null}。 */
    private LocalDateTime completedAt;

    public static ExperimentView from(Experiment entity) {
        return ExperimentView.builder()
                .experimentId(entity.getExperimentId())
                .name(entity.getName())
                .description(entity.getDescription())
                .agentConfigId(entity.getAgentConfigId())
                .datasetId(entity.getDatasetId())
                .instanceCount(entity.getInstanceCount())
                .repetitions(entity.getRepetitions())
                .status(entity.getStatus())
                .createdAt(entity.getCreatedAt())
                .completedAt(entity.getCompletedAt())
                .build();
    }
}
