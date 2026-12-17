package com.agentlab.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

/**
 * 数据集，对应 {@code dataset} 表的一行。
 *
 * <p>主键是可读 slug（如 {@code swebenchlite}），不是 UUID：数据集由人按名字选用，
 * 编号本身要能看懂。{@code instanceCount} 由写入方维护，不做触发器重算。
 */
@Data
@TableName("dataset")
public class Dataset {

    @TableId(type = IdType.INPUT)
    private String id;

    private String name;

    private String revision;

    private Integer instanceCount;
}
