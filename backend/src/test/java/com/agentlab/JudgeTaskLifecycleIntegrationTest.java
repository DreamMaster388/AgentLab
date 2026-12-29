package com.agentlab;

import org.junit.jupiter.api.BeforeEach;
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
 * 04 判分任务可被领取与提交：只有声明判分执行器的 worker 领得到；信封里配置编号为
 * {@code null}、不含来源编号、载荷含 {@code model_patch}；判分结果校验
 * （{@code instance_id} 恒校验，{@code ok} 还要求 {@code resolved} 是布尔值）。
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Import(TestcontainersConfiguration.class)
class JudgeTaskLifecycleIntegrationTest {

    @Autowired
    private TestRestTemplate restTemplate;

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @BeforeEach
    void drainClaimableTasks() {
        jdbcTemplate.update("delete from task_result where task_id in "
                + "(select task_id from (select task_id from task where source_task_id is not null) t)");
        jdbcTemplate.update("delete from task where source_task_id is not null");
        jdbcTemplate.update("delete from task where status in ('pending', 'expired')");
    }

    @Test
    @DisplayName("只有声明判分执行器的 worker 能领到判分任务，声明生成执行器的领不到")
    void onlyJudgeWorkerClaimsJudgeTask() {
        String generateId = completedGenerateTaskWithJudge("life__claim-1");
        String judgeId = judgeIdOf(generateId);

        ResponseEntity<Map> generateOnly = restTemplate.postForEntity("/api/tasks/claim",
                capability("worker-generate-only", "swebench_generate", 0), Map.class);
        assertThat(generateOnly.getStatusCode()).isEqualTo(HttpStatus.NO_CONTENT);

        ResponseEntity<Map> judgeWorker = restTemplate.postForEntity("/api/tasks/claim",
                capability("worker-judge", "swebench_judge", 0), Map.class);
        assertThat(judgeWorker.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(judgeWorker.getBody().get("task_id")).isEqualTo(judgeId);
        assertThat(judgeWorker.getBody().get("executor")).isEqualTo("swebench_judge");
    }

    @Test
    @DisplayName("判分信封：agent_config_id 为 null 且键仍在、无 source_task_id、载荷含 model_patch")
    void judgeEnvelopeShape() {
        String generateId = completedGenerateTaskWithJudge("life__envelope-1");
        String judgeId = judgeIdOf(generateId);

        ResponseEntity<Map> response = restTemplate.postForEntity("/api/tasks/claim",
                capability("worker-judge-env", "swebench_judge", 0), Map.class);

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
        Map<String, Object> envelope = response.getBody();
        assertThat(envelope.get("task_id")).isEqualTo(judgeId);
        assertThat(envelope).containsOnlyKeys(
                "task_id", "agent_config_id", "executor", "payload", "attempt", "lease_seconds");
        assertThat(envelope).containsKey("agent_config_id");
        assertThat(envelope.get("agent_config_id")).isNull();
        assertThat(envelope).doesNotContainKey("source_task_id");
        @SuppressWarnings("unchecked")
        Map<String, Object> payload = (Map<String, Object>) envelope.get("payload");
        assertThat(payload.get("model_patch")).isEqualTo("diff --git a/x b/x\n+fix\n");
        assertThat(payload.get("instance_id")).isEqualTo("life__envelope-1");
        assertThat(envelope.get("attempt")).isEqualTo(1);
    }

    @Test
    @DisplayName("判分 ok 提交（instance_id 一致 + resolved 为布尔）落 succeeded 并入库")
    void judgeOkSubmissionStoresResult() {
        String judgeId = judgedTask("life__ok-1", "worker-judge-ok");

        Map<String, Object> result = new LinkedHashMap<>();
        result.put("instance_id", "life__ok-1");
        result.put("resolved", true);
        ResponseEntity<Map> response = complete(judgeId, body("worker-judge-ok", "ok", result));

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(response.getBody().get("judge_task_id")).isNull();
        assertThat(statusOf(judgeId)).isEqualTo("succeeded");
        assertThat(countResults(judgeId)).isEqualTo(1);
    }

    @Test
    @DisplayName("判分 ok 但 resolved 缺失 / null / 非布尔 → 400，任务与结果表都不动")
    void judgeOkWithoutBooleanResolvedReturns400() {
        for (String rawResult : List.of(
                "{\"instance_id\":\"life__bad-1\"}",
                "{\"instance_id\":\"life__bad-1\",\"resolved\":null}",
                "{\"instance_id\":\"life__bad-1\",\"resolved\":\"true\"}",
                "{\"instance_id\":\"life__bad-1\",\"resolved\":1}")) {
            String judgeId = judgedTask("life__bad-1", "worker-judge-bad");

            ResponseEntity<Map> response = completeWithRawResult(judgeId, "worker-judge-bad", "ok", rawResult);

            assertThat(response.getStatusCode()).as("result=%s", rawResult).isEqualTo(HttpStatus.BAD_REQUEST);
            assertThat(response.getBody()).containsOnlyKeys("detail");
            assertThat(statusOf(judgeId)).isEqualTo("claimed");
            assertThat(countResults(judgeId)).isZero();
        }
    }

    @Test
    @DisplayName("判分 error 提交不要求 resolved，只校验 instance_id：落 failed 并入库")
    void judgeErrorSubmissionNeedsOnlyInstanceId() {
        String judgeId = judgedTask("life__err-1", "worker-judge-err");

        ResponseEntity<Map> response = complete(judgeId,
                body("worker-judge-err", "error", Map.of("instance_id", "life__err-1", "error", "harness failed")));

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(statusOf(judgeId)).isEqualTo("failed");
        assertThat(countResults(judgeId)).isEqualTo(1);
    }

    @Test
    @DisplayName("判分结果（ok 与 error）缺 instance_id / 非字符串 / 空串 / 与载荷不一致 → 400")
    void judgeResultInstanceIdIsAlwaysChecked() {
        for (String status : List.of("ok", "error")) {
            for (String rawResult : List.of(
                    "{\"resolved\":true}",
                    "{\"instance_id\":9,\"resolved\":true}",
                    "{\"instance_id\":\"\",\"resolved\":true}",
                    "{\"instance_id\":\"other__case-9\",\"resolved\":true}")) {
                String judgeId = judgedTask("life__rule-1", "worker-judge-rule");

                ResponseEntity<Map> response = completeWithRawResult(judgeId, "worker-judge-rule", status, rawResult);

                assertThat(response.getStatusCode()).as("status=%s result=%s", status, rawResult)
                        .isEqualTo(HttpStatus.BAD_REQUEST);
                assertThat(statusOf(judgeId)).isEqualTo("claimed");
                assertThat(countResults(judgeId)).isZero();
            }
        }
    }

    @Test
    @DisplayName("判分结果可从管理端结果查询读到，且不回写生成任务或配置")
    void judgeResultIsQueryableAndDoesNotTouchGenerateTask() {
        String generateId = completedGenerateTaskWithJudge("life__view-1");
        String judgeId = judgeIdOf(generateId);
        jdbcTemplate.update(
                "update task set status = 'claimed', attempt = 1, worker_id = 'worker-judge-view', "
                        + "claimed_at = now(3), lease_expires_at = date_add(now(3), interval 60 second) "
                        + "where task_id = ?", judgeId);
        Map<String, Object> generateBefore = jdbcTemplate.queryForMap(
                "select * from task where task_id = ?", generateId);

        complete(judgeId, body("worker-judge-view", "ok",
                Map.of("instance_id", "life__view-1", "resolved", false)));

        ResponseEntity<Map> result = restTemplate.getForEntity(
                "/api/admin/tasks/" + judgeId + "/result", Map.class);
        assertThat(result.getStatusCode()).isEqualTo(HttpStatus.OK);
        @SuppressWarnings("unchecked")
        Map<String, Object> data = (Map<String, Object>) result.getBody().get("data");
        assertThat(data).containsOnlyKeys("task_id", "result", "completed_at");
        assertThat(data.get("task_id")).isEqualTo(judgeId);
        assertThat(jdbcTemplate.queryForMap("select * from task where task_id = ?", generateId))
                .as("生成任务行不被判分结果回写").isEqualTo(generateBefore);
    }

    // ---------- helpers ----------

    private static final String MODEL_PATCH = "diff --git a/x b/x\n+fix\n";

    private static String generatePayload(String instanceId) {
        return "{\"instance_id\":\"" + instanceId + "\","
                + "\"image\":\"swebench/example:latest\","
                + "\"problem_statement\":\"issue text\","
                + "\"eval_script\":\"source /opt/miniconda3/bin/activate\","
                + "\"test_patch\":\"\","
                + "\"FAIL_TO_PASS\":[\"tests/test_x.py::test_ok\"],"
                + "\"PASS_TO_PASS\":[\"tests/test_x.py::test_keep\"],"
                + "\"repo\":\"astropy/astropy\","
                + "\"version\":\"4.3\","
                + "\"log_parser\":\"parse_log_astropy\","
                + "\"eval_type\":\"pass_and_fail\","
                + "\"base_commit\":\"d16bfe05a744909de4b27f5875fe0d4ed41ce607\","
                + "\"environment_setup_commit\":\"298ccb478e6bf092953bca67a3d29dc6c35f6752\","
                + "\"created_at\":\"2022-03-03T15:14:54Z\","
                + "\"difficulty\":\"15 min - 1 hour\","
                + "\"hints_text\":\"\"}";
    }

    /** 造一条已完成的生成任务并顺手建出它的判分任务（pending），返回生成任务编号。 */
    private String completedGenerateTaskWithJudge(String instanceId) {
        String configId = UUID.randomUUID().toString();
        jdbcTemplate.update(
                "insert into agent_config (agent_config_id, name, description, config) values (?, ?, null, '{}')",
                configId, "判分生命周期-" + configId.substring(0, 8));
        String generateId = UUID.randomUUID().toString();
        String payload = generatePayload(instanceId);
        TestDatasets.ensure(jdbcTemplate);
        jdbcTemplate.update(
                "insert into task (task_id, agent_config_id, executor, payload, status, attempt, "
                        + "worker_id, claimed_at, lease_expires_at, dataset_id, instance_id, experiment_id, repetition) "
                        + "values (?, ?, 'swebench_generate', cast(? as json), 'succeeded', 1, "
                        + "'worker-gen', now(3), date_add(now(3), interval 60 second), 'test-ds', 'test-inst', '" + TestExperiments.SHARED_EXPERIMENT_ID + "', 1)",
                generateId, configId, payload);
        String judgePayload = payload.substring(0, payload.length() - 1)
                + ",\"model_patch\":\"" + MODEL_PATCH.replace("\\", "\\\\").replace("\n", "\\n") + "\"}";
        TestDatasets.ensure(jdbcTemplate);
        jdbcTemplate.update(
                "insert into task (task_id, agent_config_id, source_task_id, executor, payload, status, attempt, dataset_id, instance_id, experiment_id, repetition) "
                        + "values (?, null, ?, 'swebench_judge', cast(? as json), 'pending', 0, 'test-ds', 'test-inst', '" + TestExperiments.SHARED_EXPERIMENT_ID + "', 1)",
                UUID.randomUUID().toString(), generateId, judgePayload);
        return generateId;
    }

    /** 造一条已领的判分任务（租约 60 秒），返回判分任务编号。 */
    private String judgedTask(String instanceId, String workerId) {
        String generateId = completedGenerateTaskWithJudge(instanceId);
        String judgeId = judgeIdOf(generateId);
        jdbcTemplate.update(
                "update task set status = 'claimed', attempt = 1, worker_id = ?, claimed_at = now(3), "
                        + "lease_expires_at = date_add(now(3), interval 60 second) where task_id = ?",
                workerId, judgeId);
        return judgeId;
    }

    private String judgeIdOf(String generateTaskId) {
        return jdbcTemplate.queryForObject(
                "select task_id from task where source_task_id = ?", String.class, generateTaskId);
    }

    private static Map<String, Object> capability(String workerId, String executor, int waitSeconds) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("worker_id", workerId);
        body.put("executors", List.of(executor));
        body.put("wait_seconds", waitSeconds);
        return body;
    }

