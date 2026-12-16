package com.agentlab.service;

import com.agentlab.common.ServiceUnavailableException;
import com.agentlab.config.ClaimProperties;
import com.agentlab.entity.Task;
import com.agentlab.mapper.TaskMapper;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.dao.DataAccessException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.TransactionException;
import org.springframework.transaction.support.TransactionTemplate;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.sql.SQLException;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;

/**
 * 任务的领取与长轮询。
 *
 * <p>一次领取 = 一个短事务：锁住一条可领任务（{@code pending} 或 {@code expired}）、把它置为
 * 已领、{@code attempt} 加一、提交。锁只覆盖这两句，提交后才构造响应，因此持有行锁的时间与
 * 网络往返无关。并发领取靠 {@code FOR UPDATE SKIP LOCKED} 跳过对方锁住的行，一条任务最多
 * 分配一次。可领取队列<b>不定序</b>：取到哪条算哪条。
 *
 * <p>长轮询在请求线程内循环：先立即试一次，无任务则等待固定周期再试，直到
 * {@code wait_seconds} 用尽。等待期间不持有数据库连接、不持有行锁，因此挂起多个请求
 * 不会拖干连接池；代价是一个挂起请求会占用一个 Tomcat 线程直到期限结束。
 *
 * <p>{@code lease_seconds} 只在响应里，不落库；库里的 {@code lease_expires_at} 由数据库时钟算出。
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class TaskClaimService {

    /**
     * 长轮询的扫描周期。刻意硬编码：它决定「任务入队后多久能被空转的 worker 看到」，
     * 是协议行为的一部分，做成配置项会让同一份契约在不同部署下表现不同（ADR 0006）。
     */
    static final Duration SCAN_INTERVAL = Duration.ofSeconds(5);

    /** 任务信封的六个键，顺序即响应体字段顺序。 */
    private static final String KEY_TASK_ID = "task_id";
    private static final String KEY_AGENT_CONFIG_ID = "agent_config_id";
    private static final String KEY_EXECUTOR = "executor";
    private static final String KEY_PAYLOAD = "payload";
    private static final String KEY_ATTEMPT = "attempt";
    private static final String KEY_LEASE_SECONDS = "lease_seconds";

    /**
     * 死锁重试次数上限。
     *
     * <p>领取会改 {@code status}，而 {@code status} 是队列索引的首列，并发事务在同一条索引
     * 前缀上各自插入/删除索引项，MySQL 偶发判定为死锁并回滚其中一个事务（实测 20 轮 8 线程里
     * 出现约一轮）。死锁是瞬态且预期内的，重试一次即可，不该让 worker 看到 503。
     */
    private static final int MAX_DEADLOCK_RETRIES = 3;

    private final TaskMapper taskMapper;

    private final TransactionTemplate transactionTemplate;

    private final ClaimProperties claimProperties;

    /**
     * 领取一条任务，按 {@code waitSeconds} 挂起重试；最终仍无任务返回 {@code null}，
     * 由控制器翻译成 204。
     *
     * <p>数据库访问异常（含开启/提交事务阶段取不到连接、超时抛出的
     * {@link TransactionException}）统一翻译成 {@link ServiceUnavailableException}：
     * 对本接口而言「取不到连接」与「查询超时」都是「现在不行、稍后可能行」，worker 据此
     * 退避重试；其它异常保持原样上抛，不伪装成可重试。
     */
    public Map<String, Object> claim(String workerId, List<String> executors, BigDecimal waitSeconds) {
        long deadline = System.nanoTime() + toNanos(waitSeconds);

        while (true) {
            Map<String, Object> envelope = tryClaimOnce(workerId, executors);
            if (envelope != null) {
                return envelope;
            }

            // 期限已到：本次不再尝试，直接返回 204。判断放在尝试之后，
            // 保证 wait_seconds = 0 时仍然试过一次。
            long remaining = deadline - System.nanoTime();
            if (remaining <= 0) {
                return null;
            }

            if (!sleep(Math.min(SCAN_INTERVAL.toNanos(), remaining))) {
                // 线程被中断：按无任务收尾并恢复中断标记，交由上层容器处理
                Thread.currentThread().interrupt();
                return null;
            }
        }
    }

    /** 一次领取尝试；没有可领任务返回 {@code null}。 */
    private Map<String, Object> tryClaimOnce(String workerId, List<String> executors) {
        for (int attempt = 1; ; attempt++) {
            try {
                return transactionTemplate.execute(status -> claimInTransaction(workerId, executors));
            } catch (DataAccessException | TransactionException ex) {
                if (isDeadlock(ex)) {
                    // 死锁意味着本事务被整体回滚，重做一遍是安全的：没有副作用需要撤销
                    if (attempt >= MAX_DEADLOCK_RETRIES) {
                        log.warn("领取任务连续 {} 次遇到死锁，放弃本次尝试", attempt);
                        throw new ServiceUnavailableException("任务队列不可用");
                    }
                    log.debug("领取任务遇到死锁，第 {} 次重试", attempt);
                    continue;
                }
                log.warn("领取任务时数据库不可用: {}", ex.getMessage());
                throw new ServiceUnavailableException("任务队列不可用");
            }
        }
    }

    /**
     * 识别死锁。Spring 对 MySQL 的死锁（错误码 1213）会抛
     * {@link DeadlockLoserDataAccessException} 或 {@link CannotAcquireLockException}，
     * 取决于出错发生在语句还是提交阶段，因此按错误码判断而不是按异常类型。
     */
    private static boolean isDeadlock(Throwable ex) {
        for (Throwable cause = ex; cause != null; cause = cause.getCause()) {
            if (cause instanceof SQLException sqlException && sqlException.getErrorCode() == 1213) {
                return true;
            }
        }
        return false;
    }

    /**
     * 一次领取的事务：选一条可领任务（{@code pending} 或 {@code expired}）→ 置为 {@code claimed}、
     * {@code attempt} 加一、写入归属与租约 → 用加一之后的 {@code attempt} 构造信封。
     *
     * <p>可领取队列不定序、也不按 {@code worker_id} 回避，因此这里没有任何 FIFO 或
     * 「跳过自己上次那条」的判定；{@code attempt} 是这次领取与上一次领取的唯一区别。
     * 状态按 {@code pending}、{@code expired} 逐个等值查询，不能合并成
     * {@code status IN (...)}：后者会退化成全索引扫描并把不匹配的 executor 行也锁住。
     */
    private Map<String, Object> claimInTransaction(String workerId, List<String> executors) {
        String taskId = taskMapper.selectClaimableIdForUpdate(executors, "pending");
        if (taskId == null) {
            taskId = taskMapper.selectClaimableIdForUpdate(executors, "expired");
        }
        if (taskId == null) {
            return null;
        }

        // 同一事务内按主键回读整行：选取语句只锁主键是为了保住覆盖索引下的 SKIP LOCKED
        // 并发度，整行内容在这里取；此时该行已被本事务锁住，读到的一定是锁前快照，
        // 与 markClaimed 更新的是同一行。
        Task candidate = taskMapper.selectById(taskId);
        if (candidate == null) {
            log.warn("任务 {} 选中后回读不到", taskId);
            return null;
        }

        int affected = taskMapper.markClaimed(
                taskId, workerId, claimProperties.getLeaseSeconds(), Task.MAX_ATTEMPTS);
        if (affected != 1) {
            // 行刚被本事务锁住却没能更新，说明状态在锁外被改过，属于不应发生的情况；
            // 返回 null 让请求重试比返回一条归属可疑的信封安全
            log.warn("任务 {} 选中后未能置为已领，影响行数 {}", taskId, affected);
            return null;
        }

        // 授予的 attempt 就是加一之后的那个值：一次成功领取对应唯一的一个 attempt
        return envelopeOf(candidate, candidate.getAttempt() + 1, claimProperties.getLeaseSeconds());
    }

    /**
     * 构造任务信封：手建有序 Map 而不是 DTO，理由与 worker 视图一致——
     * 字段集由契约定死（六个键、不许额外字段），显式列出比靠命名策略转换更不容易走样。
     * {@code attempt} 是本次领取授予的编号，worker 在 heartbeat / complete 里原样回传；
     * 尝试上限不下发。
     */
    private static Map<String, Object> envelopeOf(Task task, int attempt, int leaseSeconds) {
        Map<String, Object> envelope = new LinkedHashMap<>();
        envelope.put(KEY_TASK_ID, task.getTaskId());
        envelope.put(KEY_AGENT_CONFIG_ID, task.getAgentConfigId());
        envelope.put(KEY_EXECUTOR, task.getExecutor());
        envelope.put(KEY_PAYLOAD, task.getPayload());
        envelope.put(KEY_ATTEMPT, attempt);
        envelope.put(KEY_LEASE_SECONDS, leaseSeconds);
        return envelope;
    }

    /**
     * {@code wait_seconds} 是秒的十进制表示，向下取整到毫秒：多等几微秒无意义，
     * 而向上取整会让「wait_seconds = 0」变成真的等待。
     */
    private static long toNanos(BigDecimal waitSeconds) {
        long millis = waitSeconds.movePointRight(3).setScale(0, RoundingMode.FLOOR).longValue();
        return Duration.ofMillis(millis).toNanos();
    }

    private static boolean sleep(long nanos) {
        try {
            TimeUnit.NANOSECONDS.sleep(nanos);
            return true;
        } catch (InterruptedException interrupted) {
            return false;
        }
    }
}
