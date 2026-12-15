package com.agentlab.mapper;

import com.agentlab.entity.Task;
import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;

import java.util.List;

@Mapper
public interface TaskMapper extends BaseMapper<Task> {

    /**
     * 选取最老的一条可领任务并锁住它，只返回主键。
     *
     * <p>{@code FOR UPDATE SKIP LOCKED} 是并发领取的核心：被别的事务锁住的行直接跳过，
     * 不排队等待，因此多个 worker 并发领取时各自拿到不同的行，一条任务最多分配一次。
     * 排序用 {@code (created_at, task_id)}：全局 FIFO，同毫秒内创建的任务靠编号定序。
     *
     * <p><b>只取主键不是风格偏好</b>：把 {@code payload} 一起放进这条语句时，执行计划会从
     * 「覆盖索引扫描」退化成「索引扫描 + 主键回表」，{@code SKIP LOCKED} 在回表路径上只会
     * 跳过第一条被锁的行然后停止，并发度塌成 1——八个线程里只有一个能领到，其余拿 204。
     * 只取主键时计划是 {@code Using index}，被锁的行能被正确跳过。整行由调用方在同一事务里
     * 按主键回读。
     *
     * <p>调用方必须在已开启的事务里调用，锁到事务提交或回滚为止。
     */
    @Select("""
            <script>
            SELECT task_id
              FROM task
             WHERE status = 'pending'
               AND executor IN
               <foreach collection="executors" item="executor" open="(" separator="," close=")">#{executor}</foreach>
             ORDER BY created_at, task_id
             LIMIT 1
               FOR UPDATE SKIP LOCKED
            </script>
            """)
    String selectClaimableIdForUpdate(@Param("executors") List<String> executors);

    /**
     * 把选中的任务置为已领并写入归属与租约。
     *
     * <p>{@code claimed_at} 与 {@code lease_expires_at} 由数据库时钟计算：应用与数据库的时钟
     * 可能不一致，租约到期是并发敏感的判断，只能有一个时钟来源。
     *
     * <p>条件里带 {@code status = 'pending'} 是兜底：正常路径下该行刚被本事务锁住、不可能变，
     * 但返回的影响行数能让「没改到」变成可见的失败而不是静默的成功。
     */
    @Update("""
            UPDATE task
               SET status = 'claimed',
                   worker_id = #{workerId},
                   claimed_at = NOW(3),
                   lease_expires_at = DATE_ADD(NOW(3), INTERVAL #{leaseSeconds} SECOND)
             WHERE task_id = #{taskId}
               AND status = 'pending'
            """)
    int markClaimed(@Param("taskId") String taskId,
                    @Param("workerId") String workerId,
                    @Param("leaseSeconds") int leaseSeconds);
}
