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
 * <p>{@code attempt} 是「这条任务已经被领取了几次」的计数器：创建时 0，每次 claim 加一，
 * 上界硬编码为 {@link #MAX_ATTEMPTS}（与 V7 的 CHECK 一致，不做配置项：做成配置项就会
 * 在上线后被调低，造出「已超限但仍在可领取队列」的遗留行）。
 */
@Data
@TableName(value = "task", autoResultMap = true)
public class Task {

    /** 尝试次数上限。硬编码，与数据库 CHECK 里的上界一致。 */
    public static final int MAX_ATTEMPTS = 3;

    /** 平台生成的带连字符 UUID，与 {@code CHAR(36)} 列和契约示例一致。 */
    @TableId(type = IdType.INPUT)
    private String taskId;

    /** 引用的配置编号；判分任务不读配置，该列为空。 */
    private String agentConfigId;

    /** 来源生成任务编号：判分任务指向它的来源，生成任务自身为空。 */
    private String sourceTaskId;

    /** 所属数据集编号：生成与判分任务都指向自己的那条数据集实例。 */
    private String datasetId;

    /** 数据集内的实例编号：与 {@code datasetId} 一起定位 {@code dataset_instance} 的一行。 */
    private String instanceId;

    /** 所属实验编号：任务只能由实验展开产生，因此恒非空；判分任务继承来源生成任务的值。 */
    private String experimentId;

    /**
     * 重复轮次：同一实验、同一实例的第几条独立任务，从 1 开始。
     *
     * <p>与 {@code attempt} 是两件事：本列创建时定下、永不改写；{@code attempt} 是同一任务的
     * 领取计数，由 claim 递增。判分任务继承来源生成任务的轮次。
     */
    private Integer repetition;

    private String executor;

    @TableField(typeHandler = JacksonTypeHandler.class)
    private Map<String, Object> payload;

    private String status;

    /** 领取计数：{@code pending} 为 0，每次领取加一；同时是同一任务不同执行的唯一凭据。 */
    private Integer attempt;

    private LocalDateTime createdAt;

    private LocalDateTime updatedAt;
}
