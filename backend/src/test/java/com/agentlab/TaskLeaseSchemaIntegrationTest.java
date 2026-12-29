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
 * 02 放宽归属约束后的表结构：{@code expired} 的行允许保留归属三列，
 * {@code pending} 仍必须三列全空，{@code claimed} 仍必须三列全非空。
 *
 * <p>断言来自规格：直接 SQL 撞 CHECK，看库放不放行。
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Import(TestcontainersConfiguration.class)
class TaskLeaseSchemaIntegrationTest {

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @Test
    @DisplayName("expired 的行保留归属三列被放行")
    void expiredWithOwnershipIsAllowed() {
        String taskId = pendingTask();
        jdbcTemplate.update(
                "update task set status = 'claimed', attempt = 1, worker_id = 'w-exp', claimed_at = now(3), "
                        + "lease_expires_at = date_add(now(3), interval 60 second) where task_id = ?",
                taskId);

        jdbcTemplate.update("update task set status = 'expired' where task_id = ?", taskId);

        assertThat(jdbcTemplate.queryForObject(
                "select concat(status, '/', worker_id) from task where task_id = ?", String.class, taskId))
                .isEqualTo("expired/w-exp");
    }

    @Test
    @DisplayName("pending 的行带归属列仍被拒绝")
    void pendingWithOwnershipIsRejected() {
        String taskId = pendingTask();

        assertCheckViolated(() -> jdbcTemplate.update(
                "update task set worker_id = 'w-pending', claimed_at = now(3), "
                        + "lease_expires_at = date_add(now(3), interval 60 second) where task_id = ?",
                taskId));
    }

    @Test
    @DisplayName("claimed 的行缺归属列仍被拒绝")
    void claimedWithoutOwnershipIsRejected() {
        String taskId = pendingTask();

        assertCheckViolated(() -> jdbcTemplate.update(
                "update task set status = 'claimed', attempt = 1, worker_id = 'w-claim' where task_id = ?", taskId));
    }

    @Test
    @DisplayName("succeeded / failed 缺归属列被拒绝（V5 起保留归属，约束见 TaskResultSchemaIntegrationTest）")
    void finishedWithOwnershipIsRejected() {
        String taskId = pendingTask();

        // attempt 与状态一起改到 1，让唯一不合法的只有缺失的归属三列
        assertCheckViolated(() -> jdbcTemplate.update(
                "update task set status = 'succeeded', attempt = 1 where task_id = ?", taskId));
    }

    // ---------- helpers ----------

    /** MySQL 的 CHECK 违反是错误码 3819；按最具体的 SQLException 断言更稳。 */
    private static void assertCheckViolated(Runnable action) {
        Throwable thrown = catchThrowable(action::run);
        assertThat(thrown).as("CHECK 违反").isInstanceOf(DataAccessException.class);
        SQLException sqlException = (SQLException) ((DataAccessException) thrown).getMostSpecificCause();
        assertThat(sqlException.getErrorCode()).isEqualTo(3819);
        assertThat(sqlException.getMessage()).contains("chk_task_claim_ownership");
    }

    private String pendingTask() {
        String configId = UUID.randomUUID().toString();
        jdbcTemplate.update(
                "insert into agent_config (agent_config_id, name, description, config) values (?, ?, null, '{}')",
                configId, "租约表结构-" + configId.substring(0, 8));

        String taskId = UUID.randomUUID().toString();
        TestDatasets.ensure(jdbcTemplate);
        jdbcTemplate.update(
                "insert into task (task_id, agent_config_id, executor, payload, status, dataset_id, instance_id, experiment_id, repetition) "
                        + "values (?, ?, 'swebench_generate', cast('{}' as json), 'pending', 'test-ds', 'test-inst', '" + TestExperiments.SHARED_EXPERIMENT_ID + "', 1)",
                taskId, configId);
        return taskId;
    }
}
