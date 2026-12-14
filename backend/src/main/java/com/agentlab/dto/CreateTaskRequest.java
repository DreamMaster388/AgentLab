package com.agentlab.dto;

import lombok.Data;

import java.util.Map;

/**
 * 管理端新增任务的请求体。
 *
 * <p>只认配置编号与载荷；其余字段（含 {@code executor}、{@code task_id}、{@code status}、
 * {@code lease_seconds}）由 Jackson 默认宽松忽略，与配置新增接口一致。
 *
 * <p>这里不挂 bean validation：载荷规则是「八个字段必填、拒绝未知字段、按字段给文案」，
 * 用注解表达会得到一串与契约对不上的通用消息，因此交给 {@code SwebenchPayloadValidator}。
 */
@Data
public class CreateTaskRequest {

    private String agentConfigId;

    private Map<String, Object> payload;
}
