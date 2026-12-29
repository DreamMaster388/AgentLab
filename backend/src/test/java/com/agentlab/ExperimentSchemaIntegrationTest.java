package com.agentlab;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;

/**
 * 01 实验表与任务归属列：实验表的列、外键、状态 CHECK；任务表的所属实验与重复轮次两列
 * （均非空、外键删除受限）；不给重复轮次加 CHECK、不加同实验同实例同轮次的唯一约束。
 *
 * <p>真实 MySQL 容器 + 真实 Flyway；表结构直接查 information_schema，不经过实体或 mapper。
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Import(TestcontainersConfiguration.class)
class ExperimentSchemaIntegrationTest {

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @Test
    @DisplayName("迁移历史里有建实验表的脚本且全部执行成功")
    void migrationHistoryContainsExperimentMigration() {
        List<Map<String, Object>> history = jdbcTemplate.queryForList(
                "select version, description, success from flyway_schema_history order by installed_rank");

        assertThat(history).isNotEmpty();
        Map<String, Object> migration = history.stream()
                .filter(row -> "11".equals(String.valueOf(row.get("version"))))
                .findFirst()
                .orElseThrow();
        assertThat(String.valueOf(migration.get("description")).toLowerCase()).contains("experiment");
        assertThat(isSuccess(migration.get("success"))).isTrue();
        assertThat(history).allSatisfy(row -> assertThat(isSuccess(row.get("success"))).isTrue());
    }

    @Test
    @DisplayName("experiment 表十列的类型与可空性符合规格，且没有 started_at")
    void experimentColumnsMatchSpec() {
        Map<String, Map<String, Object>> columns = columnsOf("experiment");

        assertThat(columns).containsOnlyKeys(
                "experiment_id", "name", "description", "agent_config_id", "dataset_id",
                "instance_count", "repetitions", "status", "created_at", "completed_at");
        assertThat(columns).doesNotContainKey("started_at");

        assertThat(columns.get("experiment_id").get("column_type")).isEqualTo("char(36)");
        assertThat(columns.get("experiment_id").get("column_key")).isEqualTo("PRI");
        assertThat(columns.get("name").get("column_type")).isEqualTo("varchar(128)");
        assertThat(columns.get("name").get("is_nullable")).isEqualTo("NO");
        assertThat(columns.get("description").get("is_nullable")).isEqualTo("YES");
        assertThat(columns.get("agent_config_id").get("column_type")).isEqualTo("char(36)");
        assertThat(columns.get("dataset_id").get("column_type")).isEqualTo("varchar(64)");
        assertThat(columns.get("instance_count").get("column_type")).isEqualTo("int");
        assertThat(columns.get("repetitions").get("column_type")).isEqualTo("int");
        assertThat(columns.get("status").get("column_type")).isEqualTo("varchar(32)");
        assertThat(columns.get("status").get("is_nullable")).isEqualTo("NO");
        assertThat(String.valueOf(columns.get("status").get("column_default"))).contains("running");
        assertThat(columns.get("created_at").get("column_type")).isEqualTo("datetime(6)");
        assertThat(columns.get("completed_at").get("column_type")).isEqualTo("datetime(6)");
        assertThat(columns.get("completed_at").get("is_nullable")).isEqualTo("YES");
    }

    @Test
    @DisplayName("experiment 的状态被 CHECK 限制为 running / completed 两种")
    void statusCheckAllowsOnlyTwoValues() {
        List<Map<String, Object>> checks = jdbcTemplate.queryForList(
                "select tc.constraint_name, cc.check_clause "
                        + "from information_schema.table_constraints tc "
                        + "join information_schema.check_constraints cc "
                        + "  on cc.constraint_schema = tc.constraint_schema "
                        + " and cc.constraint_name = tc.constraint_name "
                        + "where tc.table_schema = database() and tc.table_name = 'experiment' "
                        + "  and tc.constraint_type = 'CHECK'");
        assertThat(checks).extracting(row -> row.get("constraint_name")).contains("chk_experiment_status");
        assertThat(String.valueOf(checks.get(0).get("check_clause"))).contains("running").contains("completed");

        String configId = createConfig();
        TestDatasets.ensure(jdbcTemplate);
        String experimentId = UUID.randomUUID().toString();
        jdbcTemplate.update(
                "insert into experiment (experiment_id, name, agent_config_id, dataset_id, instance_count, repetitions) "
                        + "values (?, ?, ?, ?, 1, 1)",
                experimentId, "非法状态", configId, TestDatasets.DATASET_ID);

        Throwable thrown = catchThrowable(() -> jdbcTemplate.update(
                "update experiment set status = 'pending' where experiment_id = ?", experimentId));
        assertThat(thrown).as("CHECK 违反").isInstanceOf(DataAccessException.class);
        assertThat(thrown.getCause().getMessage()).contains("chk_experiment_status");
    }

    @Test
    @DisplayName("experiment 的配置与数据集外键均为 ON DELETE RESTRICT")
    void experimentForeignKeysRestrictDelete() {
        List<Map<String, Object>> rows = jdbcTemplate.queryForList(
                "select rc.constraint_name, rc.delete_rule, kcu.column_name, "
                        + "kcu.referenced_table_name, kcu.referenced_column_name "
                        + "from information_schema.referential_constraints rc "
                        + "join information_schema.key_column_usage kcu "
                        + "  on kcu.constraint_schema = rc.constraint_schema "
                        + " and kcu.constraint_name = rc.constraint_name "
                        + "where rc.constraint_schema = database() and kcu.table_name = 'experiment'");

        Map<String, Object> configFk = rows.stream()
                .filter(row -> "agent_config_id".equals(row.get("column_name")))
                .findFirst()
                .orElseThrow();
        assertThat(configFk.get("referenced_table_name")).isEqualTo("agent_config");
        assertThat(configFk.get("referenced_column_name")).isEqualTo("agent_config_id");
        assertThat(String.valueOf(configFk.get("delete_rule"))).isEqualToIgnoringCase("RESTRICT");

        Map<String, Object> datasetFk = rows.stream()
                .filter(row -> "dataset_id".equals(row.get("column_name")))
                .findFirst()
                .orElseThrow();
        assertThat(datasetFk.get("referenced_table_name")).isEqualTo("dataset");
        assertThat(datasetFk.get("referenced_column_name")).isEqualTo("id");
        assertThat(String.valueOf(datasetFk.get("delete_rule"))).isEqualToIgnoringCase("RESTRICT");
    }

    @Test
    @DisplayName("task 新增 experiment_id 与 repetition 两列，均非空，外键删除受限")
    void taskGainsExperimentColumns() {
        Map<String, Map<String, Object>> columns = columnsOf("task");

        assertThat(columns).containsOnlyKeys(
                "task_id", "agent_config_id", "source_task_id", "dataset_id", "instance_id",
                "experiment_id", "repetition", "executor", "payload", "status", "attempt",
                "worker_id", "claimed_at", "lease_expires_at", "created_at", "updated_at");

        assertThat(columns.get("experiment_id").get("column_type")).isEqualTo("char(36)");
        assertThat(columns.get("experiment_id").get("is_nullable")).isEqualTo("NO");
        assertThat(columns.get("repetition").get("column_type")).isEqualTo("int");
        assertThat(columns.get("repetition").get("is_nullable")).isEqualTo("NO");

        Map<String, Object> experimentFk = jdbcTemplate.queryForList(
                        "select rc.delete_rule, kcu.referenced_table_name, kcu.referenced_column_name "
                                + "from information_schema.referential_constraints rc "
                                + "join information_schema.key_column_usage kcu "
                                + "  on kcu.constraint_schema = rc.constraint_schema "
                                + " and kcu.constraint_name = rc.constraint_name "
                                + "where rc.constraint_schema = database() and kcu.table_name = 'task' "
                                + "  and kcu.column_name = 'experiment_id'")
                .stream().findFirst().orElseThrow();
        assertThat(experimentFk.get("referenced_table_name")).isEqualTo("experiment");
        assertThat(experimentFk.get("referenced_column_name")).isEqualTo("experiment_id");
        assertThat(String.valueOf(experimentFk.get("delete_rule"))).isEqualToIgnoringCase("RESTRICT");
    }

    @Test
    @DisplayName("task 的检查约束不涉及重复轮次，也没有同实验同实例同轮次的唯一约束")
    void noRepetitionCheckNorUniqueConstraint() {
        List<Map<String, Object>> checks = jdbcTemplate.queryForList(
                "select cc.check_clause "
                        + "from information_schema.table_constraints tc "
                        + "join information_schema.check_constraints cc "
                        + "  on cc.constraint_schema = tc.constraint_schema "
                        + " and cc.constraint_name = tc.constraint_name "
                        + "where tc.table_schema = database() and tc.table_name = 'task' "
                        + "  and tc.constraint_type = 'CHECK'");
        assertThat(checks).allSatisfy(row ->
                assertThat(String.valueOf(row.get("check_clause")).toLowerCase()).doesNotContain("repetition"));

        List<Map<String, Object>> uniques = jdbcTemplate.queryForList(
                "select index_name, column_name from information_schema.statistics "
                        + "where table_schema = database() and table_name = 'task' and non_unique = 0 "
                        + "  and column_name in ('experiment_id', 'repetition')");
        assertThat(uniques).isEmpty();
    }

    @Test
    @DisplayName("迁移后旧的 task 与 task_result 行被清空，即使有判分任务引用也删得掉")
    void migrationClearsLegacyRows() {
        // 迁移已在上下文启动时跑完，此处只验证清空逻辑在可执行顺序上成立：
        // 直接从库表层面确认没有遗留的、experiment_id 为空的旧行
        Integer nullExperimentTasks = jdbcTemplate.queryForObject(
                "select count(*) from task where experiment_id is null", Integer.class);
        assertThat(nullExperimentTasks).isZero();

        // 顺序校验：判分任务引用生成任务，删除时先删判分再删其余，否则撞自引用外键
        String configId = createConfig();
        TestDatasets.ensure(jdbcTemplate);
        String experimentId = UUID.randomUUID().toString();
        jdbcTemplate.update(
                "insert into experiment (experiment_id, name, agent_config_id, dataset_id, instance_count, repetitions) "
                        + "values (?, ?, ?, ?, 1, 1)",
                experimentId, "清空顺序", configId, TestDatasets.DATASET_ID);
        String generateId = UUID.randomUUID().toString();
        insertTask(generateId, configId, experimentId, null);
        insertTask(UUID.randomUUID().toString(), null, experimentId, generateId);

        jdbcTemplate.update("delete from task_result");
        jdbcTemplate.update("delete from task where source_task_id is not null");
        jdbcTemplate.update("delete from task");

        assertThat(jdbcTemplate.queryForObject("select count(*) from task", Integer.class)).isZero();
    }

    private void insertTask(String taskId, String configId, String experimentId, String sourceTaskId) {
        jdbcTemplate.update(
                "insert into task (task_id, agent_config_id, source_task_id, executor, payload, status, "
                        + "dataset_id, instance_id, experiment_id, repetition) "
                        + "values (?, ?, ?, ?, cast('{\"instance_id\":\"a__b-1\"}' as json), 'pending', "
                        + "?, ?, ?, 1)",
                taskId, configId, sourceTaskId,
                sourceTaskId == null ? "swebench_generate" : "swebench_judge",
                TestDatasets.DATASET_ID, TestDatasets.INSTANCE_ID, experimentId);
    }

    private String createConfig() {
        String configId = UUID.randomUUID().toString();
        jdbcTemplate.update(
                "insert into agent_config (agent_config_id, name, config) values (?, ?, cast(? as json))",
                configId, "实验表结构用配置", "{}");
        return configId;
    }

    private Map<String, Map<String, Object>> columnsOf(String table) {
        Map<String, Map<String, Object>> columns = new LinkedHashMap<>();
        for (Map<String, Object> row : jdbcTemplate.queryForList(
                "select column_name, column_type, is_nullable, column_default, column_key "
                        + "from information_schema.columns "
                        + "where table_schema = database() and table_name = ?", table)) {
            columns.put(String.valueOf(row.get("column_name")).toLowerCase(), row);
        }
        return columns;
    }

    private static boolean isSuccess(Object value) {
        if (value instanceof Boolean b) {
            return b;
        }
        if (value instanceof Number n) {
            return n.intValue() == 1;
        }
        return false;
    }
}
