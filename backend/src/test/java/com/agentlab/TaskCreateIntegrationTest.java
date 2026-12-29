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

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 04 任务只能由实验展开产生：原管理端建任务接口已下线（不再返回 201、也不落新行），
 * 任务管理端视图多出「所属实验」与「重复轮次」两列。
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Import(TestcontainersConfiguration.class)
class TaskCreateIntegrationTest {

    @Autowired
    private TestRestTemplate restTemplate;

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @Test
    @DisplayName("原管理端建任务接口已下线：调用不再返回 201，也不落新行")
    void legacyCreateEndpointIsGone() {
        String configId = createConfig("旧入口已下线");
        String datasetId = "ct-" + Long.toHexString(System.nanoTime());
        String instanceId = "ct__legacy-endpoint-1";
        createInstance(datasetId, instanceId, examplePayload(instanceId));

        Map<String, Object> body = new LinkedHashMap<>();
        body.put("agent_config_id", configId);
        body.put("dataset_id", datasetId);
        body.put("instance_id", instanceId);
        ResponseEntity<Map> response =
                restTemplate.postForEntity("/api/admin/tasks", body, Map.class);

        assertThat(response.getStatusCode()).isIn(HttpStatus.METHOD_NOT_ALLOWED, HttpStatus.NOT_FOUND);
        assertThat(response.getBody()).containsEntry("code", response.getStatusCode().value());
        assertThat(jdbcTemplate.queryForObject(
                "select count(*) from task where agent_config_id = ?", Integer.class, configId)).isZero();
    }

    @Test
    @DisplayName("实验展开出的任务：列表与详情都带所属实验与重复轮次")
    void taskViewsCarryExperimentAndRepetition() {
        String configId = createConfig("实验字段");
        String datasetId = "ct-" + Long.toHexString(System.nanoTime());
        createInstance(datasetId, "ct__exp-1", examplePayload("ct__exp-1"));

        String experimentId = TestExperiments.createExperiment(restTemplate, configId, datasetId, 1, 1);
        String taskId = TestExperiments.onlyTaskOf(jdbcTemplate, experimentId);

        Map<String, Object> detail = dataOfOk(getTask(taskId));
        assertThat(detail).containsOnlyKeys(
                "task_id", "agent_config_id", "source_task_id", "dataset_id", "instance_id",
                "experiment_id", "repetition", "executor", "payload", "status", "attempt",
                "created_at", "updated_at");
        assertThat(detail.get("experiment_id")).isEqualTo(experimentId);
        assertThat(detail.get("repetition")).isEqualTo(1);
        assertThat(detail.get("attempt")).as("新建任务 attempt 为 0").isEqualTo(0);
        assertThat(detail.get("dataset_id")).isEqualTo(datasetId);
        assertThat(detail.get("status")).isEqualTo("pending");
        assertThat(detail.get("executor")).isEqualTo("swebench_generate");

        Map<String, Object> item = findItem(taskId);
        assertThat(item).containsOnlyKeys(
                "task_id", "agent_config_id", "source_task_id", "dataset_id", "instance_id",
                "experiment_id", "repetition", "executor", "status", "attempt",
                "created_at", "updated_at");
        assertThat(item.get("experiment_id")).isEqualTo(experimentId);
        assertThat(item.get("repetition")).isEqualTo(1);
    }

    @Test
    @DisplayName("重复轮次与尝试编号是两列：领取后 attempt 变化而 repetition 不变")
    void repetitionIsIndependentOfAttempt() {
        String configId = createConfig("轮次与尝试");
        String datasetId = "ct-" + Long.toHexString(System.nanoTime());
        createInstance(datasetId, "ct__rep-attempt-1", examplePayload("ct__rep-attempt-1"));

        String experimentId = TestExperiments.createExperiment(restTemplate, configId, datasetId, 1, 2);
        List<String> taskIds = TestExperiments.taskIdsOf(jdbcTemplate, experimentId);
        assertThat(taskIds).hasSize(2);

        String taskId = taskIds.get(0);
        jdbcTemplate.update(
                "update task set status = 'claimed', attempt = 1, worker_id = 'w', claimed_at = now(3), "
                        + "lease_expires_at = date_add(now(3), interval 60 second) where task_id = ?", taskId);

        Map<String, Object> detail = dataOfOk(getTask(taskId));
        assertThat(detail.get("attempt")).isEqualTo(1);
        assertThat(detail.get("repetition")).as("轮次不随领取变化").isEqualTo(1);
    }

    // ---------- helpers ----------

    private void createInstance(String datasetId, String instanceId, Map<String, Object> data) {
        TestDatasets.ensure(jdbcTemplate);
        jdbcTemplate.update("insert into dataset (id, name, revision, instance_count) values (?, ?, ?, ?)",
                datasetId, "数据集 " + datasetId, "rev-test", 1);
        jdbcTemplate.update(
                "insert into dataset_instance (id, dataset_id, instance_id, data) values (?, ?, ?, cast(? as json))",
                datasetId + ":" + instanceId, datasetId, instanceId, jsonOf(data));
    }

    private ResponseEntity<Map> getTask(String taskId) {
        return restTemplate.getForEntity("/api/admin/tasks/" + taskId, Map.class);
    }

    private String createConfig(String name) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("name", name);
        body.put("config", Map.of("tools", "Read"));
        ResponseEntity<Map> response = restTemplate.postForEntity("/api/admin/agent-configs", body, Map.class);
        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.CREATED);
        return String.valueOf(((Map<String, Object>) response.getBody().get("data")).get("agent_config_id"));
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> findItem(String taskId) {
        Map<String, Object> page = dataOfOk(
                restTemplate.getForEntity("/api/admin/tasks?page=1&size=100", Map.class));
        for (Object raw : (List<?>) page.get("items")) {
            Map<String, Object> item = (Map<String, Object>) raw;
            if (taskId.equals(item.get("task_id"))) {
                return item;
            }
        }
        throw new AssertionError("任务列表中找不到任务 " + taskId);
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> dataOfOk(ResponseEntity<Map> response) {
        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
        Map<String, Object> body = response.getBody();
        assertThat(body).containsEntry("code", 0);
        return (Map<String, Object>) body.get("data");
    }

    private static Map<String, Object> examplePayload(String instanceId) {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("instance_id", instanceId);
        payload.put("image", "swebench/sweb.eval.x86_64.astropy_1776_" + instanceId + ":latest");
        payload.put("problem_statement", "问题描述");
        payload.put("eval_script", "#!/bin/bash\nset -uxo pipefail\n");
        payload.put("test_patch", "");
        payload.put("FAIL_TO_PASS", List.of("astropy/modeling/tests/test_separable.py::test_separable"));
        payload.put("PASS_TO_PASS", List.of("astropy/modeling/tests/test_separable.py::test_coord_matrix"));
        payload.put("repo", "astropy/astropy");
        payload.put("version", "4.3");
        payload.put("log_parser", "parse_log_astropy");
        payload.put("eval_type", "pass_and_fail");
        payload.put("base_commit", "d16bfe05a744909de4b27f5875fe0d4ed41ce607");
        payload.put("environment_setup_commit", "298ccb478e6bf092953bca67a3d29dc6c35f6752");
        payload.put("created_at", "2022-03-03T15:14:54Z");
        payload.put("difficulty", "15 min - 1 hour");
        payload.put("hints_text", "");
        return payload;
    }

    private static String jsonOf(Map<String, Object> data) {
        try {
            return new com.fasterxml.jackson.databind.ObjectMapper().writeValueAsString(data);
        } catch (Exception ex) {
            throw new IllegalStateException(ex);
        }
    }
}
