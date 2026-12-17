package com.agentlab.dto;

import lombok.Data;

/**
 * 管理端新增任务的请求体。
 *
 * <p>只认「用的配置」与「用哪条数据集实例」（{@code agent_config_id} / {@code dataset_id} /
 * {@code instance_id}）；其余字段（含 {@code executor}、{@code task_id}、{@code status}、
 * {@code lease_seconds}）由 Jackson 默认宽松忽略，与配置新增接口一致。旧的手写
 * {@code payload} 字段不再支持。
 *
 * <p>这里不挂 bean validation：载荷来自数据集实例、规则由 {@code SwebenchPayloadValidator}
 * 负责，用注解表达会得到一串与契约对不上的通用消息。
 */
@Data
public class CreateTaskRequest {

    private String agentConfigId;

    private String datasetId;

    private String instanceId;
}
