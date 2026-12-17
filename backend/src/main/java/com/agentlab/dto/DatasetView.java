package com.agentlab.dto;

import com.agentlab.entity.Dataset;
import lombok.Builder;
import lombok.Data;

/**
 * 管理端数据集视图：一个数据集四个字段（编号、展示名、版本、样本数量）。
 */
@Data
@Builder
public class DatasetView {

    private String id;

    private String name;

    private String revision;

    private Integer instanceCount;

    public static DatasetView from(Dataset entity) {
        return DatasetView.builder()
                .id(entity.getId())
                .name(entity.getName())
                .revision(entity.getRevision())
                .instanceCount(entity.getInstanceCount())
                .build();
    }
}
