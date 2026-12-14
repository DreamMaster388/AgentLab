package com.agentlab.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableField;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import com.baomidou.mybatisplus.extension.handlers.JacksonTypeHandler;
import lombok.Data;

import java.time.LocalDateTime;
import java.util.Map;

/**
 * agent 配置实体。
 *
 * <p>{@code config} 整份存进 MySQL 的 JSON 列，后端不做字段级校验，
 * 提交什么就存什么（只要求是 JSON 对象）。用 {@link JacksonTypeHandler}
 * 在字符串与 Map 之间转换，因此表上开启 {@code autoResultMap}。
 */
@Data
@TableName(value = "agent_config", autoResultMap = true)
public class AgentConfig {

    /**
     * 平台生成的带连字符 UUID。用 {@link IdType#INPUT} 而非 {@code ASSIGN_UUID}：
     * 后者产出无连字符的 32 位串，与契约示例和 {@code CHAR(36)} 列不符。
     */
    @TableId(type = IdType.INPUT)
    private String agentConfigId;

    private String name;

    private String description;

    @TableField(typeHandler = JacksonTypeHandler.class)
    private Map<String, Object> config;

    private LocalDateTime createdAt;

    private LocalDateTime updatedAt;
}
