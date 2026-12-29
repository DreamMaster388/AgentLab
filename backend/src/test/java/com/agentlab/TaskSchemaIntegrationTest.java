package com.agentlab;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.context.annotation.Import;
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
 * 01 任务表结构：十一列（含领取归属三列与 {@code attempt}）、主键、外键、队列/列表索引、
 * 状态与执行器的 CHECK。
 *
 * <p>真实 MySQL 容器 + 真实 Flyway 迁移，表结构直接查 information_schema，
 * 不经过实体或 mapper。
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Import(TestcontainersConfiguration.class)
class TaskSchemaIntegrationTest {

    @Autowired
    private TestRestTemplate restTemplate;

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @Test
    @DisplayName("迁移历史里有建 task 表的脚本，且执行成功")
    void migrationHistoryContainsTaskMigration() {
        List<Map<String, Object>> history = jdbcTemplate.queryForList(
                "select version, description, success from flyway_schema_history order by installed_rank");

        assertThat(history).isNotEmpty();
        Map<String, Object> taskMigration = history.stream()
                .filter(row -> "2".equals(String.valueOf(row.get("version"))))
                .findFirst()
                .orElseThrow();
        assertThat(String.valueOf(taskMigration.get("description")).toLowerCase()).contains("task");
        assertThat(isSuccess(taskMigration.get("success"))).isTrue();
        assertThat(history).allSatisfy(row -> assertThat(isSuccess(row.get("success"))).isTrue());
    }

    @Test
    @DisplayName("task 表的固有列与领取归属列的类型、可空性与主键符合规格")
    void taskColumnsMatchSpec() {
        Map<String, Map<String, Object>> columns = columnsOf("task");

        assertThat(columns).hasSize(16);
        assertThat(columns).containsKeys("worker_id", "claimed_at", "lease_expires_at", "attempt", "source_task_id", "dataset_id", "instance_id",
                "experiment_id", "repetition");
        assertThat(columns).doesNotContainKey("lease_seconds");

        Map<String, Object> attempt = columns.get("attempt");
        assertThat(String.valueOf(attempt.get("column_type"))).isEqualTo("int");
        assertThat(String.valueOf(attempt.get("is_nullable"))).isEqualTo("NO");
        assertThat(String.valueOf(attempt.get("column_default"))).isEqualTo("0");

        Map<String, Object> id = columns.get("task_id");
        assertThat(id).as("主键列存在").isNotNull();
        assertThat(String.valueOf(id.get("column_type"))).isEqualTo("char(36)");
        assertThat(String.valueOf(id.get("column_key"))).isEqualTo("PRI");

        Map<String, Object> agentConfigId = columns.get("agent_config_id");
        assertThat(String.valueOf(agentConfigId.get("column_type"))).isEqualTo("char(36)");
        assertThat(String.valueOf(agentConfigId.get("is_nullable"))).as("判分任务不读配置").isEqualTo("YES");

        Map<String, Object> executor = columns.get("executor");
        assertThat(String.valueOf(executor.get("column_type"))).isEqualTo("varchar(32)");
        assertThat(String.valueOf(executor.get("is_nullable"))).isEqualTo("NO");

        Map<String, Object> payload = columns.get("payload");
        assertThat(String.valueOf(payload.get("column_type"))).isEqualTo("json");
        assertThat(String.valueOf(payload.get("is_nullable"))).isEqualTo("NO");

        Map<String, Object> status = columns.get("status");
        assertThat(String.valueOf(status.get("column_type"))).isEqualTo("varchar(32)");
        assertThat(String.valueOf(status.get("is_nullable"))).isEqualTo("NO");
        assertThat(String.valueOf(status.get("column_default"))).contains("pending");

        assertThat(String.valueOf(columns.get("created_at").get("column_type"))).isEqualTo("datetime(3)");
        assertThat(String.valueOf(columns.get("updated_at").get("column_type"))).isEqualTo("datetime(3)");
    }

    @Test
    @DisplayName("队列索引是 (status, executor)，列表索引是 created_at")
    void queueAndListIndexesExist() {
        Map<String, List<String>> indexes = indexesOf("task");

        assertThat(indexes.get("idx_task_queue"))
                .as("领取不定序，队列索引只有状态与执行器两列")
                .containsExactly("status", "executor");
        assertThat(indexes.get("idx_task_created_at")).containsExactly("created_at");
    }

