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
 * 02 归属与租约校验：非 {@code claimed}（含 {@code pending}）410、已过期 410 并惰性刷成
 * {@code expired}、「过期优先于归属」、归属不符 409。
 *
 * <p>本轮起服务里不再有 {@code instance_id} 的 409 分支——那件事归 {@code swebench_generate}
 * 的结果校验器判 400，本轮（票 01）尚未引入它。
 *
 * <p>期望值来自规格：HTTP 状态码与文案字面量、库里状态与行数，不由被测代码推导。
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Import(TestcontainersConfiguration.class)
class TaskCompleteGuardsIntegrationTest {

    @Autowired
    private TestRestTemplate restTemplate;

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @Test
    @DisplayName("已 expired 的任务提交返回 410，不新增结果行")
    void expiredTaskReturns410() {
        String taskId = claimedTask("worker-owner", "exp__case-1", -10);
        jdbcTemplate.update("update task set status = 'expired' where task_id = ?", taskId);

        for (String worker : new String[]{"worker-owner", "worker-other"}) {
            ResponseEntity<Map> response = complete(taskId, body(worker, "exp__case-1"));

            assertThat(response.getStatusCode()).as("调用方 %s", worker).isEqualTo(HttpStatus.GONE);
            assertThat(response.getBody()).containsOnlyKeys("detail");
            assertThat(response.getBody().get("detail")).isEqualTo("任务租约已失效");
        }
        assertThat(statusOf(taskId)).isEqualTo("expired");
        assertThat(countResults(taskId)).isZero();
    }

    @Test
    @DisplayName("已 succeeded / failed 的任务用别人的身份提交返回 410 而不是 409，且不改动任何行")
    void finishedTaskWithOtherWorkerReturns410() {
        for (String status : new String[]{"succeeded", "failed"}) {
            String taskId = claimedTask("worker-owner", "fin__case-1", 60);
            complete(taskId, body("worker-owner", "fin__case-1"));
            jdbcTemplate.update("update task set status = ? where task_id = ?", status, taskId);
            Map<String, Object> before = taskRowOf(taskId);

            ResponseEntity<Map> response = complete(taskId, body("worker-other", "fin__case-1"));

            assertThat(response.getStatusCode()).as("状态 %s", status).isEqualTo(HttpStatus.GONE);
            assertThat(response.getBody().get("detail")).isEqualTo("任务租约已失效");
            assertThat(taskRowOf(taskId)).isEqualTo(before);
            assertThat(countResults(taskId)).isEqualTo(1);
        }
    }

