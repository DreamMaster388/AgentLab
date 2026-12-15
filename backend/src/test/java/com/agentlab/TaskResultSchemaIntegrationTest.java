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
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;

/**
 * 01 结果表结构：{@code task_result} 的主键、外键（删除受限）、列类型与可空性；
 * 放宽后的归属约束：四个状态保留三列被放行，{@code pending} 带归属被拒。
 *
 * <p>断言来自规格：直接 SQL 撞约束，看库放不放行，不看被测代码。
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Import(TestcontainersConfiguration.class)
class TaskResultSchemaIntegrationTest {

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @Test
    @DisplayName("task_result 的列与类型：model_patch 为 MEDIUMTEXT、total_cost 为 DECIMAL(12,4)、error 可空")
    void resultTableHasExpectedColumns() {
        List<Map<String, Object>> columns = jdbcTemplate.queryForList(
                "select column_name, data_type, column_type, is_nullable, numeric_precision, numeric_scale, "
                        + "character_maximum_length "
                        + "from information_schema.columns "
                        + "where table_schema = database() and table_name = 'task_result' "
                        + "order by ordinal_position");

        assertThat(columns).extracting(column -> column.get("COLUMN_NAME")).containsExactly(
                "task_id", "instance_id", "model_patch", "error",
                "steps", "tokens", "total_cost", "duration_seconds", "completed_at");

        Map<String, Object> patch = columnOf(columns, "model_patch");
        assertThat(patch.get("COLUMN_TYPE").toString()).startsWith("mediumtext");

        Map<String, Object> cost = columnOf(columns, "total_cost");
        assertThat(cost.get("DATA_TYPE")).isEqualTo("decimal");
        assertThat(((Number) cost.get("NUMERIC_PRECISION")).intValue()).isEqualTo(12);
        assertThat(((Number) cost.get("NUMERIC_SCALE")).intValue()).isEqualTo(4);

        Map<String, Object> tokens = columnOf(columns, "tokens");
        assertThat(tokens.get("DATA_TYPE")).isEqualTo("bigint");

        Map<String, Object> steps = columnOf(columns, "steps");
        assertThat(steps.get("DATA_TYPE")).isEqualTo("int");

        Map<String, Object> duration = columnOf(columns, "duration_seconds");
        assertThat(duration.get("DATA_TYPE")).isEqualTo("double");

        Map<String, Object> instanceId = columnOf(columns, "instance_id");
        assertThat(instanceId.get("COLUMN_TYPE").toString()).startsWith("mediumtext");

        Map<String, Object> error = columnOf(columns, "error");
        assertThat(error.get("COLUMN_TYPE").toString()).startsWith("mediumtext");
        assertThat(error.get("IS_NULLABLE")).isEqualTo("YES");

        assertThat(jdbcTemplate.queryForObject(
                "select count(*) from information_schema.key_column_usage "
                        + "where table_schema = database() and table_name = 'task_result' and constraint_name = 'PRIMARY'",
                Integer.class)).as("主键").isEqualTo(1);
        assertThat(jdbcTemplate.queryForObject(
                "select column_name from information_schema.key_column_usage "
                        + "where table_schema = database() and table_name = 'task_result' and constraint_name = 'PRIMARY'",
                String.class)).isEqualTo("task_id");

        // 外键指向 task 且删除受限（RESTRICT / NO ACTION）
        assertThat(jdbcTemplate.queryForObject(
                "select delete_rule from information_schema.referential_constraints "
                        + "where constraint_schema = database() and constraint_name = 'fk_task_result_task'",
                String.class)).as("外键删除策略").isIn("RESTRICT", "NO ACTION");
        assertThat(jdbcTemplate.queryForObject(
                "select referenced_table_name from information_schema.key_column_usage "
                        + "where table_schema = database() and table_name = 'task_result' "
                        + "and constraint_name = 'fk_task_result_task'",
                String.class)).isEqualTo("task");
    }

    @Test
    @DisplayName("结果表不存 status 与 worker_id 列")
    void resultTableHasNoStatusOrWorkerColumns() {
        List<String> names = jdbcTemplate.queryForList(
                "select column_name from information_schema.columns "
                        + "where table_schema = database() and table_name = 'task_result'",
                String.class);

        assertThat(names).doesNotContain("status", "worker_id");
    }

    @Test
    @DisplayName("succeeded / failed 的行保留归属三列被放行")
    void finishedWithOwnershipIsAllowed() {
        for (String status : List.of("succeeded", "failed")) {
            String taskId = pendingTask();
            jdbcTemplate.update(
                    "update task set status = 'claimed', worker_id = 'w-fin', claimed_at = now(3), "
                            + "lease_expires_at = date_add(now(3), interval 60 second) where task_id = ?",
                    taskId);

            jdbcTemplate.update("update task set status = ? where task_id = ?", status, taskId);

            assertThat(jdbcTemplate.queryForObject(
                    "select concat(status, '/', worker_id) from task where task_id = ?", String.class, taskId))
                    .isEqualTo(status + "/w-fin");
        }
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
    @DisplayName("succeeded 的行缺归属列仍被拒绝")
    void finishedWithoutOwnershipIsRejected() {
        String taskId = pendingTask();

        assertCheckViolated(() -> jdbcTemplate.update(
                "update task set status = 'succeeded' where task_id = ?", taskId));
    }

    @Test
    @DisplayName("结果行引用不存在的任务被外键拒绝")
    void resultRowForMissingTaskIsRejected() {
        Throwable thrown = catchThrowable(() -> jdbcTemplate.update(
                "insert into task_result (task_id, instance_id, model_patch, error, steps, tokens, "
                        + "total_cost, duration_seconds, completed_at) "
                        + "values (?, 'a__b-1', '', null, 0, 0, 0, 0, now(3))",
                UUID.randomUUID().toString()));

        assertThat(thrown).isInstanceOf(DataAccessException.class);
        SQLException sqlException = (SQLException) ((DataAccessException) thrown).getMostSpecificCause();
        assertThat(sqlException.getErrorCode()).as("外键违反 1452").isEqualTo(1452);
    }

    // ---------- helpers ----------

    private static Map<String, Object> columnOf(List<Map<String, Object>> columns, String name) {
        return columns.stream()
                .filter(column -> name.equals(column.get("COLUMN_NAME")))
                .findFirst()
                .orElseThrow(() -> new AssertionError("缺少列 " + name));
    }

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
                configId, "结果表结构-" + configId.substring(0, 8));

        String taskId = UUID.randomUUID().toString();
        jdbcTemplate.update(
                "insert into task (task_id, agent_config_id, executor, payload, status) "
                        + "values (?, ?, 'swebench_generate', cast('{}' as json), 'pending')",
                taskId, configId);
        return taskId;
    }
}
