package com.agentlab;

import com.fasterxml.jackson.databind.ObjectMapper;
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
 * 03 生成成功后自动入队判分任务：同一事务内落终态、插结果、建判分任务；
 * complete 响应恒带 {@code judge_task_id}（无则 null，幂等回读同一个）；
 * 触发范围按规格的「生成提交情况」表逐行验证。
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Import(TestcontainersConfiguration.class)
class JudgeTaskAutoEnqueueIntegrationTest {

    private static final ObjectMapper JSON = new ObjectMapper();

    @Autowired
    private TestRestTemplate restTemplate;

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @Test
    @DisplayName("ok 提交后建出判分任务：pending、attempt 0、无归属、配置为空、溯源到生成任务、载荷九字段")
    void okSubmissionCreatesJudgeTask() {
        String taskId = claimedGenerateTask("worker-gen", "gen__case-1");
        Map<String, Object> result = generateResult("gen__case-1", "diff --git a/x b/x\n+fix\n");

        ResponseEntity<Map> response = complete(taskId, body("worker-gen", "ok", result));

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(response.getBody()).containsOnlyKeys("accepted", "judge_task_id");
        assertThat(response.getBody().get("accepted")).isEqualTo(true);
        String judgeTaskId = String.valueOf(response.getBody().get("judge_task_id"));
        assertThat(judgeTaskId).isNotBlank().isNotEqualTo("null");

        Map<String, Map<String, Object>> judgeRows = judgeRowsOf(taskId);
        assertThat(judgeRows).containsOnlyKeys(judgeTaskId);
        Map<String, Object> judgeRow = jdbcTemplate.queryForMap(
                "select executor, status, attempt, worker_id, claimed_at, lease_expires_at, "
                        + "agent_config_id, source_task_id, payload from task where task_id = ?", judgeTaskId);
        assertThat(judgeRow.get("executor")).isEqualTo("swebench_judge");
        assertThat(judgeRow.get("status")).isEqualTo("pending");
        assertThat(judgeRow.get("attempt")).isEqualTo(0);
        assertThat(judgeRow.get("worker_id")).isNull();
        assertThat(judgeRow.get("claimed_at")).isNull();
        assertThat(judgeRow.get("lease_expires_at")).isNull();
        assertThat(judgeRow.get("agent_config_id")).isNull();
        assertThat(judgeRow.get("source_task_id")).isEqualTo(taskId);

        Map<String, Object> judgePayload = parseMap(String.valueOf(judgeRow.get("payload")));
        assertThat(judgePayload).containsOnlyKeys(
                "instance_id", "image", "problem_statement", "eval_script",
                "test_patch", "FAIL_TO_PASS", "PASS_TO_PASS",
                "repo", "version", "log_parser", "eval_type",
                "base_commit", "environment_setup_commit", "created_at", "difficulty", "hints_text",
                "model_patch");
        assertThat(judgePayload.get("model_patch")).isEqualTo("diff --git a/x b/x\n+fix\n");
        Map<String, Object> generatePayload = payloadOf(taskId);
        for (String key : List.of("instance_id", "image", "problem_statement", "eval_script",
                "test_patch", "FAIL_TO_PASS", "PASS_TO_PASS",
                "repo", "version", "log_parser", "eval_type",
                "base_commit", "environment_setup_commit", "created_at", "difficulty", "hints_text")) {
            assertThat(judgePayload.get(key)).as("载荷字段 %s 与生成载荷一致", key)
                    .isEqualTo(generatePayload.get(key));
        }
        assertThat(statusOf(taskId)).isEqualTo("succeeded");
    }

    @Test
    @DisplayName("空字符串补丁同样建出判分任务，载荷里的 model_patch 是空串")
    void emptyPatchAlsoCreatesJudgeTask() {
        String taskId = claimedGenerateTask("worker-gen-empty", "gen__empty-1");

        ResponseEntity<Map> response = complete(taskId,
                body("worker-gen-empty", "ok", generateResult("gen__empty-1", "")));

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
        String judgeTaskId = judgeTaskIdOf(response);
        assertThat(judgeTaskId).isNotNull();
        assertThat(payloadOf(judgeTaskId).get("model_patch")).isEqualTo("");
    }

    @Test
    @DisplayName("model_patch 缺失或类型错误：400，任务状态不变、无结果行、无判分任务")
    void invalidModelPatchCreatesNothing() {
        for (String rawResult : List.of(
                "{\"instance_id\":\"gen__bad-1\"}",
                "{\"instance_id\":\"gen__bad-1\",\"model_patch\":7}")) {
            String taskId = claimedGenerateTask("worker-gen-bad", "gen__bad-1");

            ResponseEntity<Map> response = completeWithRawResult(taskId, "worker-gen-bad", "ok", rawResult);

            assertThat(response.getStatusCode()).as("result=%s", rawResult).isEqualTo(HttpStatus.BAD_REQUEST);
            assertThat(statusOf(taskId)).isEqualTo("claimed");
            assertThat(countResults(taskId)).isZero();
            assertThat(judgeRowsOf(taskId)).isEmpty();
        }
    }

