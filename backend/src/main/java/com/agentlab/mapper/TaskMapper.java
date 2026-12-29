package com.agentlab.mapper;

import com.agentlab.entity.Task;
import com.agentlab.entity.TaskCompleteState;
import com.agentlab.entity.TaskLeaseState;
import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;

import java.util.List;

@Mapper
public interface TaskMapper extends BaseMapper<Task> {

    /**
     * 选取一条可领任务并锁住它，只返回主键。
     *
     * <p>可领取队列 = {@code status IN ('pending', 'expired')}：过期任务回到队列立即可领，
     * 对上一次领它的 worker 同样开放（不按 {@code worker_id} 回避）。<b>不定序</b>：取到哪条
     * 算哪条，没有 {@code ORDER BY}。
     *
     * <p>状态作为等值条件传入、由调用方按状态分两次查询，而不是写
     * {@code status IN ('pending', 'expired')}：后者在“队列里没有该 executor 的任务”的小表上会
     * 退化成 {@code type=index} 全索引扫描，扫描到的不匹配行也会被锁住；其他 executor 的
     * {@code FOR UPDATE SKIP LOCKED} 随之跳过这些行返回空结果。等值查询保持
     * {@code ref} 范围扫描，只锁命中的行。
     *
     * <p>{@code FOR UPDATE SKIP LOCKED} 是并发领取的核心：被别的事务锁住的行直接跳过，
     * 不排队等待，因此多个 worker 并发领取时各自拿到不同的行，一条任务最多分配一次。
     *
     * <p><b>只取主键不是风格偏好</b>：把 {@code payload} 一起放进这条语句时，执行计划会从
     * 「覆盖索引扫描」退化成「索引扫描 + 主键回表」，{@code SKIP LOCKED} 在回表路径上只会
     * 跳过第一条被锁的行然后停止，并发度塌成 1——八个线程里只有一个能领到，其余拿 204。
     * 只取主键时计划是 {@code Using index}，被锁的行能被正确跳过。整行由调用方在同一事务里
     * 按主键回读。
     *
     * <p>空集合的 {@code executor IN ()} 是语法错误，调用方保证 {@code executors} 非空。
     *
     * <p>调用方必须在已开启的事务里调用，锁到事务提交或回滚为止。
     */
    @Select("""
            <script>
            SELECT task_id
              FROM task
             WHERE status = #{status}
               AND executor IN
               <foreach collection="executors" item="executor" open="(" separator="," close=")">#{executor}</foreach>
             LIMIT 1
               FOR UPDATE SKIP LOCKED
            </script>
            """)
    String selectClaimableIdForUpdate(@Param("executors") List<String> executors,
                                      @Param("status") String status);

    /**
     * 把选中的任务置为已领、{@code attempt} 加一，并写入归属与租约。
     *
     * <p>{@code claimed_at} 与 {@code lease_expires_at} 由数据库时钟计算：应用与数据库的时钟
     * 可能不一致，租约到期是并发敏感的判断，只能有一个时钟来源。重领时三列归属被新一次的
     * 领取覆盖，旧那次尝试的归属不留档。
     *
     * <p>条件里带「仍是可领取状态、且 {@code attempt < 3}」是兜底：正常路径下该行刚被本事务
     * 锁住、不可能变；返回的影响行数能让「没改到」变成可见的失败而不是静默的成功。
     */
    @Update("""
            UPDATE task
               SET status = 'claimed',
                   attempt = attempt + 1,
                   worker_id = #{workerId},
                   claimed_at = NOW(3),
                   lease_expires_at = DATE_ADD(NOW(3), INTERVAL #{leaseSeconds} SECOND)
             WHERE task_id = #{taskId}
               AND status IN ('pending', 'expired')
               AND attempt < #{maxAttempts}
            """)
    int markClaimed(@Param("taskId") String taskId,
                    @Param("workerId") String workerId,
                    @Param("leaseSeconds") int leaseSeconds,
                    @Param("maxAttempts") int maxAttempts);

    /**
     * 锁住一行并读出续租判定所需的租约快照。
     *
     * <p>判定与续租必须在同一个事务里、并且锁住同一行：否则「读到未过期」与「写入新到期时刻」
     * 之间扫描器可以把行刷成 {@code expired}，心跳会把一个已过期的任务续回去。
     *
     * <p>{@code lease_expired} 由数据库时钟比较得出，不在应用侧用读出的时间戳再算一次——
     * 两个时钟不一致时「是否过期」只应有一个答案。{@code attempt} 参与判定：请求里的
     * {@code attempt} 与它不等时，归属与租约都不必再看。
     */
    @Select("""
            SELECT status,
                   worker_id,
                   attempt,
                   (lease_expires_at IS NOT NULL AND lease_expires_at <= NOW(3)) AS lease_expired
              FROM task
             WHERE task_id = #{taskId}
               FOR UPDATE
            """)
    TaskLeaseState selectLeaseStateForUpdate(@Param("taskId") String taskId);

