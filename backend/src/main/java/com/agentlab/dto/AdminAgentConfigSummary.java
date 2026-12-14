package com.agentlab.dto;

import com.agentlab.entity.AgentConfig;
import lombok.Builder;
import lombok.Data;

import java.time.LocalDateTime;

/**
 * 列表项：管理视图去掉 {@code config} 后的元数据。
 *
 * <p>列表不出配置内容，只有详情与新增返回完整管理视图。
 */
@Data
@Builder
public class AdminAgentConfigSummary {

    private String agentConfigId;

    private String name;

    private String description;

    private LocalDateTime createdAt;

    private LocalDateTime updatedAt;

    public static AdminAgentConfigSummary from(AgentConfig entity) {
        return AdminAgentConfigSummary.builder()
                .agentConfigId(entity.getAgentConfigId())
                .name(entity.getName())
                .description(entity.getDescription())
                .createdAt(entity.getCreatedAt())
                .updatedAt(entity.getUpdatedAt())
                .build();
    }
}
