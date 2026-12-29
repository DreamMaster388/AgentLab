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
 * 01 结果表结构：{@code task_result} 恰好三列（{@code task_id} / {@code result} /
 * {@code completed_at}）、主键、外键（删除受限）、{@code result} 是能存任意 JSON 对象的 JSON 列；
 * 归属约束：四个状态保留三列被放行，{@code pending} 带归属被拒。
 *
 * <p>断言来自规格：直接 SQL 撞约束，看库放不放行，不看被测代码。
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Import(TestcontainersConfiguration.class)
class TaskResultSchemaIntegrationTest {

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @Test
    @DisplayName("task_result 的列与类型：恰好三列，result 为 JSON 非空，completed_at 为 datetime(3)")
    void resultTableHasExpectedColumns() {
        List<Map<String, Object>> columns = jdbcTemplate.queryForList(
                "select column_name, data_type, column_type, is_nullable, datetime_precision "
                        + "from information_schema.columns "
                        + "where table_schema = database() and table_name = 'task_result' "
                        + "order by ordinal_position");

        assertThat(columns).extracting(column -> column.get("COLUMN_NAME"))
                .containsExactly("task_id", "result", "completed_at");

        Map<String, Object> result = columnOf(columns, "result");
        assertThat(result.get("DATA_TYPE")).isEqualTo("json");
        assertThat(result.get("IS_NULLABLE")).isEqualTo("NO");

        Map<String, Object> completedAt = columnOf(columns, "completed_at");
        assertThat(completedAt.get("DATA_TYPE")).isEqualTo("datetime");
        assertThat(((Number) completedAt.get("DATETIME_PRECISION")).intValue()).isEqualTo(3);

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
    @DisplayName("result 列能存任意 JSON 对象：嵌套数组与未知键都放行")
    void resultColumnAcceptsArbitraryJsonObject() {
        String taskId = finishedTask();

        jdbcTemplate.update(
                "insert into task_result (task_id, result, completed_at) values (?, cast(? as json), now(3))",
                taskId, "{\"nested\":{\"k\":[1,2,3]},\"unknown_metric\":12.5}");

        assertThat(jdbcTemplate.queryForObject(
                "select json_extract(result, '$.unknown_metric') from task_result where task_id = ?",
                String.class, taskId)).isEqualTo("12.5");
    }

    @Test
    @DisplayName("succeeded / failed 的行保留归属三列被放行")
    void finishedWithOwnershipIsAllowed() {
        for (String status : List.of("succeeded", "failed")) {
            String taskId = pendingTask();
            jdbcTemplate.update(
                    "update task set status = 'claimed', attempt = 1, worker_id = 'w-fin', claimed_at = now(3), "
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

        // attempt 与状态一起改到 1，让唯一不合法的只有缺失的归属三列
        assertCheckViolated(() -> jdbcTemplate.update(
                "update task set status = 'succeeded', attempt = 1 where task_id = ?", taskId));
    }

    @Test
    @DisplayName("结果行引用不存在的任务被外键拒绝")
    void resultRowForMissingTaskIsRejected() {
        Throwable thrown = catchThrowable(() -> jdbcTemplate.update(
                "insert into task_result (task_id, result, completed_at) "
                        + "values (?, cast('{}' as json), now(3))",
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

    /** 造一条已 succeeded 的任务，用来挂结果行（pending 行不允许有结果，会挡住别的测试清理）。 */
    private String finishedTask() {
        String taskId = pendingTask();
        jdbcTemplate.update(
                "update task set status = 'claimed', attempt = 1, worker_id = 'w-res', claimed_at = now(3), "
                        + "lease_expires_at = date_add(now(3), interval 60 second) where task_id = ?",
                taskId);
        jdbcTemplate.update("update task set status = 'succeeded' where task_id = ?", taskId);
        return taskId;
    }

    private String pendingTask() {
        String configId = UUID.randomUUID().toString();
        jdbcTemplate.update(
                "insert into agent_config (agent_config_id, name, description, config) values (?, ?, null, '{}')",
                configId, "结果表结构-" + configId.substring(0, 8));

        String taskId = UUID.randomUUID().toString();
        TestDatasets.ensure(jdbcTemplate);
        jdbcTemplate.update(
                "insert into task (task_id, agent_config_id, executor, payload, status, dataset_id, instance_id, experiment_id, repetition) "
                        + "values (?, ?, 'swebench_generate', cast('{}' as json), 'pending', 'test-ds', 'test-inst', '" + TestExperiments.SHARED_EXPERIMENT_ID + "', 1)",
                taskId, configId);
        return taskId;
    }
}