    @Test
    @DisplayName("外键指向 agent_config 且为 ON DELETE RESTRICT")
    void foreignKeyRestrictsDelete() {
        List<Map<String, Object>> rows = jdbcTemplate.queryForList(
                "select rc.constraint_name, rc.delete_rule, kcu.column_name, "
                        + "kcu.referenced_table_name, kcu.referenced_column_name "
                        + "from information_schema.referential_constraints rc "
                        + "join information_schema.key_column_usage kcu "
                        + "  on kcu.constraint_schema = rc.constraint_schema "
                        + " and kcu.constraint_name = rc.constraint_name "
                        + "where rc.constraint_schema = database() and kcu.table_name = 'task'");

        assertThat(rows).hasSize(4);
        Map<String, Object> fk = rows.stream()
                .filter(row -> "agent_config_id".equals(row.get("column_name")))
                .findFirst()
                .orElseThrow();
        assertThat(fk.get("column_name")).isEqualTo("agent_config_id");
        assertThat(fk.get("referenced_table_name")).isEqualTo("agent_config");
        assertThat(fk.get("referenced_column_name")).isEqualTo("agent_config_id");
        assertThat(String.valueOf(fk.get("delete_rule"))).isEqualToIgnoringCase("RESTRICT");

        Map<String, Object> datasetFk = rows.stream()
                .filter(row -> "dataset_id".equals(row.get("column_name")))
                .findFirst()
                .orElseThrow();
        assertThat(datasetFk.get("referenced_table_name")).isEqualTo("dataset");
        assertThat(datasetFk.get("referenced_column_name")).isEqualTo("id");
        assertThat(String.valueOf(datasetFk.get("delete_rule"))).isEqualToIgnoringCase("RESTRICT");
    }

    @Test
    @DisplayName("状态与执行器各有一条 CHECK")
    void statusAndExecutorHaveChecks() {
        List<Map<String, Object>> checks = jdbcTemplate.queryForList(
                "select tc.constraint_name, cc.check_clause "
                        + "from information_schema.table_constraints tc "
                        + "join information_schema.check_constraints cc "
                        + "  on cc.constraint_schema = tc.constraint_schema "
                        + " and cc.constraint_name = tc.constraint_name "
                        + "where tc.table_schema = database() and tc.table_name = 'task' "
                        + " and tc.constraint_type = 'CHECK'");

        assertThat(checks).extracting(row -> row.get("constraint_name"))
                .contains("chk_task_status", "chk_task_executor");
        String clauses = checks.stream()
                .map(row -> String.valueOf(row.get("check_clause")))
                .reduce("", (a, b) -> a + " " + b);
        assertThat(clauses).contains("pending").contains("claimed").contains("succeeded")
                .contains("failed").contains("expired").contains("exhausted");
        assertThat(clauses).contains("swebench_generate").contains("swebench_judge");
    }

    @Test
    @DisplayName("被任务引用的配置无法用直接 SQL 删除，说明外键兜底生效")
    void directSqlDeleteOfReferencedConfigFails() {
        String configId = createConfig();
        TestDatasets.ensure(jdbcTemplate);
        jdbcTemplate.update(
                "insert into task (task_id, agent_config_id, executor, payload, dataset_id, instance_id, experiment_id, repetition) values (?, ?, ?, ?, 'test-ds', 'test-inst', '" + TestExperiments.SHARED_EXPERIMENT_ID + "', 1)",
                UUID.randomUUID().toString(), configId, "swebench_generate", "{\"instance_id\":\"a__b-1\"}");

        assertThatThrownBy(() -> jdbcTemplate.update(
                "delete from agent_config where agent_config_id = ?", configId))
                .as("外键 ON DELETE RESTRICT 应拒绝删除被引用的配置")
                .isInstanceOf(org.springframework.dao.DataIntegrityViolationException.class);

        assertThat(jdbcTemplate.queryForObject(
                "select count(*) from agent_config where agent_config_id = ?", Integer.class, configId))
                .isEqualTo(1);
    }

    // ---------- helpers ----------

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

    private String createConfig() {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("name", "任务表结构用配置");
        body.put("config", Map.of("tools", "Read"));
        ResponseEntity<Map> response = restTemplate.postForEntity("/api/admin/agent-configs", body, Map.class);
        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.CREATED);
        return String.valueOf(((Map<String, Object>) response.getBody().get("data")).get("agent_config_id"));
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
