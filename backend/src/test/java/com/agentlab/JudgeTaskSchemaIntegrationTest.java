package com.agentlab;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.context.annotation.Import;
import org.springframework.dao.DataAccessException;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;

import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * 01 判分任务的落库位置与溯源：{@code source_task_id} 可空、自引用外键 RESTRICT、
 * 「判分执行器 ⇔ 有来源」的 CHECK、「一个生成任务至多一个判分任务」的 UNIQUE，
 * 以及 {@code agent_config_id} 放开为可空。
 *
 * <p>真实 MySQL + 真实 Flyway，约束直接靠 SQL 写入撞，不经过实体或 service。
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Import(TestcontainersConfiguration.class)
class JudgeTaskSchemaIntegrationTest {

    @Autowired
    private TestRestTemplate restTemplate;

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @Test
    @DisplayName("source_task_id 可空、char(36)，agent_config_id 放开为可空，外键仍只指向 agent_config 与自身")
    void columnsAndForeignKeysMatchSpec() {
        Map<String, Map<String, Object>> columns = columnsOf("task");

        Map<String, Object> sourceTaskId = columns.get("source_task_id");
        assertThat(sourceTaskId).as("source_task_id 列存在").isNotNull();
        assertThat(String.valueOf(sourceTaskId.get("column_type"))).isEqualTo("char(36)");
        assertThat(String.valueOf(sourceTaskId.get("is_nullable"))).isEqualTo("YES");

        assertThat(String.valueOf(columns.get("agent_config_id").get("is_nullable")))
                .as("判分任务不读配置，配置编号必须允许为空")
                .isEqualTo("YES");

        List<Map<String, Object>> fks = jdbcTemplate.queryForList(
                "select rc.constraint_name, rc.delete_rule, kcu.column_name, "
                        + "kcu.referenced_table_name, kcu.referenced_column_name "
                        + "from information_schema.referential_constraints rc "
                        + "join information_schema.key_column_usage kcu "
                        + "  on kcu.constraint_schema = rc.constraint_schema "
                        + " and kcu.constraint_name = rc.constraint_name "
                        + "where rc.constraint_schema = database() and kcu.table_name = 'task'");

        Map<String, Map<String, Object>> byColumn = new HashMap<>();
        for (Map<String, Object> fk : fks) {
            byColumn.put(String.valueOf(fk.get("column_name")), fk);
        }
        assertThat(byColumn).containsOnlyKeys("agent_config_id", "source_task_id", "dataset_id", "experiment_id");
        Map<String, Object> selfFk = byColumn.get("source_task_id");
        assertThat(selfFk.get("referenced_table_name")).isEqualTo("task");
        assertThat(selfFk.get("referenced_column_name")).isEqualTo("task_id");
        assertThat(String.valueOf(selfFk.get("delete_rule"))).isEqualToIgnoringCase("RESTRICT");
    }

    @Test
    @DisplayName("source_task_id 上有唯一索引，一个生成任务至多一个判分任务")
    void sourceTaskIdIsUnique() {
        Map<String, List<String>> indexes = indexesOf("task");
        assertThat(indexes.values()).as("source_task_id 单列唯一索引").anyMatch(cols ->
                cols.equals(List.of("source_task_id")));
        String nonUnique = jdbcTemplate.queryForObject(
                "select non_unique from information_schema.statistics "
                        + "where table_schema = database() and table_name = 'task' "
                        + "and column_name = 'source_task_id' limit 1", String.class);
        assertThat(nonUnique).as("唯一索引的 non_unique 必须是 0").isEqualTo("0");

        String generateId = insertGenerateTask();
        insertJudgeTask(generateId);

        assertThatThrownBy(() -> insertJudgeTask(generateId))
                .as("同一生成任务的第二个判分任务应被唯一约束拒绝")
                .isInstanceOf(DataIntegrityViolationException.class);
    }

