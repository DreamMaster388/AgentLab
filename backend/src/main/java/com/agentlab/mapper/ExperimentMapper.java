package com.agentlab.mapper;

import com.agentlab.entity.Experiment;
import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;

@Mapper
public interface ExperimentMapper extends BaseMapper<Experiment> {

    /**
     * 锁住一行实验并读出完整字段，供按实验触发判分时串行化同一实验的选择。
     */
    @Select("""
            SELECT experiment_id, name, description, agent_config_id, dataset_id,
                   instance_count, repetitions, status, created_at, completed_at
              FROM experiment
             WHERE experiment_id = #{experimentId}
               FOR UPDATE
            """)
    Experiment selectByIdForUpdate(@Param("experimentId") String experimentId);

    /**
     * 把所有「名下任务都已落终态」的运行中实验一次刷成已完成，返回影响行数。
     *
     * <p>一条条件 UPDATE 完成、不分批也不加锁：多实例同时扫时同一行只会被刷一次，后到者
     * 条件已不成立、影响 0 行。完成时间由数据库时钟写入。
     *
     * <p>{@code NOT EXISTS} 的子查询条件分两段：只统计仍「未终态」的任务——终态就是
     * {@code succeeded} / {@code failed} / {@code exhausted} 三种，其余（{@code pending} /
     * {@code claimed} / {@code expired}）都算未完成。{@code created_at} 列的 {@code experiment_id}
     * 非空且一行实验至少展一条任务，所以不存在「零任务立即完成」的实验。
     */
    @Update("""
            UPDATE experiment e
               SET e.status = 'completed',
                   e.completed_at = NOW(6)
             WHERE e.status = 'running'
               AND NOT EXISTS (
                   SELECT 1
                     FROM task t
                    WHERE t.experiment_id = e.experiment_id
                      AND t.status NOT IN ('succeeded', 'failed', 'exhausted')
               )
            """)
    int completeFinishedExperiments();
}
