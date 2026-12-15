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
 * 02 归属、租约与实例校验：非 {@code claimed}（含 {@code pending}）410、已过期 410 并惰性
 * 刷成 {@code expired}、「过期优先于归属」、归属不符 409、{@code instance_id} 不符 409
 * 且排在归属之后。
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
            ResponseEntity<Map> response = complete(taskId, okBody(worker, "exp__case-1"));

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
            complete(taskId, okBody("worker-owner", "fin__case-1"));
            jdbcTemplate.update("update task set status = ? where task_id = ?", status, taskId);
            Map<String, Object> before = taskRowOf(taskId);

            ResponseEntity<Map> response = complete(taskId, okBody("worker-other", "fin__case-1"));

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

        ResponseEntity<Map> response = complete(taskId, okBody("worker-any", "pend__case-1"));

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

        ResponseEntity<Map> response = complete(taskId, okBody("worker-late", "late__case-1"));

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

        ResponseEntity<Map> response = complete(taskId, okBody("worker-other", "prio__case-1"));

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.GONE);
        assertThat(statusOf(taskId)).isEqualTo("expired");
        assertThat(countResults(taskId)).isZero();
    }

    @Test
    @DisplayName("别的 worker 提交仍是 claimed、未过期的任务：409 且不改动任务与结果表")
    void otherWorkerOnActiveTaskReturns409() {
        String taskId = claimedTask("worker-owner", "own__case-1", 60);
        Map<String, Object> before = taskRowOf(taskId);

        ResponseEntity<Map> response = complete(taskId, okBody("worker-intruder", "own__case-1"));

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
        assertThat(response.getBody()).containsOnlyKeys("detail");
        assertThat(response.getBody().get("detail")).isEqualTo("任务不属于该 worker");
        assertThat(taskRowOf(taskId)).isEqualTo(before);
        assertThat(countResults(taskId)).isZero();
    }

    @Test
    @DisplayName("instance_id 与任务载荷不一致：409 且不落库，即使 worker_id 一致")
    void instanceIdMismatchReturns409() {
        String taskId = claimedTask("worker-owner", "real__case-1", 60);

        ResponseEntity<Map> response = complete(taskId, okBody("worker-owner", "wrong__case-99"));

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
        assertThat(response.getBody()).containsOnlyKeys("detail");
        assertThat(response.getBody().get("detail")).isEqualTo("instance_id 与任务不一致");
        assertThat(statusOf(taskId)).isEqualTo("claimed");
        assertThat(countResults(taskId)).isZero();
    }

    @Test
    @DisplayName("instance_id 校验排在归属之后：别人的身份提交实例编号也不对的任务报归属错误")
    void ownershipIsCheckedBeforeInstanceId() {
        String taskId = claimedTask("worker-owner", "real__case-2", 60);

        ResponseEntity<Map> response = complete(taskId, okBody("worker-intruder", "wrong__case-99"));

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
        assertThat(response.getBody().get("detail")).as("不因实例校验泄漏载荷").isEqualTo("任务不属于该 worker");
        assertThat(countResults(taskId)).isZero();
    }

    // ---------- helpers ----------

    private ResponseEntity<Map> complete(String taskId, Map<String, Object> body) {
        return restTemplate.postForEntity("/api/tasks/" + taskId + "/complete", body, Map.class);
    }

    private static Map<String, Object> okBody(String workerId, String instanceId) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("worker_id", workerId);
        body.put("status", "ok");
        body.put("instance_id", instanceId);
        body.put("model_patch", "patch");
        body.put("error", "");
        body.put("steps", 30);
        body.put("tokens", 260981);
        body.put("total_cost", 0.0759);
        body.put("duration_seconds", 92.305);
        return body;
    }

    private String pendingTask(String instanceId) {
        String configId = newConfig();
        String taskId = UUID.randomUUID().toString();
        jdbcTemplate.update(
                "insert into task (task_id, agent_config_id, executor, payload, status) "
                        + "values (?, ?, 'swebench_generate', ?, 'pending')",
                taskId, configId, "{\"instance_id\":\"" + instanceId + "\"}");
        return taskId;
    }

    private String claimedTask(String workerId, String instanceId, int leaseOffsetSeconds) {
        String configId = newConfig();
        String taskId = UUID.randomUUID().toString();
        jdbcTemplate.update(
                "insert into task (task_id, agent_config_id, executor, payload, status, "
                        + "worker_id, claimed_at, lease_expires_at) "
                        + "values (?, ?, 'swebench_generate', ?, 'claimed', ?, now(3), "
                        + "date_add(now(3), interval ? second))",
                taskId, configId, "{\"instance_id\":\"" + instanceId + "\"}", workerId, leaseOffsetSeconds);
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
