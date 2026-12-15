package com.agentlab.service;

import com.agentlab.common.ConflictException;
import com.agentlab.common.LeaseLostException;
import com.agentlab.common.NotFoundException;
import com.agentlab.common.ServiceUnavailableException;
import com.agentlab.config.ClaimProperties;
import com.agentlab.entity.TaskLeaseState;
import com.agentlab.mapper.TaskMapper;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.dao.DataAccessException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.TransactionException;
import org.springframework.transaction.support.TransactionTemplate;

import java.sql.SQLException;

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
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class TaskHeartbeatService {

    /** 死锁重试次数上限，与领取一致：死锁是瞬态，重试比让 worker 看到 503 好。 */
    private static final int MAX_DEADLOCK_RETRIES = 3;

    private final TaskMapper taskMapper;

    private final TransactionTemplate transactionTemplate;

    private final ClaimProperties claimProperties;

    /**
     * 一次心跳的结果。过期判定要在事务提交后才抛出，所以判定结果先从事务里带出来：
     * 在事务内抛异常会把「顺手标成 expired」一起回滚掉。
     */
    private record Outcome(int leaseSeconds, boolean leaseLost) {

        static Outcome renewed(int leaseSeconds) {
            return new Outcome(leaseSeconds, false);
        }

        static Outcome lost() {
            return new Outcome(0, true);
        }
    }

    /**
     * 续租一条任务，返回授予的租约时长（秒）。
     *
     * <p>数据库访问异常（含取不到连接、超时与死锁重试耗尽）统一翻译成
     * {@link ServiceUnavailableException}：对 worker 而言这是「现在不行、稍后可能行」，
     * 心跳线程据此退避重试而不是当成致命错误。其它异常保持原样上抛。
     */
    public int renew(String taskId, String workerId) {
        Outcome outcome = runWithDeadlockRetry(taskId, workerId);
        if (outcome.leaseLost()) {
            throw new LeaseLostException("任务租约已失效");
        }
        return outcome.leaseSeconds();
    }

    private Outcome runWithDeadlockRetry(String taskId, String workerId) {
        for (int attempt = 1; ; attempt++) {
            try {
                return transactionTemplate.execute(status -> renewInTransaction(taskId, workerId));
            } catch (DataAccessException | TransactionException ex) {
                if (isDeadlock(ex)) {
                    if (attempt >= MAX_DEADLOCK_RETRIES) {
                        log.warn("任务 {} 续租连续 {} 次遇到死锁，放弃本次尝试", taskId, attempt);
                        throw new ServiceUnavailableException("任务队列不可用");
                    }
                    log.debug("任务 {} 续租遇到死锁，第 {} 次重试", taskId, attempt);
                    continue;
                }
                log.warn("任务 {} 续租时数据库不可用: {}", taskId, ex.getMessage());
                throw new ServiceUnavailableException("任务队列不可用");
            }
        }
    }

    /**
     * 判定顺序固定为「过期优先于归属」：不是 {@code claimed} 的状态一律 410（不看
     * {@code worker_id}），仍是 {@code claimed} 但租约已到期同样 410 并顺手把行刷成
     * {@code expired}，只有「仍是 claimed、未过期、归属不符」才是 409。
     *
     * <p>410 的意思是「这个任务已经不属于任何 worker，请停止并丢弃结果」；对已过期的任务
     * 回答 409 会让崩溃后重连的 worker 误以为自己还有机会。
     */
    private Outcome renewInTransaction(String taskId, String workerId) {
        TaskLeaseState state = taskMapper.selectLeaseStateForUpdate(taskId);
        if (state == null) {
            throw new NotFoundException("任务不存在");
        }
        if (!"claimed".equals(state.getStatus())) {
            return Outcome.lost();
        }
        if (Boolean.TRUE.equals(state.getLeaseExpired())) {
            // 被动判定与后台扫描写的是同一个状态，这里顺手刷掉可以少等一个扫描周期
            taskMapper.markExpired(taskId);
            return Outcome.lost();
        }
        if (!workerId.equals(state.getWorkerId())) {
            throw new ConflictException("任务不属于该 worker");
        }

        int leaseSeconds = claimProperties.getLeaseSeconds();
        int affected = taskMapper.renewLease(taskId, workerId, leaseSeconds);
        if (affected != 1) {
            // 行已被本事务锁住却没能更新，属于不应发生的情况；按失效处理比返回一个
            // 没有真正续上的「成功」安全
            log.warn("任务 {} 锁住后未能续租，影响行数 {}", taskId, affected);
            return Outcome.lost();
        }
        return Outcome.renewed(leaseSeconds);
    }

    private static boolean isDeadlock(Throwable ex) {
        for (Throwable cause = ex; cause != null; cause = cause.getCause()) {
            if (cause instanceof SQLException sqlException && sqlException.getErrorCode() == 1213) {
                return true;
            }
        }
        return false;
    }
}