    @Test
    @DisplayName("判分任务必须有来源、生成任务不能带来源：CHECK 兜底")
    void executorAndSourceTaskIdAreCoupled() {
        String generateId = insertGenerateTask();

        TestDatasets.ensure(jdbcTemplate);
        assertThatThrownBy(() -> jdbcTemplate.update(
                "insert into task (task_id, agent_config_id, source_task_id, executor, payload, status, attempt, dataset_id, instance_id, experiment_id, repetition) "
                        + "values (?, null, null, 'swebench_judge', cast('{\"instance_id\":\"a__b-1\"}' as json), 'pending', 0, 'test-ds', 'test-inst', '" + TestExperiments.SHARED_EXPERIMENT_ID + "', 1)",
                UUID.randomUUID().toString()))
                .as("判分任务缺来源应被拒绝")
                .isInstanceOf(DataAccessException.class)
                .hasMessageContaining("chk_task_source_task");

        TestDatasets.ensure(jdbcTemplate);
        assertThatThrownBy(() -> jdbcTemplate.update(
                "insert into task (task_id, agent_config_id, source_task_id, executor, payload, status, attempt, dataset_id, instance_id, experiment_id, repetition) "
                        + "values (?, null, ?, 'swebench_generate', cast('{\"instance_id\":\"a__b-1\"}' as json), 'pending', 0, 'test-ds', 'test-inst', '" + TestExperiments.SHARED_EXPERIMENT_ID + "', 1)",
                UUID.randomUUID().toString(), generateId))
                .as("生成任务带来源应被拒绝")
                .isInstanceOf(DataAccessException.class)
                .hasMessageContaining("chk_task_source_task");
    }

    @Test
    @DisplayName("被判分任务引用的来源任务无法直接删除，说明自引用外键兜底生效")
    void sourceTaskCannotBeDeleted() {
        String generateId = insertGenerateTask();
        insertJudgeTask(generateId);

        assertThatThrownBy(() -> jdbcTemplate.update("delete from task where task_id = ?", generateId))
                .as("ON DELETE RESTRICT 应拒绝删除被判分任务引用的生成任务")
                .isInstanceOf(DataIntegrityViolationException.class);
    }

    @Test
    @DisplayName("ID 自引用列默认值：既有迁移后的生成任务 source_task_id 为 null")
    void generateTaskHasNullSource() {
        String generateId = insertGenerateTask();

        assertThat(jdbcTemplate.queryForObject(
                "select source_task_id from task where task_id = ?", String.class, generateId)).isNull();
    }

    // ---------- helpers ----------

    /** 造一条带配置引用的生成任务行（直接 SQL，避免依赖创建接口的载荷校验）。 */
    private String insertGenerateTask() {
        String configId = UUID.randomUUID().toString();
        TestDatasets.ensure(jdbcTemplate);
        jdbcTemplate.update(
                "insert into agent_config (agent_config_id, name, description, config) values (?, ?, null, '{}')",
                configId, "溯源-" + configId.substring(0, 8));
        String taskId = UUID.randomUUID().toString();
        TestDatasets.ensure(jdbcTemplate);
        jdbcTemplate.update(
                "insert into task (task_id, agent_config_id, executor, payload, status, attempt, dataset_id, instance_id, experiment_id, repetition) "
                        + "values (?, ?, 'swebench_generate', cast('{\"instance_id\":\"a__b-1\"}' as json), 'pending', 0, 'test-ds', 'test-inst', '" + TestExperiments.SHARED_EXPERIMENT_ID + "', 1)",
                taskId, configId);
        return taskId;
    }

    private void insertJudgeTask(String sourceTaskId) {
        TestDatasets.ensure(jdbcTemplate);
        jdbcTemplate.update(
                "insert into task (task_id, agent_config_id, source_task_id, executor, payload, status, attempt, dataset_id, instance_id, experiment_id, repetition) "
                        + "values (?, null, ?, 'swebench_judge', cast('{\"instance_id\":\"a__b-1\"}' as json), 'pending', 0, 'test-ds', 'test-inst', '" + TestExperiments.SHARED_EXPERIMENT_ID + "', 1)",
                UUID.randomUUID().toString(), sourceTaskId);
    }

    private Map<String, Map<String, Object>> columnsOf(String table) {
        Map<String, Map<String, Object>> columns = new HashMap<>();
        for (Map<String, Object> row : jdbcTemplate.queryForList(
                "select column_name, column_type, is_nullable, column_default, column_key "
                        + "from information_schema.columns "
                        + "where table_schema = database() and table_name = ?", table)) {
            columns.put(String.valueOf(row.get("column_name")).toLowerCase(), row);
        }
        return columns;
    }

    private Map<String, List<String>> indexesOf(String table) {
        Map<String, List<String>> indexes = new HashMap<>();
        for (Map<String, Object> row : jdbcTemplate.queryForList(
                "select index_name, column_name from information_schema.statistics "
                        + "where table_schema = database() and table_name = ? "
                        + "order by index_name, seq_in_index", table)) {
            indexes.computeIfAbsent(String.valueOf(row.get("index_name")), key -> new java.util.ArrayList<>())
                    .add(String.valueOf(row.get("column_name")));
        }
        return indexes;
    }
}