    @Test
    @DisplayName("判分任务建不出来（引用的数据集实例样本不全导致判分载荷校验不过）时整次提交回滚：终态与结果行都不留下")
    void judgeCreationFailureRollsBackWholeSubmission() {
        // 绕过创建接口直接写一条坏样本的数据集实例（创建任务时就会被载荷校验器拒掉）
        String datasetId = "bad-" + UUID.randomUUID();
        TestDatasets.insertInstance(jdbcTemplate, datasetId, "gen__rollback-1",
                "{\"instance_id\":\"gen__rollback-1\"}");
        String configId = UUID.randomUUID().toString();
        jdbcTemplate.update(
                "insert into agent_config (agent_config_id, name, description, config) values (?, ?, null, '{}')",
                configId, "回滚-" + configId.substring(0, 8));
        String taskId = UUID.randomUUID().toString();
        jdbcTemplate.update(
                "insert into task (task_id, agent_config_id, executor, payload, status, attempt, "
                        + "worker_id, claimed_at, lease_expires_at, dataset_id, instance_id, experiment_id, repetition) "
                        + "values (?, ?, 'swebench_generate', cast(? as json), 'claimed', 1, ?, now(3), "
                        + "date_add(now(3), interval 60 second), ?, ?, '" + TestExperiments.SHARED_EXPERIMENT_ID + "', 1)",
                taskId, configId, TestPayloads.generate("gen__rollback-1"), "worker-gen-rollback",
                datasetId, "gen__rollback-1");

        ResponseEntity<Map> response = complete(taskId,
                body("worker-gen-rollback", "ok", generateResult("gen__rollback-1", "patch")));

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(statusOf(taskId)).as("终态不得落下").isEqualTo("claimed");
        assertThat(countResults(taskId)).as("结果行不得落下").isZero();
        assertThat(judgeRowsOf(taskId)).isEmpty();
    }

    @Test
    @DisplayName("error 提交成功但不建判分任务，响应 judge_task_id 为 null")
    void errorSubmissionCreatesNoJudgeTask() {
        String taskId = claimedGenerateTask("worker-gen-err", "gen__err-1");
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("instance_id", "gen__err-1");
        result.put("error", "RuntimeError: image unavailable");

        ResponseEntity<Map> response = complete(taskId, body("worker-gen-err", "error", result));

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(response.getBody()).containsOnlyKeys("accepted", "judge_task_id");
        assertThat(response.getBody().get("judge_task_id")).isNull();
        assertThat(statusOf(taskId)).isEqualTo("failed");
        assertThat(judgeRowsOf(taskId)).isEmpty();
    }

