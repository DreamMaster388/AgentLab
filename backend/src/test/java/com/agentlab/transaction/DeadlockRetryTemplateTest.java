package com.agentlab.transaction;

import com.agentlab.common.ConflictException;
import com.agentlab.common.ServiceUnavailableException;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.transaction.TransactionSystemException;
import org.springframework.transaction.support.SimpleTransactionStatus;
import org.springframework.transaction.support.TransactionCallback;
import org.springframework.transaction.support.TransactionTemplate;

import java.sql.SQLException;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class DeadlockRetryTemplateTest {

    private static final String OPERATION = "领取任务";

    private static final String FAILURE_MESSAGE = "服务暂不可用";

    private final ScriptedTransactionTemplate transactionTemplate = new ScriptedTransactionTemplate();

    private final DeadlockRetryTemplate retryTemplate = new DeadlockRetryTemplate(transactionTemplate);

    @Test
    @DisplayName("首次尝试成功：只执行一次事务并返回结果")
    void succeedsOnFirstAttempt() {
        String result = retryTemplate.execute(OPERATION, FAILURE_MESSAGE, status -> "完成");

        assertThat(result).isEqualTo("完成");
        assertThat(transactionTemplate.transactions).isEqualTo(1);
    }

    @Test
    @DisplayName("第 2 次尝试成功：死锁后重做，成功后不再尝试")
    void succeedsOnSecondAttempt() {
        AtomicInteger attempts = new AtomicInteger();

        String result = retryTemplate.execute(OPERATION, FAILURE_MESSAGE, status -> {
            if (attempts.incrementAndGet() == 1) {
                throw databaseFailureContaining(mysqlDeadlock());
            }
            return "完成";
        });

        assertThat(result).isEqualTo("完成");
        assertThat(transactionTemplate.transactions).isEqualTo(2);
        assertThat(attempts).hasValue(2);
    }

    @Test
    @DisplayName("第 3 次尝试成功：死锁两次后仍可成功")
    void succeedsOnThirdAttempt() {
        AtomicInteger attempts = new AtomicInteger();

        String result = retryTemplate.execute(OPERATION, FAILURE_MESSAGE, status -> {
            if (attempts.incrementAndGet() <= 2) {
                throw databaseFailureContaining(mysqlDeadlock());
            }
            return "完成";
        });

        assertThat(result).isEqualTo("完成");
        assertThat(transactionTemplate.transactions).isEqualTo(3);
        assertThat(attempts).hasValue(3);
    }

    @Test
    @DisplayName("提交阶段遇到死锁：重做事务")
    void retriesDeadlockDuringCommit() {
        transactionTemplate.failNextCommit(new TransactionSystemException(
                "提交失败", new IllegalStateException("外层", mysqlDeadlock())));

        String result = retryTemplate.execute(OPERATION, FAILURE_MESSAGE, status -> "完成");

        assertThat(result).isEqualTo("完成");
        assertThat(transactionTemplate.transactions).isEqualTo(2);
    }

    @Test
    @DisplayName("连续 3 次死锁：不再尝试，抛出调用方指定的 503 消息")
    void stopsAfterThreeDeadlocks() {
        assertThatThrownBy(() -> retryTemplate.execute(OPERATION, FAILURE_MESSAGE, status -> {
            throw databaseFailureContaining(mysqlDeadlock());
        }))
                .isInstanceOf(ServiceUnavailableException.class)
                .hasMessage(FAILURE_MESSAGE);

        assertThat(transactionTemplate.transactions).isEqualTo(3);
    }

    @Test
    @DisplayName("非死锁数据库异常：不重试，直接抛出调用方指定的 503")
    void doesNotRetryNonDeadlockDatabaseException() {
        AtomicInteger attempts = new AtomicInteger();

        assertThatThrownBy(() -> retryTemplate.execute(OPERATION, FAILURE_MESSAGE, status -> {
            attempts.incrementAndGet();
            throw new DataAccessResourceFailureException(
                    "数据库访问失败", new SQLException("锁等待超时", "40001", 1205));
        }))
                .isInstanceOf(ServiceUnavailableException.class)
                .hasMessage(FAILURE_MESSAGE);

        assertThat(transactionTemplate.transactions).isEqualTo(1);
        assertThat(attempts).hasValue(1);
    }

    @Test
    @DisplayName("非死锁事务异常：不重试，直接抛出调用方指定的 503")
    void doesNotRetryNonDeadlockTransactionException() {
        transactionTemplate.failNextCommit(new TransactionSystemException("提交失败"));

        assertThatThrownBy(() -> retryTemplate.execute(OPERATION, FAILURE_MESSAGE, status -> "完成"))
                .isInstanceOf(ServiceUnavailableException.class)
                .hasMessage(FAILURE_MESSAGE);

        assertThat(transactionTemplate.transactions).isEqualTo(1);
    }

    @Test
    @DisplayName("业务异常：不重试、不翻译，原样上抛")
    void propagatesBusinessException() {
        ConflictException businessException = new ConflictException("执行编号冲突");

        assertThatThrownBy(() -> retryTemplate.execute(OPERATION, FAILURE_MESSAGE, status -> {
            throw businessException;
        })).isSameAs(businessException);

        assertThat(transactionTemplate.transactions).isEqualTo(1);
    }

    private static DataAccessResourceFailureException databaseFailureContaining(SQLException deadlock) {
        return new DataAccessResourceFailureException(
                "数据库访问失败", new IllegalStateException("外层", deadlock));
    }

    /** 故意不用真实的 40001，验证识别只依赖错误码 1213。 */
    private static SQLException mysqlDeadlock() {
        return new SQLException("Deadlock found when trying to get lock", "HY000", 1213);
    }

    /**
     * 每个 execute 调用计一次事务；提交失败由 failNextCommit 排队的异常在回调执行完后抛出，
     * 对应真实事务管理器在提交阶段抛出的情形。
     */
    private static final class ScriptedTransactionTemplate extends TransactionTemplate {

        private final Deque<RuntimeException> commitFailures = new ArrayDeque<>();

        private int transactions;

        void failNextCommit(RuntimeException failure) {
            commitFailures.addLast(failure);
        }

        @Override
        public <T> T execute(TransactionCallback<T> action) {
            transactions++;
            T result = action.doInTransaction(new SimpleTransactionStatus());
            if (!commitFailures.isEmpty()) {
                throw commitFailures.removeFirst();
            }
            return result;
        }
    }
}
