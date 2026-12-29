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
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 02 生成提交的补丁门禁：{@code status = ok} 要求 {@code result.model_patch} 是字符串
 * （允许空串），缺失 / null / 数字 / 对象一律 400 且任务与结果表都不动；
 * {@code status = error} 不要求 {@code model_patch}。
 *
 * <p>期望值来自规格字面量：状态码、库里状态与行数。
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Import(TestcontainersConfiguration.class)
class GenerateModelPatchGateIntegrationTest {

    @Autowired
    private TestRestTemplate restTemplate;

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @Test
    @DisplayName("ok 且 model_patch 是字符串（正常补丁与空串）都通过")
    void okWithStringModelPatchPasses() {
        for (String patch : List.of("diff --git a/x b/x", "")) {
            String taskId = claimedTask("worker-patch-ok", "patch__ok-1", "swebench_generate");
            Map<String, Object> result = new LinkedHashMap<>();
            result.put("instance_id", "patch__ok-1");
            result.put("model_patch", patch);

            ResponseEntity<Map> response = complete(taskId, body("worker-patch-ok", "ok", result));

            assertThat(response.getStatusCode()).as("model_patch=%s", patch).isEqualTo(HttpStatus.OK);
            assertThat(statusOf(taskId)).isEqualTo("succeeded");
            assertThat(countResults(taskId)).isEqualTo(1);
        }
    }

    @Test
    @DisplayName("ok 但 model_patch 缺失 / null / 数字 / 对象 / 数组 / 布尔 → 400，任务仍 claimed、无结果行")
    void okWithInvalidModelPatchReturns400() {
        List<String> invalidResultsWritten = List.of(
                "{\"instance_id\":\"patch__bad-1\"}",
                "{\"instance_id\":\"patch__bad-1\",\"model_patch\":null}",
                "{\"instance_id\":\"patch__bad-1\",\"model_patch\":42}",
                "{\"instance_id\":\"patch__bad-1\",\"model_patch\":{\"diff\":\"x\"}}",
                "{\"instance_id\":\"patch__bad-1\",\"model_patch\":[\"x\"]}",
                "{\"instance_id\":\"patch__bad-1\",\"model_patch\":true}");

        for (String rawResult : invalidResultsWritten) {
            String taskId = claimedTask("worker-patch-bad", "patch__bad-1", "swebench_generate");
            Map<String, Object> before = jdbcTemplate.queryForMap(
                    "select status, worker_id, claimed_at, lease_expires_at, updated_at from task where task_id = ?",
                    taskId);

            ResponseEntity<Map> response = completeWithRawResult(taskId, "worker-patch-bad", "ok", rawResult);

            assertThat(response.getStatusCode()).as("result=%s", rawResult).isEqualTo(HttpStatus.BAD_REQUEST);
            assertThat(response.getBody()).containsOnlyKeys("detail");
            assertThat(jdbcTemplate.queryForMap(
                    "select status, worker_id, claimed_at, lease_expires_at, updated_at from task where task_id = ?",
                    taskId)).isEqualTo(before);
            assertThat(countResults(taskId)).isZero();
        }
    }

    @Test
    @DisplayName("error 提交不要求 model_patch：只给 instance_id 也通过并落 failed")
    void errorDoesNotRequireModelPatch() {
        String taskId = claimedTask("worker-patch-err", "patch__err-1", "swebench_generate");

        ResponseEntity<Map> response = complete(taskId,
                body("worker-patch-err", "error", Map.of("instance_id", "patch__err-1")));

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(statusOf(taskId)).isEqualTo("failed");
        assertThat(countResults(taskId)).isEqualTo(1);
    }

