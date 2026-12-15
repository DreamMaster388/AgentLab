package com.agentlab.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

import java.math.BigDecimal;
import java.time.LocalDateTime;

/**
 * 任务执行结果，对应 {@code task_result} 表的一行。
 *
 * <p>主键 {@code taskId} 同时外键关联 {@code task}：一个任务至多一份结果。
 * 表上不存 {@code status}（成功/失败由 {@code task.status} 承载），也不存
 * {@code worker_id}（归属只留在 {@code task} 行）。
 */
@Data
@TableName("task_result")
public class TaskResult {

    @TableId(type = IdType.INPUT)
    private String taskId;

    private String instanceId;

    private String modelPatch;

    /** {@code status = ok} 时为 {@code NULL}，不存空串。 */
    private String error;

    private Integer steps;

    private Long tokens;

    private BigDecimal totalCost;

    private Double durationSeconds;

    private LocalDateTime completedAt;
}
