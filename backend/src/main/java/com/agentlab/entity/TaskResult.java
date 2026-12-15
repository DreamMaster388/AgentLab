package com.agentlab.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

import java.time.LocalDateTime;

/**
 * 任务执行结果，对应 {@code task_result} 表的一行。
 *
 * <p>全表只有三列：主键 {@code taskId} 同时外键关联 {@code task}（一个任务至多一份结果）、
 * {@code result}（结果体原文）、{@code completedAt}（平台接收时间）。表上不存 {@code status}
 * （成功/失败由 {@code task.status} 承载），也不存 {@code worker_id}（归属只留在 {@code task} 行）。
 *
 * <p>{@code result} 在这里是 JSON 文本，与数据库的 JSON 列一一对应，不做实体层解析：平台
 * 不解释结果体里的任何键，解析成结构与形状的地方只在输出视图那一侧。
 */
@Data
@TableName("task_result")
public class TaskResult {

    @TableId(type = IdType.INPUT)
    private String taskId;

    /** 结果体原文（JSON 文本），落库时按 JSON 类型存入。 */
    private String result;

    private LocalDateTime completedAt;
}