    @Test
    @DisplayName("instance_id 的既有校验不变：缺失 / 非字符串 / 空串 / 与载荷不符仍 400")
    void instanceIdRulesUnchanged() {
        for (String rawResult : List.of(
                "{\"model_patch\":\"p\"}",
                "{\"instance_id\":1,\"model_patch\":\"p\"}",
                "{\"instance_id\":\"\",\"model_patch\":\"p\"}",
                "{\"instance_id\":\"other__case-9\",\"model_patch\":\"p\"}")) {
            String taskId = claimedTask("worker-id-rule", "rule__case-1", "swebench_generate");

            ResponseEntity<Map> response = completeWithRawResult(taskId, "worker-id-rule", "ok", rawResult);

            assertThat(response.getStatusCode()).as("result=%s", rawResult).isEqualTo(HttpStatus.BAD_REQUEST);
            assertThat(statusOf(taskId)).isEqualTo("claimed");
            assertThat(countResults(taskId)).isZero();
        }
    }

    @Test
    @DisplayName("已完成任务的同 worker 重复提交仍 200 短路，不因请求体缺 model_patch 变 400")
    void duplicateShortCircuitsBeforeValidator() {
        String taskId = claimedTask("worker-short-patch", "short__patch-1", "swebench_generate");
        assertThat(complete(taskId, body("worker-short-patch", "ok",
                Map.of("instance_id", "short__patch-1", "model_patch", "first")))
                .getStatusCode()).isEqualTo(HttpStatus.OK);

        ResponseEntity<Map> duplicate = complete(taskId, body("worker-short-patch", "ok",
                Map.of("instance_id", "short__patch-1")));

        assertThat(duplicate.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(countResults(taskId)).isEqualTo(1);
    }

    // ---------- helpers ----------

    private ResponseEntity<Map> complete(String taskId, Map<String, Object> body) {
        return restTemplate.postForEntity("/api/tasks/" + taskId + "/complete", body, Map.class);
    }

    /** 直接拼 JSON 文本，才能表达「缺键」与「null 值」这两种 Map 表达不清的形态。 */
    private ResponseEntity<Map> completeWithRawResult(String taskId, String workerId, String status, String rawResult) {
        String body = "{\"worker_id\":\"" + workerId + "\",\"attempt\":1,\"status\":\"" + status
                + "\",\"result\":" + rawResult + "}";
        return restTemplate.postForEntity("/api/tasks/" + taskId + "/complete",
                new org.springframework.http.HttpEntity<>(body, jsonHeaders()), Map.class);
    }

    private static org.springframework.http.HttpHeaders jsonHeaders() {
        org.springframework.http.HttpHeaders headers = new org.springframework.http.HttpHeaders();
        headers.setContentType(org.springframework.http.MediaType.APPLICATION_JSON);
        return headers;
    }

    private static Map<String, Object> body(String workerId, String status, Map<String, Object> result) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("worker_id", workerId);
        body.put("attempt", 1);
        body.put("status", status);
        body.put("result", result);
        return body;
    }

    private String claimedTask(String workerId, String instanceId, String executor) {
        String configId = UUID.randomUUID().toString();
        jdbcTemplate.update(
                "insert into agent_config (agent_config_id, name, description, config) values (?, ?, null, '{}')",
                configId, "补丁门禁-" + configId.substring(0, 8));

        String taskId = UUID.randomUUID().toString();
        TestDatasets.ensure(jdbcTemplate);
        jdbcTemplate.update(
                "insert into task (task_id, agent_config_id, executor, payload, status, attempt, "
                        + "worker_id, claimed_at, lease_expires_at, dataset_id, instance_id, experiment_id, repetition) "
                        + "values (?, ?, ?, ?, 'claimed', 1, ?, now(3), date_add(now(3), interval 60 second), 'test-ds', 'test-inst', '" + TestExperiments.SHARED_EXPERIMENT_ID + "', 1)",
                taskId, configId, executor, TestPayloads.generate(instanceId), workerId);
        return taskId;
    }

    private String statusOf(String taskId) {
        return jdbcTemplate.queryForObject("select status from task where task_id = ?", String.class, taskId);
    }

    private int countResults(String taskId) {
        return jdbcTemplate.queryForObject(
                "select count(*) from task_result where task_id = ?", Integer.class, taskId);
    }
}
