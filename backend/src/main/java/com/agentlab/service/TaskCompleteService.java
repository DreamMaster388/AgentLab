package com.agentlab.service;

import com.agentlab.common.ConflictException;
import com.agentlab.common.LeaseLostException;
import com.agentlab.common.NotFoundException;
import com.agentlab.common.ServiceUnavailableException;
import com.agentlab.dto.TaskResultView;
import com.agentlab.entity.Task;
import com.agentlab.entity.TaskCompleteState;
import com.agentlab.entity.TaskResult;
import com.agentlab.mapper.TaskMapper;
import com.agentlab.mapper.TaskResultMapper;
import com.agentlab.validation.CompleteRequestValidator;
import com.agentlab.validation.ResultValidatorRegistry;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.dao.DataAccessException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.TransactionException;
import org.springframework.transaction.support.TransactionTemplate;

import java.sql.SQLException;
import java.util.Map;

/**
 * 任务完成（{@code POST /api/tasks/{task_id}/complete}）。
 *
 * <p>一次提交 = 一个短事务：锁住任务行、读出租约快照、判定、把任务刷成终态并插入结果行、
 * 提交。判定与写入必须在同一个事务里并且锁住同一行，否则「读到仍是 claimed 且未过期」
 * 与「写入终态」之间，过期扫描器可以把行刷成 {@code expired}，结果会落进一条已过期的任务。
 *
 * <p>时间全部取自数据库时钟：{@code lease_expired} 与 {@code completed_at} 都由 SQL 计算，
 * 应用与数据库时钟不一致时不会得出两个结论。
 *
 * <p>平台不解释结果体的内容：{@code result} 原样入库。
 *
 * <p>{@code attempt} 是「这次提交属于哪一次领取」的唯一凭据：只有当前 {@code attempt} 的
 * 合法持有者能首次提交，已失效的 {@code attempt} 永远 410。
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class TaskCompleteService {

    /** 死锁重试次数上限，与领取、心跳一致：死锁是瞬态，重试比让 worker 看到 503 好。 */
    private static final int MAX_DEADLOCK_RETRIES = 3;

    private static final ObjectMapper JSON = new ObjectMapper();

    private final TaskMapper taskMapper;

    private final TaskResultMapper taskResultMapper;

    private final ResultValidatorRegistry resultValidatorRegistry;

    private final TransactionTemplate transactionTemplate;

    /**
     * 一次提交的判定结果。拒绝类判定要在事务提交后才抛出，所以结果先从事务里带出来：
     * 在事务内抛异常会把「顺手翻成 expired / exhausted」一起回滚掉。
     */
    private enum Outcome {
        CREATED, DUPLICATE, NOT_FOUND, LEASE_LOST, NOT_OWNED, ATTEMPT_CONFLICT
    }

    /**
     * 提交一条任务的结果。
     *
     * <p>数据库访问异常（含取不到连接、超时与死锁重试耗尽）统一翻译成
     * {@link ServiceUnavailableException}：对 worker 而言这是「现在不行、稍后可能行」，
     * 据此退避重试。其它异常保持原样上抛。
     */
    public void complete(String taskId, CompleteRequestValidator.CompleteRequest request) {
        Outcome outcome = runWithDeadlockRetry(taskId, request);
        switch (outcome) {
            case NOT_FOUND -> throw new NotFoundException("任务不存在");
            case LEASE_LOST -> throw new LeaseLostException("任务租约已失效");
            case NOT_OWNED -> throw new ConflictException("任务不属于该 worker");
            case ATTEMPT_CONFLICT -> throw new ConflictException("执行编号冲突");
            default -> {
                // CREATED 与 DUPLICATE 都是 200：重复提交不覆盖第一次结果
            }
        }
    }

    private Outcome runWithDeadlockRetry(String taskId, CompleteRequestValidator.CompleteRequest request) {
        for (int attempt = 1; ; attempt++) {
            try {
                return transactionTemplate.execute(status -> completeInTransaction(taskId, request));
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
     * 判定顺序固定：行不存在 → 不是 {@code claimed}（{@code pending} / {@code expired} /
     * {@code exhausted} 一律 410；{@code succeeded} / {@code failed} 只在 {@code attempt} 等于
     * 当前且 {@code worker_id} 一致时 200 幂等，其余 410）→ 仍 {@code claimed} 但已过期
     * （顺手按 {@code attempt} 翻成 {@code expired} 或 {@code exhausted}）→ 请求 {@code attempt}
     * 小于当前 410（旧执行的结果必须丢弃）→ 大于当前 409「执行编号冲突」→ {@code attempt} 相等
     * 而 {@code worker_id} 不符 409「任务不属于该 worker」→ 按 {@code task.executor} 分派的结果
     * 校验器（不过抛 400，整个事务回滚）→ 首次提交落库。
     */
    private Outcome completeInTransaction(String taskId, CompleteRequestValidator.CompleteRequest request) {
        TaskCompleteState state = taskMapper.selectCompleteStateForUpdate(taskId);
        if (state == null) {
            return Outcome.NOT_FOUND;
        }
        if (!"claimed".equals(state.getStatus())) {
            return switch (state.getStatus()) {
                case "succeeded", "failed" -> {
                    // 幂等只在 attempt 与 worker_id 都还属于这一次执行时成立：上一次尝试的
                    // worker 重发不能被当成幂等成功
                    if (request.attempt() == state.getAttempt()
                            && request.workerId().equals(state.getWorkerId())) {
                        yield Outcome.DUPLICATE;
                    }
                    yield Outcome.LEASE_LOST;
                }
                default -> Outcome.LEASE_LOST;
            };
        }
        if (Boolean.TRUE.equals(state.getLeaseExpired())) {
            // 被动判定与后台扫描写的是同一个状态，这里顺手刷掉可以少等一个扫描周期
            taskMapper.markExpired(taskId, Task.MAX_ATTEMPTS);
            return Outcome.LEASE_LOST;
        }
        if (request.attempt() < state.getAttempt()) {
            return Outcome.LEASE_LOST;
        }
        if (request.attempt() > state.getAttempt()) {
            return Outcome.ATTEMPT_CONFLICT;
        }
        if (!request.workerId().equals(state.getWorkerId())) {
            return Outcome.NOT_OWNED;
        }

        // 结果体校验按任务的执行器分派；失败抛 400 并由本事务回滚整个过程（任务状态不变、不落结果行）
        resultValidatorRegistry.validate(toTask(taskId, state), request.result());

        String finalStatus = "ok".equals(request.status()) ? "succeeded" : "failed";
        int affected = taskMapper.markFinished(taskId, request.workerId(), request.attempt(), finalStatus);
        if (affected != 1) {
            // 行已被本事务锁住却没能更新，属于不应发生的情况；按失效处理比返回静默的成功安全
            log.warn("任务 {} 锁住后未能置为终态，影响行数 {}", taskId, affected);
            return Outcome.LEASE_LOST;
        }

        TaskResult entity = new TaskResult();
        entity.setTaskId(taskId);
        entity.setResult(jsonTextOf(request.result()));
        taskResultMapper.insertWithDatabaseClock(entity);
        return Outcome.CREATED;
    }

    /**
     * 把锁行快照拼成校验器要看的任务记录：只填它会读的两项（执行器与载荷），
     * 不为了凑实体再去查一次库——这一行刚被本事务锁住，回读只会多一次往返。
     */
    private static Task toTask(String taskId, TaskCompleteState state) {
        Task task = new Task();
        task.setTaskId(taskId);
        task.setExecutor(state.getExecutor());
        task.setPayload(parsePayload(state.getPayload()));
        return task;
    }

    private static Map<String, Object> parsePayload(String payload) {
        if (payload == null) {
            return null;
        }
        try {
            return JSON.readValue(payload, new TypeReference<Map<String, Object>>() {
            });
        } catch (Exception ex) {
            throw new IllegalStateException("任务载荷无法解析", ex);
        }
    }

    /**
     * 结果体的 JSON 文本，原样入库：不解析成结构化实体、不裁剪键、不做归一化。
     */
    private static String jsonTextOf(JsonNode result) {
        try {
            return JSON.writeValueAsString(result);
        } catch (Exception ex) {
            throw new IllegalStateException("结果体无法序列化", ex);
        }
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
