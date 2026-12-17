package com.agentlab.dto;

import com.agentlab.entity.DatasetInstance;
import lombok.Builder;
import lombok.Data;

/**
 * 管理端数据集实例列表项：只出三项标识（实例主键、所属数据集、实例编号），
 * 不带原始样本——列表不应给每一条实例都背上一份完整样本。
 */
@Data
@Builder
public class DatasetInstanceSummary {

    private String id;

    private String datasetId;

    private String instanceId;

    public static DatasetInstanceSummary from(DatasetInstance entity) {
        return DatasetInstanceSummary.builder()
                .id(entity.getId())
                .datasetId(entity.getDatasetId())
                .instanceId(entity.getInstanceId())
                .build();
    }
}
