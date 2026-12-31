package com.agentlab.service;

import lombok.Builder;
import lombok.Value;

import java.util.Map;

/**
 * 一条待入队任务的通用描述。
 *
 * <p>只描述任务归属与执行参数，不承载任何 Benchmark 的资格规则或载荷解释；
 * {@code executor} 与 {@code payload} 对提交通道是不透明的。
 */
@Value
@Builder
public class TaskEnqueue {

    String experimentId;

    int repetition;

    String agentConfigId;

    String datasetId;

    String instanceId;

    String executor;

    Map<String, Object> payload;

    String sourceTaskId;
}
