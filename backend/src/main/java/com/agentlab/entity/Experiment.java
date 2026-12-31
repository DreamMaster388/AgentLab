package com.agentlab.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

import java.time.LocalDateTime;

/**
 * 实验，对应 {@code experiment} 表的一行。
 *
 * <p>一条实验 = 一份配置 + 一个数据集 + 取前 N 条实例 + 每条重复 R 轮。实验没有草稿态：
 * 创建即在同一个事务里展开全部任务，状态直接落 {@code running}（见
 * {@code ExperimentService}）。{@code completedAt} 由完成态扫描器写入。
 */
@Data
@TableName("experiment")
public class Experiment {

    /** 运行中：创建即进入该状态，组内还有任务未落终态。 */
    public static final String STATUS_RUNNING = "running";

    /** 已完成：生成阶段结束；完成后追加的判分任务不改变实验状态。 */
    public static final String STATUS_COMPLETED = "completed";

    @TableId(type = IdType.INPUT)
    private String experimentId;

    /** 实验名称，允许重名。 */
    private String name;

    /** 实验描述，可缺省。 */
    private String description;

    private String agentConfigId;

    private String datasetId;

    /** 取数据集内按实例编号升序的前 N 条实例。 */
    private Integer instanceCount;

    /** 每条实例的重复轮数，生成任务轮次取 1..repetitions。 */
    private Integer repetitions;

    private String status;

    private LocalDateTime createdAt;

    /** 完成时间，未完成时为空。 */
    private LocalDateTime completedAt;
}
