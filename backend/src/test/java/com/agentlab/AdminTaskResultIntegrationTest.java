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
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 04 管理端结果查询：返回管理端包装体，数据只含结果表九字段；任务不存在、或任务存在但
 * 尚未完成（{@code pending} / {@code claimed} / {@code expired}）一律 404「任务结果不存在」。
 *
 * <p>期望值来自规格：字段集字面量、状态码与文案，不由被测代码推导。
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Import(TestcontainersConfiguration.class)
class AdminTaskResultIntegrationTest {

    private static final String NOT_FOUND_DETAIL = "任务结果不存在";

    @Autowired
    private TestRestTemplate restTemplate;

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @Test
    @DisplayName("已 succeeded 的任务查结果：200 包装体，数据含九字段且取值与提交一致")
    void succeededTaskResultIsQueryable() {
        String taskId = claimedTask("worker-admin", "admin__case-1");
        Map<String, Object> body = okBody("worker-admin", "admin__case-1", "admin__case-1", "diff --git a/x b/x\n+fix\n");
        complete(taskId, body);

        ResponseEntity<Map> response = restTemplate.getForEntity(
                "/api/admin/tasks/" + taskId + "/result", Map.class);

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
        Map<String, Object> data = dataOf(response);
        assertThat(data).containsOnlyKeys(
                "task_id", "instance_id", "model_patch", "error", "steps", "tokens",
                "total_cost", "duration_seconds", "completed_at");
        assertThat(data.get("task_id")).isEqualTo(taskId);
        assertThat(data.get("instance_id")).isEqualTo("admin__case-1");
        assertThat(data.get("model_patch")).isEqualTo("diff --git a/x b/x\n+fix\n");
        assertThat(data.get("error")).isNull();
        assertThat(((Number) data.get("steps")).intValue()).isEqualTo(30);
        assertThat(((Number) data.get("tokens")).longValue()).isEqualTo(260981L);
        assertThat(((Number) data.get("total_cost")).doubleValue()).isEqualTo(0.0759);
        assertThat(((Number) data.get("duration_seconds")).doubleValue()).isEqualTo(92.305);
        assertThat(data.get("completed_at")).isNotNull();
    }

    @Test
    @DisplayName("已 failed 的任务查结果：200，error 是当次提交的错误文本")
    void failedTaskResultIsQueryable() {
        String taskId = claimedTask("worker-admin-fail", "admin__case-2");
        complete(taskId, errorBody("worker-admin-fail", "admin__case-2", "RuntimeError: boom"));

        ResponseEntity<Map> response = restTemplate.getForEntity(
                "/api/admin/tasks/" + taskId + "/result", Map.class);

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
        Map<String, Object> data = dataOf(response);
        assertThat(data.get("error")).isEqualTo("RuntimeError: boom");
        assertThat(data.get("model_patch")).isEqualTo("");
    }

    @Test
    @DisplayName("ok 提交的任务，查询结果里的 error 为空（对应库里的 NULL）")
    void okSubmissionErrorIsNull() {
        String taskId = claimedTask("worker-admin-ok", "admin__case-3");
        complete(taskId, okBody("worker-admin-ok", "admin__case-3", "admin__case-3", "patch"));

        Map<String, Object> data = dataOf(restTemplate.getForEntity(
                "/api/admin/tasks/" + taskId + "/result", Map.class));

        assertThat(data.get("error")).isNull();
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

        for (String taskId : new String[]{pendingId, claimedId, expiredId}) {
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
        complete(taskId, okBody("worker-admin-rep", "admin__case-6", "admin__case-6", "patch"));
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
        complete(taskId, okBody("worker-admin-view", "admin__case-7", "admin__case-7", "patch"));

        Map<String, Object> detail = dataOf(restTemplate.getForEntity("/api/admin/tasks/" + taskId, Map.class));
        assertThat(detail).containsOnlyKeys(
                "task_id", "agent_config_id", "executor", "payload", "status", "created_at", "updated_at");

        ResponseEntity<Map> list = restTemplate.getForEntity(
                "/api/admin/tasks?page=1&size=5", Map.class);
        Map<String, Object> page = (Map<String, Object>) list.getBody().get("data");
        Map<String, Object> first = ((java.util.List<Map<String, Object>>) page.get("items")).get(0);
        assertThat(first).containsOnlyKeys(
                "task_id", "agent_config_id", "executor", "status", "created_at", "updated_at");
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

    private static Map<String, Object> okBody(String workerId, String payloadInstanceId,
                                              String submittedInstanceId, String modelPatch) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("worker_id", workerId);
        body.put("status", "ok");
        body.put("instance_id", submittedInstanceId);
        body.put("model_patch", modelPatch);
        body.put("error", "");
        body.put("steps", 30);
        body.put("tokens", 260981);
        body.put("total_cost", 0.0759);
        body.put("duration_seconds", 92.305);
        return body;
    }

    private static Map<String, Object> errorBody(String workerId, String instanceId, String error) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("worker_id", workerId);
        body.put("status", "error");
        body.put("instance_id", instanceId);
        body.put("model_patch", "");
        body.put("error", error);
        body.put("steps", 0);
        body.put("tokens", 0);
        body.put("total_cost", 0);
        body.put("duration_seconds", 0);
        return body;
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
        jdbcTemplate.update(
                "insert into task (task_id, agent_config_id, executor, payload, status) "
                        + "values (?, ?, 'swebench_generate', cast('{\"instance_id\":\"admin__case-0\"}' as json), 'pending')",
                taskId, newConfig());
        return taskId;
    }

    private String claimedTask(String workerId, String instanceId) {
        String taskId = UUID.randomUUID().toString();
        jdbcTemplate.update(
                "insert into task (task_id, agent_config_id, executor, payload, status, "
                        + "worker_id, claimed_at, lease_expires_at) "
                        + "values (?, ?, 'swebench_generate', ?, 'claimed', ?, now(3), "
                        + "date_add(now(3), interval 60 second))",
                taskId, newConfig(), "{\"instance_id\":\"" + instanceId + "\"}", workerId);
        return taskId;
    }
}
