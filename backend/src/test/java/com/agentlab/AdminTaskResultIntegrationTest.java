package com.agentlab;

import com.fasterxml.jackson.databind.JsonNode;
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
 * 04 管理端结果查询：返回管理端包装体，数据恰好三字段（{@code task_id} / {@code result} /
 * {@code completed_at}），{@code result} 与提交的结果体等价；任务不存在、或任务存在但尚未完成
 * （{@code pending} / {@code claimed} / {@code expired}）一律 404「任务结果不存在」。
 *
 * <p>期望值来自规格：字段集字面量、状态码与文案，不由被测代码推导。
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Import(TestcontainersConfiguration.class)
class AdminTaskResultIntegrationTest {

    private static final String NOT_FOUND_DETAIL = "任务结果不存在";

    private static final ObjectMapper JSON = new ObjectMapper();

    @Autowired
    private TestRestTemplate restTemplate;

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @Test
    @DisplayName("已 succeeded 的任务查结果：200 包装体，数据恰好三字段，result 与提交的结果体等价")
    void succeededTaskResultIsQueryable() {
        String taskId = claimedTask("worker-admin", "admin__case-1");
        Map<String, Object> result = swebenchResult("admin__case-1", "diff --git a/x b/x\n+fix\n");
        complete(taskId, body("worker-admin", "ok", result));

        ResponseEntity<Map> response = restTemplate.getForEntity(
                "/api/admin/tasks/" + taskId + "/result", Map.class);

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
        Map<String, Object> data = dataOf(response);
        assertThat(data).containsOnlyKeys("task_id", "result", "completed_at");
        assertThat(data.get("task_id")).isEqualTo(taskId);
        assertThat(data.get("completed_at")).isNotNull();
        assertThat((Object) JSON.valueToTree(data.get("result"))).as("result 原样回显")
                .isEqualTo(JSON.valueToTree(result));
    }

    @Test
    @DisplayName("结果体里的任意键（含嵌套与未知字段）在管理端原样可见")
    void arbitraryResultKeysAreEchoed() {
        String taskId = claimedTask("worker-admin-extra", "admin__case-8");
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("instance_id", "admin__case-8");
        result.put("model_patch", "patch");
        result.put("nested", Map.of("k", List.of(1, 2, 3)));
        result.put("unknown_metric", 12.5);
        complete(taskId, body("worker-admin-extra", "ok", result));

        Map<String, Object> data = dataOf(restTemplate.getForEntity(
                "/api/admin/tasks/" + taskId + "/result", Map.class));

        assertThat((Object) JSON.valueToTree(data.get("result"))).isEqualTo(JSON.valueToTree(result));
    }

    @Test
    @DisplayName("已 failed 的任务查结果：200，结果体里的错误文本是当次提交的那份")
    void failedTaskResultIsQueryable() {
        String taskId = claimedTask("worker-admin-fail", "admin__case-2");
        complete(taskId, body("worker-admin-fail", "error",
                swebenchErrorResult("admin__case-2", "RuntimeError: boom")));

        ResponseEntity<Map> response = restTemplate.getForEntity(
                "/api/admin/tasks/" + taskId + "/result", Map.class);

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
        JsonNode stored = JSON.valueToTree(dataOf(response).get("result"));
        assertThat(stored.get("error").textValue()).isEqualTo("RuntimeError: boom");
        assertThat(stored.get("model_patch").textValue()).isEqualTo("");
    }

    @Test
    @DisplayName("任务不存在：404「任务结果不存在」，错误体是管理端包装体形状")
    void unknownTaskReturns404() {
        ResponseEntity<Map> response = restTemplate.getForEntity(
                "/api/admin/tasks/" + UUID.randomUUID() + "/result", Map.class);

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
        assertThat(response.getBody().get("message")).isEqualTo(NOT_FOUND_DETAIL);
        assertThat(response.getBody()).containsKey("code");
    }

    @Test
    @DisplayName("任务存在但尚未完成（pending / claimed / expired）：404「任务结果不存在」")
    void unfinishedTaskReturns404() {
        String pendingId = pendingTask();
        String claimedId = claimedTask("worker-admin-cl", "admin__case-4");
        String expiredId = claimedTask("worker-admin-ex", "admin__case-5");
        jdbcTemplate.update("update task set status = 'expired' where task_id = ?", expiredId);
        String exhaustedId = claimedTask("worker-admin-exh", "admin__case-9");
        jdbcTemplate.update("update task set status = 'exhausted', attempt = 3 where task_id = ?", exhaustedId);

        for (String taskId : new String[]{pendingId, claimedId, expiredId, exhaustedId}) {
            ResponseEntity<Map> response = restTemplate.getForEntity(
                    "/api/admin/tasks/" + taskId + "/result", Map.class);

            assertThat(response.getStatusCode()).as("任务 %s", taskId).isEqualTo(HttpStatus.NOT_FOUND);
            assertThat(response.getBody().get("message")).isEqualTo(NOT_FOUND_DETAIL);
        }
    }