    @Test
    @DisplayName("仍是 pending 的任务提交返回 410，不新增结果行")
    void pendingTaskReturns410() {
        String taskId = pendingTask("pend__case-1");

        ResponseEntity<Map> response = complete(taskId, body("worker-any", "pend__case-1"));

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.GONE);
        assertThat(response.getBody()).containsOnlyKeys("detail");
        assertThat(statusOf(taskId)).isEqualTo("pending");
        assertThat(countResults(taskId)).isZero();
    }

    @Test
    @DisplayName("仍是 claimed 但租约已到期：410，惰性刷成 expired，保留归属三列且不写结果")
    void overdueClaimedTaskReturns410AndIsLazilyExpired() {
        String taskId = claimedTask("worker-late", "late__case-1", -10);
        Map<String, Object> before = taskRowOf(taskId);

        ResponseEntity<Map> response = complete(taskId, body("worker-late", "late__case-1"));

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.GONE);
        assertThat(response.getBody()).containsOnlyKeys("detail");
        assertThat(response.getBody().get("detail")).isEqualTo("任务租约已失效");

        Map<String, Object> after = taskRowOf(taskId);
        assertThat(after.get("status")).as("惰性过期落库").isEqualTo("expired");
        assertThat(after.get("worker_id")).isEqualTo("worker-late");
        assertThat(after.get("claimed_at")).isEqualTo(before.get("claimed_at"));
        assertThat(after.get("lease_expires_at")).isEqualTo(before.get("lease_expires_at"));
        assertThat(countResults(taskId)).as("过期任务不保存结果").isZero();
    }

    @Test
    @DisplayName("过期优先于归属：别人的身份提交已过期任务返回 410 而不是 409")
    void expiredBeatsOwnership() {
        String taskId = claimedTask("worker-owner", "prio__case-1", -10);

        ResponseEntity<Map> response = complete(taskId, body("worker-other", "prio__case-1"));

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.GONE);
        assertThat(statusOf(taskId)).isEqualTo("expired");
        assertThat(countResults(taskId)).isZero();
    }

    @Test
    @DisplayName("别的 worker 提交仍是 claimed、未过期的任务：409 且不改动任务与结果表")
    void otherWorkerOnActiveTaskReturns409() {
        String taskId = claimedTask("worker-owner", "own__case-1", 60);
        Map<String, Object> before = taskRowOf(taskId);

        ResponseEntity<Map> response = complete(taskId, body("worker-intruder", "own__case-1"));

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
        assertThat(response.getBody()).containsOnlyKeys("detail");
        assertThat(response.getBody().get("detail")).isEqualTo("任务不属于该 worker");
        assertThat(taskRowOf(taskId)).isEqualTo(before);
        assertThat(countResults(taskId)).isZero();
    }

    @Test
    @DisplayName("归属判定排在结果体校验之前：别人的身份提交结果体有问题也报 409")
    void ownershipIsCheckedBeforeResultValidation() {
        String taskId = claimedTask("worker-owner", "real__case-2", 60);

        ResponseEntity<Map> response = complete(taskId, body("worker-intruder", "wrong__case-99"));

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
        assertThat(response.getBody().get("detail")).as("不因结果体校验泄漏载荷").isEqualTo("任务不属于该 worker");
        assertThat(countResults(taskId)).isZero();
    }

    // ---------- helpers ----------

    private ResponseEntity<Map> complete(String taskId, Map<String, Object> body) {
        return restTemplate.postForEntity("/api/tasks/" + taskId + "/complete", body, Map.class);
    }

    private static Map<String, Object> body(String workerId, String instanceId) {
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("instance_id", instanceId);
        result.put("model_patch", "patch");
        result.put("error", "");
        result.put("steps", 30);
        result.put("tokens", 260981);
        result.put("total_cost", 0.0759);
        result.put("duration_seconds", 92.305);

        Map<String, Object> body = new LinkedHashMap<>();
        body.put("worker_id", workerId);
        body.put("attempt", 1);
        body.put("status", "ok");
        body.put("result", result);
        return body;
    }

    private String pendingTask(String instanceId) {
        String configId = newConfig();
        String taskId = UUID.randomUUID().toString();
        TestDatasets.ensure(jdbcTemplate);
        jdbcTemplate.update(
                "insert into task (task_id, agent_config_id, executor, payload, status, dataset_id, instance_id, experiment_id, repetition) "
                        + "values (?, ?, 'swebench_generate', ?, 'pending', 'test-ds', 'test-inst', '" + TestExperiments.SHARED_EXPERIMENT_ID + "', 1)",
                taskId, configId, TestPayloads.generate(instanceId));
        return taskId;
    }

    private String claimedTask(String workerId, String instanceId, int leaseOffsetSeconds) {
        String configId = newConfig();
        String taskId = UUID.randomUUID().toString();
        TestDatasets.ensure(jdbcTemplate);
        jdbcTemplate.update(
                "insert into task (task_id, agent_config_id, executor, payload, status, attempt, "
                        + "worker_id, claimed_at, lease_expires_at, dataset_id, instance_id, experiment_id, repetition) "
                        + "values (?, ?, 'swebench_generate', ?, 'claimed', 1, ?, now(3), "
                        + "date_add(now(3), interval ? second), 'test-ds', 'test-inst', '" + TestExperiments.SHARED_EXPERIMENT_ID + "', 1)",
                taskId, configId, TestPayloads.generate(instanceId), workerId, leaseOffsetSeconds);
        return taskId;
    }

    private String newConfig() {
        String configId = UUID.randomUUID().toString();
        jdbcTemplate.update(
                "insert into agent_config (agent_config_id, name, description, config) values (?, ?, null, '{}')",
                configId, "完成校验-" + configId.substring(0, 8));
        return configId;
    }

    private String statusOf(String taskId) {
        return jdbcTemplate.queryForObject("select status from task where task_id = ?", String.class, taskId);
    }

    private Map<String, Object> taskRowOf(String taskId) {
        return jdbcTemplate.queryForMap(
                "select status, worker_id, claimed_at, lease_expires_at, updated_at from task where task_id = ?",
                taskId);
    }

    private int countResults(String taskId) {
        return jdbcTemplate.queryForObject(
                "select count(*) from task_result where task_id = ?", Integer.class, taskId);
    }
}
