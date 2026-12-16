package com.agentlab.mapper;

import com.agentlab.entity.TaskResult;
import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;

@Mapper
public interface TaskResultMapper extends BaseMapper<TaskResult> {

    /**
     * 插入一条结果，{@code completed_at} 由数据库时钟 {@code NOW(3)} 生成。
     *
     * <p>不让应用侧赋值：平台接收结果的时间只有一个时钟来源，与租约到期判定同一条理由。
     * {@code result} 按 JSON 类型存入，因此用 {@code CAST(? AS JSON)} 收下结果体的 JSON 文本。
     */
    @Insert("""
            INSERT INTO task_result (task_id, result, completed_at)
            VALUES (#{taskId}, CAST(#{result} AS JSON), NOW(3))
            """)
    int insertWithDatabaseClock(TaskResult result);

    /**
     * 读取一条任务的结果，供管理端结果查询使用；不存在返回 {@code null}。
     */
    @Select("""
            SELECT task_id, result, completed_at
              FROM task_result
             WHERE task_id = #{taskId}
            """)
    TaskResult selectByTaskId(@Param("taskId") String taskId);
}
