package com.agentlab.service;

import com.agentlab.common.ConflictException;
import com.agentlab.common.LeaseLostException;
import com.agentlab.common.NotFoundException;
import com.agentlab.config.ClaimProperties;
import com.agentlab.entity.Task;
import com.agentlab.entity.TaskLeaseState;
import com.agentlab.mapper.TaskMapper;
import com.agentlab.transaction.DeadlockRetryTemplate;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

/**
 * 任务续租（{@code POST /api/tasks/{task_id}/heartbeat}）。
 *
 * <p>一次心跳 = 一个短事务：锁住任务行、读出租约快照、判定、把到期时刻重置为
 * 「此刻 + 租约时长」、提交。判定与写入必须在同一个事务里并且锁住同一行，否则读到未过期
 * 与写入新到期时刻之间，扫描器可以把行刷成 {@code expired}，心跳反而把一个已过期的任务
 * 续回去。
 *
 * <p>时间全部取自数据库时钟：{@code lease_expired} 由 SQL 比较得出，续租用 {@code NOW(3)}，
 * 应用与数据库时钟不一致时不会得出两个结论。
 *
 * <p>{@code attempt} 与 {@code worker_id} 一起构成「这次执行是否仍然是任务的主人」的判据：
 * 只有当前 {@code attempt} 的合法持有者能续租，已失效的 {@code attempt} 永远 410。
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class TaskHeartbeatService {

    private final TaskMapper taskMapper;

    private final DeadlockRetryTemplate deadlockRetryTemplate;

    private final ClaimProperties claimProperties;

    /**
     * 一次心跳的结果。拒绝类判定要在事务提交后才抛出，所以判定结果先从事务里带出来：
     * 在事务内抛异常会把「顺手翻成 expired / exhausted」一起回滚掉。
     */
    private record Outcome(int leaseSeconds, boolean leaseLost, boolean attemptConflict) {

        static Outcome renewed(int leaseSeconds) {
            return new Outcome(leaseSeconds, false, false);
        }

        static Outcome lost() {
            return new Outcome(0, true, false);
        }

        static Outcome attemptConflictOutcome() {
            return new Outcome(0, false, true);
        }
    }

    /**
     * 续租一条任务，返回授予的租约时长（秒）。
     *
     * <p>数据库访问异常（含取不到连接、超时与死锁重试耗尽）由
     * {@link DeadlockRetryTemplate} 统一翻译成 503「任务队列不可用」：对 worker 而言这是
     * 「现在不行、稍后可能行」，心跳线程据此退避重试而不是当成致命错误。其它异常保持原样上抛。
     */
    public int renew(String taskId, String workerId, int attempt) {
        Outcome outcome = deadlockRetryTemplate.execute(
                "任务 " + taskId + " 续租", "任务队列不可用",
                status -> renewInTransaction(taskId, workerId, attempt));
        if (outcome.leaseLost()) {
            throw new LeaseLostException("任务租约已失效");
        }
        if (outcome.attemptConflict()) {
            throw new ConflictException("执行编号冲突");
        }
        return outcome.leaseSeconds();
    }

    /**
     * 判定顺序固定为「过期优先于归属，{@code attempt} 优先于归属」：行不存在 404；
     * 不是 {@code claimed}（{@code pending} / {@code expired} / {@code succeeded} / {@code failed} /
     * {@code exhausted}）一律 410，不看 {@code worker_id} 与 {@code attempt}；仍是 {@code claimed}
     * 但租约已到期一律 410，并按 {@code attempt} 顺手把行刷成 {@code expired} 或 {@code exhausted}；
     * 请求 {@code attempt} 小于当前 → 410（旧执行，租约已让给新的一次领取）；大于当前 → 409
     * 「执行编号冲突」；{@code attempt} 相等而 {@code worker_id} 不一致 → 409「任务不属于该 worker」。
     *
     * <p>410 的意思是「这个任务已经不属于这次执行，请停止并丢弃结果」；对已过期的任务回答 409
     * 会让崩溃后重连的 worker 误以为自己还有机会。请求 {@code attempt} 小于当前同样是 410 而不是
     * 409：新的一次尝试早已被授予，旧执行必须丢弃结果，不该再有机会。
     */
    private Outcome renewInTransaction(String taskId, String workerId, int attempt) {
        TaskLeaseState state = taskMapper.selectLeaseStateForUpdate(taskId);
        if (state == null) {
            throw new NotFoundException("任务不存在");
        }
        if (!"claimed".equals(state.getStatus())) {
            return Outcome.lost();
        }
        if (Boolean.TRUE.equals(state.getLeaseExpired())) {
            // 被动判定与后台扫描写的是同一个状态，这里顺手刷掉可以少等一个扫描周期
            taskMapper.markExpired(taskId, Task.MAX_ATTEMPTS);
            return Outcome.lost();
        }
        if (attempt < state.getAttempt()) {
            return Outcome.lost();
        }
        if (attempt > state.getAttempt()) {
            return Outcome.attemptConflictOutcome();
        }
        if (!workerId.equals(state.getWorkerId())) {
            throw new ConflictException("任务不属于该 worker");
        }

        int leaseSeconds = claimProperties.getLeaseSeconds();
        int affected = taskMapper.renewLease(taskId, workerId, attempt, leaseSeconds);
        if (affected != 1) {
            // 行已被本事务锁住却没能更新，属于不应发生的情况；按失效处理比返回一个
            // 没有真正续上的「成功」安全
            log.warn("任务 {} 锁住后未能续租，影响行数 {}", taskId, affected);
            return Outcome.lost();
        }
        return Outcome.renewed(leaseSeconds);
    }
}
