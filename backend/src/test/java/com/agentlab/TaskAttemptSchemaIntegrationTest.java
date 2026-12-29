package com.agentlab;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;

import java.sql.SQLException;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;

/**
 * attempt 与状态绑死的表结构约束（V7）：{@code pending} ⇔ 0、{@code claimed} / {@code succeeded} /
 * {@code failed} 允许 1..3、{@code expired} 只允许 1..2、{@code exhausted} 只能是 3；
 * 归属三列非空规则沿用 V5 并把 {@code exhausted} 纳入；队列索引收窄成 {@code (status, executor)}。
 *
 * <p>断言来自规格：直接 SQL 撞 CHECK，看库放不放行，不看被测代码。
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Import(TestcontainersConfiguration.class)
class TaskAttemptSchemaIntegrationTest {

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @Test
    @DisplayName("pending 的行 attempt 只能是 0")
    void pendingMustHaveAttemptZero() {
        String taskId = pendingTask();

        assertAttemptCheckViolated(() ->
                jdbcTemplate.update("update task set attempt = 1 where task_id = ?", taskId));
    }

    @Test
    @DisplayName("claimed 的行 attempt 只能是 1..3")
    void claimedAttemptRangeIsOneToThree() {
        assertAttemptCheckViolated(() -> jdbcTemplate.update(
                "update task set status = 'claimed', attempt = 0, worker_id = 'w', claimed_at = now(3), "
                        + "lease_expires_at = date_add(now(3), interval 60 second) where task_id = ?",
                pendingTask()));
        assertAttemptCheckViolated(() -> jdbcTemplate.update(
                "update task set status = 'claimed', attempt = 4, worker_id = 'w', claimed_at = now(3), "
                        + "lease_expires_at = date_add(now(3), interval 60 second) where task_id = ?",
                pendingTask()));

        String taskId = pendingTask();
        jdbcTemplate.update(
                "update task set status = 'claimed', attempt = 3, worker_id = 'w', claimed_at = now(3), "
                        + "lease_expires_at = date_add(now(3), interval 60 second) where task_id = ?",
                taskId);
        assertThat(jdbcTemplate.queryForObject(
                "select concat(status, '/', attempt) from task where task_id = ?", String.class, taskId))
                .isEqualTo("claimed/3");
    }

    @Test
    @DisplayName("expired 只允许 attempt 1..2：attempt = 3 的到期行不能停在 expired")
    void expiredAllowsOnlyAttemptOneAndTwo() {
        for (int attempt : new int[]{1, 2}) {
            String taskId = claimedTask(attempt);
            jdbcTemplate.update("update task set status = 'expired' where task_id = ?", taskId);

            assertThat(jdbcTemplate.queryForObject(
                    "select concat(status, '/', attempt) from task where task_id = ?", String.class, taskId))
                    .isEqualTo("expired/" + attempt);
        }

        String exhaustedAttemptExpired = claimedTask(3);
        assertAttemptCheckViolated(() ->
                jdbcTemplate.update("update task set status = 'expired' where task_id = ?", exhaustedAttemptExpired));
    }

    @Test
    @DisplayName("exhausted 只能是 attempt = 3，且必须保留归属三列")
    void exhaustedRequiresAttemptThreeAndOwnership() {
        assertAttemptCheckViolated(() ->
                jdbcTemplate.update("update task set status = 'exhausted' where task_id = ?", claimedTask(2)));

        String taskId = claimedTask(3);
        jdbcTemplate.update("update task set status = 'exhausted' where task_id = ?", taskId);
        assertThat(jdbcTemplate.queryForObject(
                "select concat(status, '/', attempt, '/', worker_id) from task where task_id = ?",
                String.class, taskId))
                .isEqualTo("exhausted/3/w-owner");

        assertOwnershipCheckViolated(() -> jdbcTemplate.update(
                "update task set worker_id = null, claimed_at = null, lease_expires_at = null "
                        + "where task_id = ?",
                taskId));
    }

    @Test
    @DisplayName("succeeded / failed 的 attempt 同样只能是 1..3")
    void finishedAttemptRangeIsOneToThree() {
        assertAttemptCheckViolated(() -> jdbcTemplate.update(
                "update task set status = 'succeeded', attempt = 4 where task_id = ?", claimedTask(1)));

        String taskId = claimedTask(3);
        jdbcTemplate.update("update task set status = 'failed' where task_id = ?", taskId);
        assertThat(jdbcTemplate.queryForObject(
                "select concat(status, '/', attempt) from task where task_id = ?", String.class, taskId))
                .isEqualTo("failed/3");
    }

    @Test
    @DisplayName("两条 CHECK 都叫得出名字：chk_task_attempt 与 chk_task_claim_ownership")
    void constraintsAreNamed() {
        var checks = jdbcTemplate.queryForList(
                "select constraint_name from information_schema.table_constraints "
                        + "where table_schema = database() and table_name = 'task' and constraint_type = 'CHECK'",
                String.class);

        assertThat(checks).contains("chk_task_attempt", "chk_task_claim_ownership", "chk_task_status");
    }

    // ---------- helpers ----------

    private static void assertAttemptCheckViolated(Runnable action) {
        assertCheckViolated(action, "chk_task_attempt");
    }

    private static void assertOwnershipCheckViolated(Runnable action) {
        assertCheckViolated(action, "chk_task_claim_ownership");
    }

    /** MySQL 的 CHECK 违反是错误码 3819；按最具体的 SQLException 断言更稳。 */
    private static void assertCheckViolated(Runnable action, String constraintName) {
        Throwable thrown = catchThrowable(action::run);
        assertThat(thrown).as("CHECK 违反").isInstanceOf(DataAccessException.class);
        SQLException sqlException = (SQLException) ((DataAccessException) thrown).getMostSpecificCause();
        assertThat(sqlException.getErrorCode()).isEqualTo(3819);
        assertThat(sqlException.getMessage()).contains(constraintName);
    }

    private String pendingTask() {
        String configId = UUID.randomUUID().toString();
        jdbcTemplate.update(
                "insert into agent_config (agent_config_id, name, description, config) values (?, ?, null, '{}')",
                configId, "尝试表结构-" + configId.substring(0, 8));

        String taskId = UUID.randomUUID().toString();
        TestDatasets.ensure(jdbcTemplate);
        jdbcTemplate.update(
                "insert into task (task_id, agent_config_id, executor, payload, status, dataset_id, instance_id, experiment_id, repetition) "
                        + "values (?, ?, 'swebench_generate', cast('{}' as json), 'pending', 'test-ds', 'test-inst', '" + TestExperiments.SHARED_EXPERIMENT_ID + "', 1)",
                taskId, configId);
        return taskId;
    }

    private String claimedTask(int attempt) {
        String taskId = pendingTask();
        jdbcTemplate.update(
                "update task set status = 'claimed', attempt = ?, worker_id = 'w-owner', claimed_at = now(3), "
                        + "lease_expires_at = date_add(now(3), interval 60 second) where task_id = ?",
                attempt, taskId);
        return taskId;
    }
}
