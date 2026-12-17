package com.agentlab.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableField;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import com.baomidou.mybatisplus.extension.handlers.JacksonTypeHandler;
import lombok.Data;

import java.util.Map;

/**
 * 数据集实例，对应 {@code dataset_instance} 表的一行。
 *
 * <p>主键是 {@code <dataset_id>:<instance_id>} 拼出来的可读编号：同一数据集内实例编号唯一，
 * 不同数据集可重名。{@code data} 是实例原始样本（JSON 列，不含标准答案补丁），是生成与
 * 判分载荷的同一份底本；列表查询不读它，只在按主键取实例组装载荷时读出。
 */
@Data
@TableName(value = "dataset_instance", autoResultMap = true)
public class DatasetInstance {

    @TableId(type = IdType.INPUT)
    private String id;

    private String datasetId;

    private String instanceId;

    @TableField(typeHandler = JacksonTypeHandler.class)
    private Map<String, Object> data;
}
