package com.agentlab.transaction;

import com.agentlab.common.ServiceUnavailableException;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.dao.DataAccessException;
import org.springframework.stereotype.Component;
import org.springframework.transaction.TransactionException;
import org.springframework.transaction.support.TransactionCallback;
import org.springframework.transaction.support.TransactionTemplate;

import java.sql.SQLException;

/**
 * 在数据库事务上执行死锁重试。
 *
 * <p>每次尝试都开一个新事务；遇到 MySQL 死锁（{@link SQLException} 错误码 1213，可位于
 * cause 链任意深度）就整体重做事务体，总共最多尝试 3 次、无退避。死锁重试耗尽或其它
 * {@link DataAccessException} / {@link TransactionException} 统一翻译成
 * {@link ServiceUnavailableException}，消息由调用方给出；其它异常原样上抛。
 *
 * <p>事务体会被重复执行，调用方必须保证它只做可随事务回滚的数据库操作。
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class DeadlockRetryTemplate {

    /** 总共最多尝试的次数，首次尝试也计入。 */
    private static final int MAX_ATTEMPTS = 3;

    private final TransactionTemplate transactionTemplate;

    /**
     * 在事务内执行 {@code body}，死锁时重做。
     *
     * @param operation      日志里的操作描述，如「领取任务」「任务 123 续租」
     * @param failureMessage 数据库不可用时 {@link ServiceUnavailableException} 的消息
     */
    public <T> T execute(String operation, String failureMessage, TransactionCallback<T> body) {
        for (int attempt = 1; ; attempt++) {
            try {
                return transactionTemplate.execute(body);
            } catch (DataAccessException | TransactionException ex) {
                if (isDeadlock(ex)) {
                    if (attempt >= MAX_ATTEMPTS) {
                        log.warn("{}连续 {} 次遇到死锁，放弃本次尝试", operation, attempt);
                        throw new ServiceUnavailableException(failureMessage);
                    }
                    log.debug("{}遇到死锁，第 {} 次重试", operation, attempt);
                    continue;
                }
                log.warn("{}时数据库不可用: {}", operation, ex.getMessage());
                throw new ServiceUnavailableException(failureMessage);
            }
        }
    }

    /**
     * 识别死锁。Spring 对 MySQL 的死锁（错误码 1213）会抛
     * {@code DeadlockLoserDataAccessException} 或 {@code CannotAcquireLockException}，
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
}