    private ResponseEntity<Map> complete(String taskId, Map<String, Object> body) {
        return restTemplate.postForEntity("/api/tasks/" + taskId + "/complete", body, Map.class);
    }

    private ResponseEntity<Map> completeWithRawResult(String taskId, String workerId, String status, String rawResult) {
        String body = "{\"worker_id\":\"" + workerId + "\",\"attempt\":1,\"status\":\"" + status
                + "\",\"result\":" + rawResult + "}";
        org.springframework.http.HttpHeaders headers = new org.springframework.http.HttpHeaders();
        headers.setContentType(org.springframework.http.MediaType.APPLICATION_JSON);
        return restTemplate.postForEntity("/api/tasks/" + taskId + "/complete",
                new org.springframework.http.HttpEntity<>(body, headers), Map.class);
    }

    private static Map<String, Object> body(String workerId, String status, Map<String, Object> result) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("worker_id", workerId);
        body.put("attempt", 1);
        body.put("status", status);
        body.put("result", result);
        return body;
    }

    private String statusOf(String taskId) {
        return jdbcTemplate.queryForObject("select status from task where task_id = ?", String.class, taskId);
    }

    private int countResults(String taskId) {
        return jdbcTemplate.queryForObject(
                "select count(*) from task_result where task_id = ?", Integer.class, taskId);
    }
}
