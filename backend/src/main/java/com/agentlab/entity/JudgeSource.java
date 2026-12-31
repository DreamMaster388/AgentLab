package com.agentlab.entity;

import lombok.Data;

/**
 * 可触发判分的来源生成任务投影：只带创建判分任务所需的归属与载荷定位列。
 */
@Data
public class JudgeSource {

    private String taskId;

    private String datasetId;

    private String instanceId;

    private String experimentId;

    private Integer repetition;
}
