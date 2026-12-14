package com.agentlab.dto;

import com.agentlab.entity.AgentConfig;
import lombok.Builder;
import lombok.Data;

import java.time.LocalDateTime;
import java.util.Map;

/**
 * 管理视图：面向管理端的完整配置表示。
 *
 * <p>包含人类可读的 {@code name} / {@code description} 与整份 {@code config}。
 * 与 worker 视图（只含编号与配置内容）不是同一个形状，不要合并。
 */
@Data
@Builder
public class AdminAgentConfigView {

    private String agentConfigId;

    private String name;

    private String description;

    private Map<String, Object> config;

    private LocalDateTime createdAt;

    private LocalDateTime updatedAt;

    public static AdminAgentConfigView from(AgentConfig entity) {
        return AdminAgentConfigView.builder()
                .agentConfigId(entity.getAgentConfigId())
                .name(entity.getName())
                .description(entity.getDescription())
                .config(entity.getConfig())
                .createdAt(entity.getCreatedAt())
                .updatedAt(entity.getUpdatedAt())
                .build();
    }
}
