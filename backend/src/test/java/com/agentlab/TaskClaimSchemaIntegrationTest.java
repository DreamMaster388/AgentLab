package com.agentlab;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;

import java.sql.SQLException;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.catchThrowable;

/**
 * 01 领取所需的表结构：三个归属列可空，且库保证「已领」的行三列非空、其余状态三列皆空。
 *
 * <p>断言来自规格，不由被测代码推导：列名与可空性看 information_schema，
 * 约束是否生效靠直接 SQL 撞 CHECK。
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Import(TestcontainersConfiguration.class)
class TaskClaimSchemaIntegrationTest {

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @Test
    @DisplayName("task 表新增 worker_id / claimed_at / lease_expires_at 三列且均可空")
    void claimColumnsExistAndAreNullable() {
        List<String> nullableColumns = jdbcTemplate.queryForList(
                "select column_name from information_schema.columns "
                        + "where table_schema = database() and table_name = 'task' and is_nullable = 'YES'",
                String.class);

        assertThat(nullableColumns).contains("worker_id", "claimed_at", "lease_expires_at");
        // agent_config_id 与 source_task_id 自判分轮起允许为空（判分任务不读配置、必须带来源）
        assertThat(nullableColumns).contains("agent_config_id", "source_task_id");
        assertThat(nullableColumns).doesNotContain("task_id", "executor", "payload", "status");
    }

    @Test
    @DisplayName("存在约束保证已领任务必有归属，且租约时长不落库")
    void claimStateCheckConstraintExists() {
        List<String> checks = jdbcTemplate.queryForList(
                "select constraint_name from information_schema.table_constraints "
                        + "where table_schema = database() and table_name = 'task' and constraint_type = 'CHECK'",
                String.class);

        assertThat(checks).anyMatch(name -> name.toLowerCase().contains("claim"));

        List<String> columns = jdbcTemplate.queryForList(
                "select column_name from information_schema.columns "
                        + "where table_schema = database() and table_name = 'task'",
                String.class);
        assertThat(columns).doesNotContain("lease_seconds");
    }

    @Test
    @DisplayName("把待领取行改成已领却不写归属列，数据库拒绝")
    void claimedStatusWithoutOwnerIsRejected() {
        String taskId = pendingTask();

        assertCheckViolated(() -> jdbcTemplate.update(
                "update task set status = 'claimed', attempt = 1 where task_id = ?", taskId));
    }

    @Test
    @DisplayName("写入归属列后改回待领取，数据库拒绝，避免残留租约")
    void residualOwnerOnPendingIsRejected() {
        String taskId = pendingTask();
        jdbcTemplate.update(
                "update task set status = 'claimed', attempt = 1, worker_id = 'w-1', claimed_at = now(3), "
                        + "lease_expires_at = date_add(now(3), interval 60 second) where task_id = ?",
                taskId);

        assertCheckViolated(() -> jdbcTemplate.update(
                "update task set status = 'pending', attempt = 0 where task_id = ?", taskId));
    }

    // ---------- helpers ----------

    /** MySQL 的 CHECK 违反是错误码 3819，Spring 包成 DataAccessException，按其中最具体的 SQLException 断言更稳。 */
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
                configId, "领取表结构-" + configId.substring(0, 8));

        String taskId = UUID.randomUUID().toString();
        TestDatasets.ensure(jdbcTemplate);
        jdbcTemplate.update(
                "insert into task (task_id, agent_config_id, executor, payload, status, dataset_id, instance_id, experiment_id, repetition) "
                        + "values (?, ?, 'swebench_generate', cast('{}' as json), 'pending', 'test-ds', 'test-inst', '" + TestExperiments.SHARED_EXPERIMENT_ID + "', 1)",
                taskId, configId);
        return taskId;
    }
}
