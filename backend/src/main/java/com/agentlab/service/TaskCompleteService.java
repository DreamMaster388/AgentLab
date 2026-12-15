package com.agentlab.service;

import com.agentlab.common.ConflictException;
import com.agentlab.common.LeaseLostException;
import com.agentlab.common.NotFoundException;
import com.agentlab.common.ServiceUnavailableException;
import com.agentlab.dto.TaskResultView;
import com.agentlab.entity.TaskCompleteState;
import com.agentlab.entity.TaskResult;
import com.agentlab.mapper.TaskMapper;
import com.agentlab.mapper.TaskResultMapper;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.dao.DataAccessException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.TransactionException;
import org.springframework.transaction.support.TransactionTemplate;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.sql.SQLException;

/**
 * 任务完成（{@code POST /api/tasks/{task_id}/complete}）。
 *
 * <p>一次提交 = 一个短事务：锁住任务行、读出租约快照、判定、把任务刷成终态并插入结果行、
 * 提交。判定与写入必须在同一个事务里并且锁住同一行，否则「读到仍是 claimed 且未过期」
 * 与「写入终态」之间，过期扫描器可以把行刷成 {@code expired}，结果会落进一条已过期的任务。
 *
 * <p>时间全部取自数据库时钟：{@code lease_expired} 与 {@code completed_at} 都由 SQL 计算，
 * 应用与数据库时钟不一致时不会得出两个结论。
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class TaskCompleteService {

    /** 死锁重试次数上限，与领取、心跳一致：死锁是瞬态，重试比让 worker 看到 503 好。 */
    private static final int MAX_DEADLOCK_RETRIES = 3;

    private final TaskMapper taskMapper;

    private final TaskResultMapper taskResultMapper;

    private final TransactionTemplate transactionTemplate;

    /**
     * 一次提交的判定结果。拒绝类判定要在事务提交后才抛出，所以结果先从事务里带出来：
     * 在事务内抛异常会把「顺手标成 expired」一起回滚掉。
     */
    private enum Outcome {
        CREATED, DUPLICATE, NOT_FOUND, LEASE_LOST, NOT_OWNED, INSTANCE_MISMATCH
    }

    /**
     * 提交一条任务的结果。
     *
     * <p>数据库访问异常（含取不到连接、超时与死锁重试耗尽）统一翻译成
     * {@link ServiceUnavailableException}：对 worker 而言这是「现在不行、稍后可能行」，
     * 据此退避重试。其它异常保持原样上抛。
     */
    public void complete(String taskId, CompleteResultValidator.CompleteResult result) {
        Outcome outcome = runWithDeadlockRetry(taskId, result);
        switch (outcome) {
            case NOT_FOUND -> throw new NotFoundException("任务不存在");
            case LEASE_LOST -> throw new LeaseLostException("任务租约已失效");
            case NOT_OWNED -> throw new ConflictException("任务不属于该 worker");
            case INSTANCE_MISMATCH -> throw new ConflictException("instance_id 与任务不一致");
            default -> {
                // CREATED 与 DUPLICATE 都是 200：重复提交不覆盖第一次结果
            }
        }
    }

    private Outcome runWithDeadlockRetry(String taskId, CompleteResultValidator.CompleteResult result) {
        for (int attempt = 1; ; attempt++) {
            try {
                return transactionTemplate.execute(status -> completeInTransaction(taskId, result));
            } catch (DataAccessException | TransactionException ex) {
                if (isDeadlock(ex)) {
                    if (attempt >= MAX_DEADLOCK_RETRIES) {
                        log.warn("任务 {} 提交结果连续 {} 次遇到死锁，放弃本次尝试", taskId, attempt);
                        throw new ServiceUnavailableException("任务队列不可用");
                    }
                    log.debug("任务 {} 提交结果遇到死锁，第 {} 次重试", taskId, attempt);
                    continue;
                }
                log.warn("任务 {} 提交结果时数据库不可用: {}", taskId, ex.getMessage());
                throw new ServiceUnavailableException("任务队列不可用");
            }
        }
    }

    /**
     * 判定顺序固定：行不存在 → 不是 {@code claimed}（含 {@code pending} / {@code expired} /
     * {@code succeeded} / {@code failed}）→ 仍 {@code claimed} 但已过期（顺手刷成
     * {@code expired}）→ 归属不符 → {@code instance_id} 不符 → 已完成且同 worker 幂等 →
     * 首次提交落库。
     */
    private Outcome completeInTransaction(String taskId, CompleteResultValidator.CompleteResult result) {
        TaskCompleteState state = taskMapper.selectCompleteStateForUpdate(taskId);
        if (state == null) {
            return Outcome.NOT_FOUND;
        }
        if (!"claimed".equals(state.getStatus())) {
            return switch (state.getStatus()) {
                case "succeeded", "failed" -> {
                    if (result.workerId().equals(state.getWorkerId())) {
                        // 幂等：只依赖状态与 worker_id，不比对请求体内容
                        yield Outcome.DUPLICATE;
                    }
                    yield Outcome.LEASE_LOST;
                }
                default -> Outcome.LEASE_LOST;
            };
        }
        if (Boolean.TRUE.equals(state.getLeaseExpired())) {
            // 被动判定与后台扫描写的是同一个状态，这里顺手刷掉可以少等一个扫描周期
            taskMapper.markExpired(taskId);
            return Outcome.LEASE_LOST;
        }
        if (!result.workerId().equals(state.getWorkerId())) {
            return Outcome.NOT_OWNED;
        }
        if (!result.instanceId().equals(state.getInstanceId())) {
            return Outcome.INSTANCE_MISMATCH;
        }

        String finalStatus = "ok".equals(result.status()) ? "succeeded" : "failed";
        int affected = taskMapper.markFinished(taskId, result.workerId(), finalStatus);
        if (affected != 1) {
            // 行已被本事务锁住却没能更新，属于不应发生的情况；按失效处理比返回静默的成功安全
            log.warn("任务 {} 锁住后未能置为终态，影响行数 {}", taskId, affected);
            return Outcome.LEASE_LOST;
        }

        TaskResult entity = new TaskResult();
        entity.setTaskId(taskId);
        entity.setInstanceId(result.instanceId());
        entity.setModelPatch(result.modelPatch());
        // ok 时请求体的空串 error 落成 NULL：「没有错误」与「错误文本为空」不混淆
        entity.setError(result.error().isEmpty() ? null : result.error());
        entity.setSteps((int) result.steps());
        entity.setTokens(result.tokens());
        entity.setTotalCost(result.totalCost().setScale(4, RoundingMode.HALF_UP));
        entity.setDurationSeconds(result.durationSeconds().doubleValue());
        taskResultMapper.insertWithDatabaseClock(entity);
        return Outcome.CREATED;
    }

    /**
     * 查询一条任务的结果视图；结果行不存在时返回 {@code null}，由控制器翻译成 404。
     * 「有没有结果」等价于「结果表有没有行」，不额外查任务状态。
     */
    public TaskResultView findResult(String taskId) {
        try {
            TaskResult entity = taskResultMapper.selectByTaskId(taskId);
            return entity == null ? null : TaskResultView.from(entity);
        } catch (DataAccessException ex) {
            log.warn("查询任务 {} 结果时数据库不可用: {}", taskId, ex.getMessage());
            throw new ServiceUnavailableException("任务队列不可用");
        }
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