    @Test
    @DisplayName("重复查询返回同一份结果，查询本身不产生写入")
    void repeatedQueryIsStable() {
        String taskId = claimedTask("worker-admin-rep", "admin__case-6");
        complete(taskId, body("worker-admin-rep", "ok", swebenchResult("admin__case-6", "patch")));
        Map<String, Object> before = jdbcTemplate.queryForMap(
                "select * from task_result where task_id = ?", taskId);

        Map<String, Object> first = dataOf(restTemplate.getForEntity(
                "/api/admin/tasks/" + taskId + "/result", Map.class));
        Map<String, Object> second = dataOf(restTemplate.getForEntity(
                "/api/admin/tasks/" + taskId + "/result", Map.class));

        assertThat(second).isEqualTo(first);
        assertThat(jdbcTemplate.queryForMap("select * from task_result where task_id = ?", taskId))
                .isEqualTo(before);
    }

    @Test
    @DisplayName("任务管理视图与列表的字段集保持不变，不带结果内容")
    void adminTaskViewStaysFreeOfResult() {
        String taskId = claimedTask("worker-admin-view", "admin__case-7");
        complete(taskId, body("worker-admin-view", "ok", swebenchResult("admin__case-7", "patch")));

        Map<String, Object> detail = dataOf(restTemplate.getForEntity("/api/admin/tasks/" + taskId, Map.class));
        assertThat(detail).containsOnlyKeys(
                "task_id", "agent_config_id", "source_task_id", "dataset_id", "instance_id", "experiment_id", "repetition", "executor", "payload", "status", "attempt", "created_at", "updated_at");

        ResponseEntity<Map> list = restTemplate.getForEntity(
                "/api/admin/tasks?page=1&size=5", Map.class);
        Map<String, Object> page = (Map<String, Object>) list.getBody().get("data");
        Map<String, Object> first = ((List<Map<String, Object>>) page.get("items")).get(0);
        assertThat(first).containsOnlyKeys(
                "task_id", "agent_config_id", "source_task_id", "dataset_id", "instance_id", "experiment_id", "repetition", "executor", "status", "attempt", "created_at", "updated_at");
    }

    // ---------- helpers ----------

    @SuppressWarnings("unchecked")
    private static Map<String, Object> dataOf(ResponseEntity<Map> response) {
        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
        return (Map<String, Object>) response.getBody().get("data");
    }

    private void complete(String taskId, Map<String, Object> body) {
        ResponseEntity<Map> response = restTemplate.postForEntity(
                "/api/tasks/" + taskId + "/complete", body, Map.class);
        assertThat(response.getStatusCode()).as("提交结果").isEqualTo(HttpStatus.OK);
    }

    private static Map<String, Object> body(String workerId, String status, Map<String, Object> result) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("worker_id", workerId);
        body.put("attempt", 1);
        body.put("status", status);
        body.put("result", result);
        return body;
    }

    private static Map<String, Object> swebenchResult(String instanceId, String modelPatch) {
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("instance_id", instanceId);
        result.put("model_patch", modelPatch);
        result.put("error", "");
        result.put("steps", 30);
        result.put("tokens", 260981);
        result.put("total_cost", 0.0759);
        result.put("duration_seconds", 92.305);
        return result;
    }

    private static Map<String, Object> swebenchErrorResult(String instanceId, String error) {
        Map<String, Object> result = swebenchResult(instanceId, "");
        result.put("error", error);
        result.put("steps", 0);
        result.put("tokens", 0);
        result.put("total_cost", 0);
        result.put("duration_seconds", 0);
        return result;
    }

    private String newConfig() {
        String configId = UUID.randomUUID().toString();
        jdbcTemplate.update(
                "insert into agent_config (agent_config_id, name, description, config) values (?, ?, null, '{}')",
                configId, "结果查询-" + configId.substring(0, 8));
        return configId;
    }

    private String pendingTask() {
        String taskId = UUID.randomUUID().toString();
        TestDatasets.ensure(jdbcTemplate);
        jdbcTemplate.update(
                "insert into task (task_id, agent_config_id, executor, payload, status, dataset_id, instance_id, experiment_id, repetition) "
                        + "values (?, ?, 'swebench_generate', cast('{\"instance_id\":\"admin__case-0\"}' as json), 'pending', 'test-ds', 'test-inst', '" + TestExperiments.SHARED_EXPERIMENT_ID + "', 1)",
                taskId, newConfig());
        return taskId;
    }

    private String claimedTask(String workerId, String instanceId) {
        String taskId = UUID.randomUUID().toString();
        TestDatasets.ensure(jdbcTemplate);
        jdbcTemplate.update(
                "insert into task (task_id, agent_config_id, executor, payload, status, attempt, "
                        + "worker_id, claimed_at, lease_expires_at, dataset_id, instance_id, experiment_id, repetition) "
                        + "values (?, ?, 'swebench_generate', ?, 'claimed', 1, ?, now(3), "
                        + "date_add(now(3), interval 60 second), 'test-ds', 'test-inst', '" + TestExperiments.SHARED_EXPERIMENT_ID + "', 1)",
                taskId, newConfig(), TestPayloads.generate(instanceId), workerId);
        return taskId;
    }
}