    @Test
    @DisplayName("租约过期、旧 attempt、attempt 大于当前、非本人提交都不建判分任务")
    void rejectedSubmissionsCreateNoJudgeTask() {
        // 租约过期
        String expired = claimedGenerateTask("worker-gen-exp", "gen__exp-1");
        jdbcTemplate.update("update task set lease_expires_at = date_sub(now(3), interval 10 second) where task_id = ?",
                expired);
        assertThat(complete(expired, body("worker-gen-exp", "ok", generateResult("gen__exp-1", "p")))
                .getStatusCode()).isEqualTo(HttpStatus.GONE);
        assertThat(judgeRowsOf(expired)).isEmpty();

        // 旧 attempt
        String stale = claimedGenerateTask("worker-gen-stale", "gen__stale-1");
        jdbcTemplate.update("update task set attempt = 2 where task_id = ?", stale);
        assertThat(complete(stale, body("worker-gen-stale", "ok", generateResult("gen__stale-1", "p")))
                .getStatusCode()).isEqualTo(HttpStatus.GONE);
        assertThat(judgeRowsOf(stale)).isEmpty();

        // attempt 大于当前
        String future = claimedGenerateTask("worker-gen-future", "gen__future-1");
        Map<String, Object> futureBody = body("worker-gen-future", "ok", generateResult("gen__future-1", "p"));
        futureBody.put("attempt", 2);
        assertThat(complete(future, futureBody).getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
        assertThat(judgeRowsOf(future)).isEmpty();

        // 非本人
        String other = claimedGenerateTask("worker-gen-other", "gen__other-1");
        assertThat(complete(other, body("worker-intruder", "ok", generateResult("gen__other-1", "p")))
                .getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
        assertThat(judgeRowsOf(other)).isEmpty();
    }

    @Test
    @DisplayName("重复提交返回同一个 judge_task_id：不新建第二个判分任务，也不覆盖既有结果")
    void duplicateSubmissionReturnsSameJudgeTaskId() {
        String taskId = claimedGenerateTask("worker-gen-dup", "gen__dup-1");
        ResponseEntity<Map> first = complete(taskId,
                body("worker-gen-dup", "ok", generateResult("gen__dup-1", "first patch")));
        String firstJudgeId = judgeTaskIdOf(first);
        Map<String, Object> resultBefore = jdbcTemplate.queryForMap(
                "select * from task_result where task_id = ?", taskId);

        ResponseEntity<Map> duplicate = complete(taskId,
                body("worker-gen-dup", "ok", generateResult("gen__dup-1", "second patch")));

        assertThat(duplicate.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(judgeTaskIdOf(duplicate)).isEqualTo(firstJudgeId);
        assertThat(judgeRowsOf(taskId)).containsOnlyKeys(firstJudgeId);
        assertThat(payloadOf(firstJudgeId).get("model_patch"))
                .as("判分任务载荷仍是首次那份补丁").isEqualTo("first patch");
        assertThat(jdbcTemplate.queryForMap("select * from task_result where task_id = ?", taskId))
                .isEqualTo(resultBefore);
    }

    @Test
    @DisplayName("判分载荷按任务行的 (dataset_id, instance_id) 回读数据集实例解析，而不是复拷生成任务载荷快照")
    void judgePayloadComesFromDatasetInstanceReread() {
        String instanceId = "gen__reread-1";
        String generatorPayload = TestPayloads.generate(instanceId);
        String taskId = claimedGenerateTask("worker-gen-reread", instanceId);
        String datasetId = jdbcTemplate.queryForObject(
                "select dataset_id from task where task_id = ?", String.class, taskId);

        // 任务落库后把数据集实例的样本换掉：判分入队若复拷生成任务载荷，就会看到旧样本
        String replaced = generatorPayload.replace("issue text", "new instance text");
        jdbcTemplate.update("update dataset_instance set data = cast(? as json) where id = ?",
                replaced, datasetId + ":" + instanceId);

        ResponseEntity<Map> response = complete(taskId,
                body("worker-gen-reread", "ok", generateResult(instanceId, "p")));

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
        String judgeTaskId = judgeTaskIdOf(response);
        Map<String, Object> judgePayload = payloadOf(judgeTaskId);
        assertThat(judgePayload.get("problem_statement")).isEqualTo("new instance text");
        assertThat(judgePayload.get("model_patch")).isEqualTo("p");
    }

    // ---------- helpers ----------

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

    private static Map<String, Object> generateResult(String instanceId, String modelPatch) {
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("instance_id", instanceId);
        result.put("model_patch", modelPatch);
        result.put("steps", 30);
        return result;
    }

    /** 造一条已领的生成任务（十六字段载荷、真实配置引用、租约 60 秒）与它引用的数据集实例。 */
    private String claimedGenerateTask(String workerId, String instanceId) {
        return claimedGenerateTaskWithPayload(workerId, instanceId, TestPayloads.generate(instanceId));
    }

    /** 同上，但载荷由用例指定（用于构造坏实例样本）。 */
    private String claimedGenerateTaskWithPayload(String workerId, String instanceId, String payloadJson) {
        String configId = UUID.randomUUID().toString();
        jdbcTemplate.update(
                "insert into agent_config (agent_config_id, name, description, config) values (?, ?, null, '{}')",
                configId, "判分入队-" + configId.substring(0, 8));
        String taskId = UUID.randomUUID().toString();
        String datasetId = TestDatasets.createDatasetFor(jdbcTemplate, parseMap(payloadJson));
        jdbcTemplate.update(
                "insert into task (task_id, agent_config_id, executor, payload, status, attempt, "
                        + "worker_id, claimed_at, lease_expires_at, dataset_id, instance_id, experiment_id, repetition) "
                        + "values (?, ?, 'swebench_generate', cast(? as json), 'claimed', 1, ?, now(3), "
                        + "date_add(now(3), interval 60 second), ?, ?, '" + TestExperiments.SHARED_EXPERIMENT_ID + "', 1)",
                taskId, configId, payloadJson, workerId, datasetId, instanceId);
        return taskId;
    }

    private String judgeTaskIdOf(ResponseEntity<Map> response) {
        Object value = response.getBody().get("judge_task_id");
        return value == null ? null : String.valueOf(value);
    }

    private Map<String, Map<String, Object>> judgeRowsOf(String sourceTaskId) {
        Map<String, Map<String, Object>> rows = new LinkedHashMap<>();
        for (Map<String, Object> row : jdbcTemplate.queryForList(
                "select task_id, executor, status, source_task_id from task where source_task_id = ?", sourceTaskId)) {
            rows.put(String.valueOf(row.get("task_id")), row);
        }
        return rows;
    }

    private Map<String, Object> payloadOf(String taskId) {
        return parseMap(jdbcTemplate.queryForObject(
                "select payload from task where task_id = ?", String.class, taskId));
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> parseMap(String json) {
        try {
            return JSON.readValue(json, Map.class);
        } catch (Exception ex) {
            throw new IllegalStateException(ex);
        }
    }

    private String statusOf(String taskId) {
        return jdbcTemplate.queryForObject("select status from task where task_id = ?", String.class, taskId);
    }

    private int countResults(String taskId) {
        return jdbcTemplate.queryForObject(
                "select count(*) from task_result where task_id = ?", Integer.class, taskId);
    }
}