    /**
     * 续租：把租约到期时刻重置为「此刻 + 租约时长」，领取时刻、归属与 {@code attempt} 不动。
     *
     * <p>条件里重复了 {@code status = 'claimed'}、{@code worker_id} 与 {@code attempt} 是兜底：
     * 行已被本事务锁住，正常路径不会变，返回的影响行数能让「没改到」变成可见的失败。
     */
    @Update("""
            UPDATE task
               SET lease_expires_at = DATE_ADD(NOW(3), INTERVAL #{leaseSeconds} SECOND)
             WHERE task_id = #{taskId}
               AND worker_id = #{workerId}
               AND attempt = #{attempt}
               AND status = 'claimed'
            """)
    int renewLease(@Param("taskId") String taskId,
                   @Param("workerId") String workerId,
                   @Param("attempt") int attempt,
                   @Param("leaseSeconds") int leaseSeconds);

    /**
     * 把一条已过期的已领任务按 {@code attempt} 翻到它的落点，保留归属三列与 {@code attempt}。
     *
     * <p>一条 {@code CASE} 一步定死：{@code attempt >= 3} 落终态 {@code exhausted}，否则落
     * {@code expired}（回到可领取队列）。不先写 {@code expired} 再转 {@code exhausted}，
     * 否则会留下一个「已耗尽却仍可领」的窗口。{@code expired} 因此永不含 {@code attempt = 3}。
     *
     * <p>条件里重复「{@code status = 'claimed'} 且已过期」是幂等兜底：扫描器与心跳路径可能
     * 同时命中同一行，谁先写谁生效，后写者影响 0 行、不报错也不改归属。
     */
    @Update("""
            UPDATE task
               SET status = CASE WHEN attempt >= #{maxAttempts} THEN 'exhausted' ELSE 'expired' END
             WHERE task_id = #{taskId}
               AND status = 'claimed'
               AND lease_expires_at <= NOW(3)
            """)
    int markExpired(@Param("taskId") String taskId, @Param("maxAttempts") int maxAttempts);

    /**
     * 批量把所有已过期的已领任务翻到落点（{@code expired} 或 {@code exhausted}），返回影响行数。
     *
     * <p>一条条件 UPDATE 完成、不分批也不加锁：多实例同时扫时，同一行只会被一个实例刷到，
     * 后到者条件已不成立、影响 0 行。落点判定见 {@link #markExpired}。
     */
    @Update("""
            UPDATE task
               SET status = CASE WHEN attempt >= #{maxAttempts} THEN 'exhausted' ELSE 'expired' END
             WHERE status = 'claimed'
               AND lease_expires_at IS NOT NULL
               AND lease_expires_at <= NOW(3)
            """)
    int expireOverdueLeases(@Param("maxAttempts") int maxAttempts);

    /**
     * 按来源生成任务查判分任务编号：一个生成任务至多一个判分任务（{@code UNIQUE(source_task_id)}），
     * 幂等重复提交与首次提交返回同一个编号。
     */
    @Select("""
            SELECT task_id
              FROM task
             WHERE source_task_id = #{sourceTaskId}
            """)
    String selectJudgeTaskIdBySource(@Param("sourceTaskId") String sourceTaskId);

    /**
     * 锁住一行并读出完成判定所需的快照。
     *
     * <p>判定与「改状态 + 插入结果」必须在同一个事务里、并且锁住同一行：否则「读到仍是
     * claimed 且未过期」与「写入终态」之间，过期扫描器可以把行刷成 {@code expired}，
     * 结果就会落进一条已过期的任务。
     *
     * <p>{@code lease_expired} 由数据库时钟比较得出，不在应用侧用读出的时间戳再算一次。
     * {@code attempt} 参与判定：请求里的 {@code attempt} 与它不等时，归属、租约与结果体
     * 校验都不必再看。{@code executor} 用来挑选结果校验器；{@code payload} 原样带出给
     * 校验器读，不在 SQL 里预先掏出某一个键——那是校验器自己的事。
     */
    @Select("""
            SELECT status,
                   worker_id,
                   attempt,
                   executor,
                   dataset_id,
                   instance_id,
                   experiment_id,
                   repetition,
                   payload,
                   (lease_expires_at IS NOT NULL AND lease_expires_at <= NOW(3)) AS lease_expired
              FROM task
             WHERE task_id = #{taskId}
               FOR UPDATE
            """)
    TaskCompleteState selectCompleteStateForUpdate(@Param("taskId") String taskId);

    /**
     * 把任务置为终态 {@code succeeded} / {@code failed}，归属三列、租约与 {@code attempt} 保持不动。
     *
     * <p>条件里重复了 {@code status = 'claimed'}、{@code worker_id} 与 {@code attempt} 是兜底：
     * 行已被本事务锁住，正常路径不会变，影响行数能让「没改到」变成可见的失败。
     */
    @Update("""
            UPDATE task
               SET status = #{status}
             WHERE task_id = #{taskId}
               AND worker_id = #{workerId}
               AND attempt = #{attempt}
               AND status = 'claimed'
            """)
    int markFinished(@Param("taskId") String taskId,
                     @Param("workerId") String workerId,
                     @Param("attempt") int attempt,
                     @Param("status") String status);
}
