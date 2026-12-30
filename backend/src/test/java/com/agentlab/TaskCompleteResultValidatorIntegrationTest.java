package com.agentlab;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.context.annotation.Import;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 按执行器分派的结果校验只保留业务真正依赖的形状：生成 {@code ok} 要 {@code model_patch}
 * 字符串，判分 {@code ok} 要 {@code resolved} 布尔值。{@code instance_id} 不再要求，也不与
 * 任务载荷比对；校验不过 400 且整个事务回滚，已完成的同 worker 重复提交 200 短路。
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Import(TestcontainersConfiguration.class)
class TaskCompleteResultValidatorIntegrationTest {

    @Autowired
    private TestRestTemplate restTemplate;

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @Test
    @DisplayName("ok 提交只带 model_patch 即可通过：不要求 instance_id")
    void modelPatchAloneIsAccepted() {
        String taskId = claimedTask("worker-min", "min__case-1", "swebench_generate");

        ResponseEntity<Map> response = complete(taskId,
                body("worker-min", "ok", Map.of("model_patch", "patch")));

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(statusOf(taskId)).isEqualTo("succeeded");
        assertThat(countResults(taskId)).isEqualTo(1);
    }

    @Test
    @DisplayName("结果体带任意未知字段或与载荷不一致的 instance_id 都放行")
    void unknownFieldsAndInstanceIdAreIgnored() {
        String taskId = claimedTask("worker-unknown", "unk__case-1", "swebench_generate");
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("instance_id", "other__case-99");
        result.put("model_patch", "patch");
        result.put("steps", "not-a-number");
        result.put("error", 42);
        result.put("whatever", Map.of("nested", List.of(1, 2)));

        ResponseEntity<Map> response = complete(taskId, body("worker-unknown", "ok", result));

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(countResults(taskId)).isEqualTo(1);
    }

    @Test
    @DisplayName("生成 ok 但 model_patch 缺失或非字符串 → 400，且任务与结果表都不动")
    void okWithoutStringModelPatchReturns400() {
        String taskId = claimedTask("worker-val", "val__case-1", "swebench_generate");
        Map<String, Object> before = jdbcTemplate.queryForMap(
                "select status, worker_id, claimed_at, lease_expires_at, updated_at from task where task_id = ?",
                taskId);

        for (String rawResult : List.of(
                "{}",
                "{\"model_patch\":null}",
                "{\"model_patch\":42}",
                "{\"model_patch\":{\"diff\":\"x\"}}",
                "{\"model_patch\":[\"x\"]}",
                "{\"model_patch\":true}")) {
            ResponseEntity<Map> response = completeRaw(taskId, "worker-val", "ok", rawResult);

            assertThat(response.getStatusCode()).as("结果体 %s", rawResult).isEqualTo(HttpStatus.BAD_REQUEST);
            assertThat(response.getBody()).containsOnlyKeys("detail");
            assertThat(String.valueOf(response.getBody().get("detail"))).isNotBlank();
        }

        assertThat(jdbcTemplate.queryForMap(
                "select status, worker_id, claimed_at, lease_expires_at, updated_at from task where task_id = ?",
                taskId)).isEqualTo(before);
        assertThat(countResults(taskId)).isZero();
    }

    @Test
    @DisplayName("status = error 的提交不要求 model_patch，落 failed 并入库")
    void errorStatusDoesNotRequireModelPatch() {
        String taskId = claimedTask("worker-err", "err__case-1", "swebench_generate");

        ResponseEntity<Map> response = complete(taskId, body("worker-err", "error", Map.of("error", "boom")));

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(statusOf(taskId)).isEqualTo("failed");
        assertThat(countResults(taskId)).isEqualTo(1);
    }

    @Test
    @DisplayName("已完成任务的同 worker 重复提交短路在子类校验之前：结果体不合规仍 200 且不改库")
    void duplicateShortCircuitsBeforeResultValidator() {
        String taskId = claimedTask("worker-short", "short__case-1", "swebench_generate");
        assertThat(complete(taskId, body("worker-short", "ok", Map.of("model_patch", "first")))
                .getStatusCode()).isEqualTo(HttpStatus.OK);
        Map<String, Object> resultBefore = jdbcTemplate.queryForMap(
                "select * from task_result where task_id = ?", taskId);

        ResponseEntity<Map> response = complete(taskId, body("worker-short", "ok", Map.of()));

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(response.getBody()).containsOnlyKeys("accepted", "judge_task_id");
        assertThat(jdbcTemplate.queryForMap("select * from task_result where task_id = ?", taskId))
                .isEqualTo(resultBefore);
        assertThat(countResults(taskId)).isEqualTo(1);
    }

    // ---------- helpers ----------

    private ResponseEntity<Map> complete(String taskId, Map<String, Object> body) {
        return restTemplate.postForEntity("/api/tasks/" + taskId + "/complete", body, Map.class);
    }

    private ResponseEntity<Map> completeRaw(String taskId, String workerId, String status, String rawResult) {
        String body = "{\"worker_id\":\"" + workerId + "\",\"attempt\":1,\"status\":\"" + status
                + "\",\"result\":" + rawResult + "}";
        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);
        return restTemplate.postForEntity("/api/tasks/" + taskId + "/complete",
                new HttpEntity<>(body, headers), Map.class);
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
        return TestTasks.builder(jdbcTemplate)
                .status("claimed")
                .executor(executor)
                .worker(workerId)
                .samplePayload(instanceId)
                .insert();
    }

    private String statusOf(String taskId) {
        return jdbcTemplate.queryForObject("select status from task where task_id = ?", String.class, taskId);
    }

    private int countResults(String taskId) {
        return jdbcTemplate.queryForObject(
                "select count(*) from task_result where task_id = ?", Integer.class, taskId);
    }
}
