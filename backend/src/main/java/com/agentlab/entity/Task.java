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
 * 任务记录，对应 {@code task} 表的一行。
 *
 * <p>{@code payload} 是整份 SWE-bench 实例载荷，入库前已由
 * {@code SwebenchPayloadValidator} 严格校验，因此这里不再校验，
 * 只负责 JSON 列与 Map 之间的转换（表上需开启 {@code autoResultMap}）。
 *
 * <p>本轮不落 {@code worker_id} / {@code lease_seconds} / 结果字段：
 * 那些属于 claim/complete 轮，届时另加迁移。
 */
@Data
@TableName(value = "task", autoResultMap = true)
public class Task {

    /** 平台生成的带连字符 UUID，与 {@code CHAR(36)} 列和契约示例一致。 */
    @TableId(type = IdType.INPUT)
    private String taskId;

    private String agentConfigId;

    private String executor;

    @TableField(typeHandler = JacksonTypeHandler.class)
    private Map<String, Object> payload;

    private String status;

    private LocalDateTime createdAt;

    private LocalDateTime updatedAt;
}
