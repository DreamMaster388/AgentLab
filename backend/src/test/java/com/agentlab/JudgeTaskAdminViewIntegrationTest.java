package com.agentlab;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.context.annotation.Import;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 01 管理端任务管理视图的溯源字段与配置删除保护的计数口径：
 * 列表项与详情都出 {@code source_task_id}（生成任务为 null），判分任务不推高配置引用数。
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Import(TestcontainersConfiguration.class)
class JudgeTaskAdminViewIntegrationTest {

    @Autowired
    private TestRestTemplate restTemplate;

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @Test
    @DisplayName("列表项与详情都带 source_task_id：生成任务为 null，判分任务指向来源")
    void adminViewExposesSourceTaskId() {
        String configId = createConfig("溯源视图");
        String generateId = createGenerateTask(configId, "astropy__astropy-12907");
        String judgeId = insertJudgeTask(generateId);

        Map<String, Object> generateItem = itemOf(generateId);
        assertThat(generateItem).containsKey("source_task_id");
        assertThat(generateItem.get("source_task_id")).isNull();

        Map<String, Object> judgeItem = itemOf(judgeId);
        assertThat(judgeItem.get("source_task_id")).isEqualTo(generateId);
        assertThat(judgeItem.get("agent_config_id")).isNull();
        assertThat(judgeItem.get("executor")).isEqualTo("swebench_judge");

        Map<String, Object> judgeDetail = dataOfOk(
                restTemplate.getForEntity("/api/admin/tasks/" + judgeId, Map.class));
        assertThat(judgeDetail.get("source_task_id")).isEqualTo(generateId);
        assertThat(judgeDetail.get("agent_config_id")).isNull();
    }

    @Test
    @DisplayName("配置删除保护只统计引用它的生成任务：判分任务不推高引用数")
    void judgeTaskDoesNotCountAsConfigReference() {
        String configId = createConfig("计数口径");
        String generateId = createGenerateTask(configId, "astropy__astropy-12908");
        insertJudgeTask(generateId);

        ResponseEntity<Map> response = restTemplate.exchange(
                "/api/admin/agent-configs/" + configId, HttpMethod.DELETE, null, Map.class);

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
        assertThat(String.valueOf(response.getBody().get("message")))
                .isEqualTo("agent 配置已被 1 个任务引用，禁止删除");
    }

    // ---------- helpers ----------

    private Map<String, Object> itemOf(String taskId) {
        Map<String, Object> page = dataOfOk(
                restTemplate.getForEntity("/api/admin/tasks?page=1&size=100", Map.class));
        for (Object raw : (java.util.List<?>) page.get("items")) {
            Map<?, ?> item = (Map<?, ?>) raw;
            if (taskId.equals(item.get("task_id"))) {
                @SuppressWarnings("unchecked")
                Map<String, Object> casted = (Map<String, Object>) item;
                return casted;
            }
        }
        throw new AssertionError("列表里找不到任务 " + taskId);
    }

    private Map<String, Object> dataOfOk(ResponseEntity<Map> response) {
        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
        @SuppressWarnings("unchecked")
        Map<String, Object> data = (Map<String, Object>) response.getBody().get("data");
        return data;
    }

    private String createConfig(String name) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("name", name);
        body.put("config", Map.of("tools", "Read"));
        ResponseEntity<Map> response = restTemplate.postForEntity("/api/admin/agent-configs", body, Map.class);
        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.CREATED);
        @SuppressWarnings("unchecked")
        Map<String, Object> data = (Map<String, Object>) response.getBody().get("data");
        return String.valueOf(data.get("agent_config_id"));
    }

    private String createGenerateTask(String configId, String instanceId) {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("instance_id", instanceId);
        payload.put("image", "swebench/example:latest");
        payload.put("problem_statement", "issue");
        payload.put("eval_script", "source /opt/miniconda3/bin/activate");
        payload.put("test_patch", "");
        payload.put("FAIL_TO_PASS", java.util.List.of());
        payload.put("PASS_TO_PASS", java.util.List.of());
        payload.put("repo", "astropy/astropy");
        payload.put("version", "4.3");
        payload.put("log_parser", "parse_log_astropy");
        payload.put("eval_type", "pass_and_fail");
        payload.put("base_commit", "d16bfe05a744909de4b27f5875fe0d4ed41ce607");
        payload.put("environment_setup_commit", "298ccb478e6bf092953bca67a3d29dc6c35f6752");
        payload.put("created_at", "2022-03-03T15:14:54Z");
        payload.put("difficulty", "15 min - 1 hour");
        payload.put("hints_text", "");
        String datasetId = TestDatasets.createDatasetFor(jdbcTemplate, payload);
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("agent_config_id", configId);
        body.put("dataset_id", datasetId);
        body.put("instance_id", instanceId);
        ResponseEntity<Map> response = restTemplate.postForEntity("/api/admin/tasks", body, Map.class);
        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.CREATED);
        @SuppressWarnings("unchecked")
        Map<String, Object> data = (Map<String, Object>) response.getBody().get("data");
        return String.valueOf(data.get("task_id"));
    }

    private String insertJudgeTask(String sourceTaskId) {
        String taskId = UUID.randomUUID().toString();
        TestDatasets.ensure(jdbcTemplate);
        jdbcTemplate.update(
                "insert into task (task_id, agent_config_id, source_task_id, executor, payload, status, attempt, dataset_id, instance_id) "
                        + "values (?, null, ?, 'swebench_judge', cast('{\"instance_id\":\"astropy__astropy-12907\"}' as json), 'pending', 0, 'test-ds', 'test-inst')",
                taskId, sourceTaskId);
        return taskId;
    }
}
