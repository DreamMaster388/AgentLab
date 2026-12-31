package com.agentlab.mapper;

import com.agentlab.entity.JudgeSource;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;

import java.util.List;

/**
 * SWE 判分业务专用的查询：从任务表中挑选可触发判分的来源。
 */
@Mapper
public interface SwebenchJudgeMapper {

    /**
     * 查参与判分的候选来源：该实验下成功且尚无任何判分任务的生成任务。
     *
     * <p>同一实验的选择已由实验行锁串行化；这里不按判分任务状态过滤，一个来源只要已有
     * 判分任务（无论状态）就跳过，因此是本轮「不支持重判」的落点。
     */
    @Select("""
            SELECT t.task_id, t.dataset_id, t.instance_id, t.experiment_id, t.repetition
              FROM task t
             WHERE t.experiment_id = #{experimentId}
               AND t.executor = #{executor}
               AND t.status = 'succeeded'
               AND NOT EXISTS (
                   SELECT 1
                     FROM task j
                    WHERE j.source_task_id = t.task_id
               )
             ORDER BY t.instance_id, t.repetition
            """)
    List<JudgeSource> selectJudgeSources(@Param("experimentId") String experimentId,
                                         @Param("executor") String executor);
}
