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
 * 续租的 attempt 判定矩阵（不变量 2 与 3）：{@code attempt} 小于当前一律 410（旧执行），
 * 大于当前一律 409「执行编号冲突」，等于当前才比归属（同 worker 200、不同 worker 409
 * 「任务不属于该 worker」）；非 {@code claimed} 与租约已到期一律 410 并优先于上述判定。
 * 两条到期路径（心跳被动判定与扫描器）都要为 {@code attempt = 3} 写 {@code exhausted}。
 *
 * <p>期望值来自规格字面量：HTTP 状态码、文案、库里状态与 {@code lease_expires_at} 是否变化，
 * 不由被测代码推导。
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Import(TestcontainersConfiguration.class)
class TaskAttemptHeartbeatIntegrationTest {

    private static final String LEASE_LOST = "任务租约已失效";
    private static final String NOT_OWNED = "任务不属于该 worker";
    private static final String ATTEMPT_CONFLICT = "执行编号冲突";

    @Autowired
    private TestRestTemplate restTemplate;

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @Test
    @DisplayName("attempt 等于当前且归属一致：200 续租，到期时刻被推后")
    void currentAttemptFromOwnerRenews() {
        String taskId = claimedTask("worker-owner", 2, 60);
        Map<String, Object> before = rowOf(taskId);

        ResponseEntity<Map> response = heartbeat(taskId, "worker-owner", 2);

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(response.getBody()).containsOnlyKeys("lease_seconds");
        Map<String, Object> after = rowOf(taskId);
        assertThat(after.get("lease_expires_at").toString())
                .isGreaterThan(before.get("lease_expires_at").toString());
        assertThat(after.get("attempt")).isEqualTo(2);
    }

    @Test
    @DisplayName("attempt 等于当前但归属不符：409「任务不属于该 worker」，租约不变")
    void currentAttemptFromOtherWorkerConflicts() {
        String taskId = claimedTask("worker-owner", 2, 60);
        Map<String, Object> before = rowOf(taskId);

        ResponseEntity<Map> response = heartbeat(taskId, "worker-intruder", 2);

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
        assertThat(response.getBody().get("detail")).isEqualTo(NOT_OWNED);
        assertThat(rowOf(taskId)).isEqualTo(before);
    }

    @Test
    @DisplayName("attempt 小于当前：旧执行的续租一律 410，同 worker 与不同 worker 都一样")
    void staleAttemptIsGoneForAnyWorker() {
        String taskId = claimedTask("worker-owner", 3, 60);
        Map<String, Object> before = rowOf(taskId);

        for (String caller : new String[]{"worker-owner", "worker-other"}) {
            for (int stale : new int[]{1, 2}) {
                ResponseEntity<Map> response = heartbeat(taskId, caller, stale);

                assertThat(response.getStatusCode()).as("调用方 %s，attempt %d", caller, stale)
                        .isEqualTo(HttpStatus.GONE);
                assertThat(response.getBody().get("detail")).isEqualTo(LEASE_LOST);
            }
        }
        assertThat(rowOf(taskId)).as("旧 attempt 的请求不改任何列").isEqualTo(before);
    }

    @Test
    @DisplayName("attempt 大于当前：任何归属都 409「执行编号冲突」，租约不变")
    void futureAttemptConflictsForAnyWorker() {
        String taskId = claimedTask("worker-owner", 1, 60);
        Map<String, Object> before = rowOf(taskId);

        for (String caller : new String[]{"worker-owner", "worker-other"}) {
            ResponseEntity<Map> response = heartbeat(taskId, caller, 2);

            assertThat(response.getStatusCode()).as("调用方 %s", caller).isEqualTo(HttpStatus.CONFLICT);
            assertThat(response.getBody().get("detail")).isEqualTo(ATTEMPT_CONFLICT);
        }
        assertThat(rowOf(taskId)).isEqualTo(before);
    }

    @Test
    @DisplayName("attempt 与归属都不对时 attempt 判定优先：小于当前 410、大于当前 409")
    void attemptBeatsOwnership() {
        String taskId = claimedTask("worker-owner", 2, 60);

        assertThat(heartbeat(taskId, "worker-other", 1).getBody().get("detail")).isEqualTo(LEASE_LOST);
        assertThat(heartbeat(taskId, "worker-other", 3).getBody().get("detail")).isEqualTo(ATTEMPT_CONFLICT);
    }

    @Test
    @DisplayName("非 claimed 状态（pending / expired / succeeded / failed / exhausted）一律 410，不看 attempt")
    void nonClaimedStatusesAreGoneForAnyAttempt() {
        for (String status : new String[]{"pending", "expired", "succeeded", "failed", "exhausted"}) {
            String taskId = taskInStatus(status);

            for (String caller : new String[]{"worker-owner", "worker-other"}) {
                for (int attempt : new int[]{1, 3, 5}) {
                    ResponseEntity<Map> response = heartbeat(taskId, caller, attempt);

                    assertThat(response.getStatusCode())
                            .as("状态 %s，调用方 %s，attempt %d", status, caller, attempt)
                            .isEqualTo(HttpStatus.GONE);
                    assertThat(response.getBody().get("detail")).isEqualTo(LEASE_LOST);
                }
            }
            assertThat(statusOf(taskId)).as("410 不回退状态").isEqualTo(status);
        }
    }

    @Test
    @DisplayName("仍是 claimed 但租约已到期：410 并按 attempt 惰性翻成 expired 或 exhausted")
    void overdueLeaseIsFlippedLazilyByAttempt() {
        String notExhausted = claimedTask("worker-late", 2, -10);

        ResponseEntity<Map> first = heartbeat(notExhausted, "worker-late", 2);

        assertThat(first.getStatusCode()).isEqualTo(HttpStatus.GONE);
        assertThat(first.getBody().get("detail")).isEqualTo(LEASE_LOST);
        assertThat(statusOf(notExhausted)).isEqualTo("expired");
        assertThat(attemptOf(notExhausted)).isEqualTo(2);

        String exhaustion = claimedTask("worker-late-3", 3, -10);

        ResponseEntity<Map> second = heartbeat(exhaustion, "worker-late-3", 3);

        assertThat(second.getStatusCode()).isEqualTo(HttpStatus.GONE);
        assertThat(statusOf(exhaustion)).as("attempt = 3 的到期落终态 exhausted").isEqualTo("exhausted");
        assertThat(attemptOf(exhaustion)).isEqualTo(3);
    }

    @Test
    @DisplayName("租约已到期且 attempt 也不对：410 且照样把行翻成 expired，不看 attempt")
    void overdueLeaseFlippedEvenWithStaleAttempt() {
        String taskId = claimedTask("worker-late", 1, -10);

        ResponseEntity<Map> response = heartbeat(taskId, "worker-other", 5);

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.GONE);
        assertThat(statusOf(taskId)).isEqualTo("expired");
    }

    @Test
    @DisplayName("被拒绝的 attempts 不会复活：连续请求后库里状态与 attempt 不变")
    void rejectedAttemptsNeverRevive() {
        String taskId = claimedTask("worker-owner", 2, -10);
        heartbeat(taskId, "worker-owner", 2);
        assertThat(statusOf(taskId)).isEqualTo("expired");
        Map<String, Object> afterExpiry = rowOf(taskId);

        for (int attempt : new int[]{1, 2, 3}) {
            ResponseEntity<Map> response = heartbeat(taskId, "worker-owner", attempt);
            assertThat(response.getStatusCode()).as("attempt %d", attempt).isEqualTo(HttpStatus.GONE);
        }

        assertThat(rowOf(taskId)).isEqualTo(afterExpiry);
    }

    // ---------- helpers ----------

    private ResponseEntity<Map> heartbeat(String taskId, String workerId, int attempt) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("worker_id", workerId);
        body.put("attempt", attempt);
        return restTemplate.postForEntity("/api/tasks/" + taskId + "/heartbeat", body, Map.class);
    }

    private Map<String, Object> rowOf(String taskId) {
        return jdbcTemplate.queryForMap(
                "select status, attempt, worker_id, claimed_at, lease_expires_at from task where task_id = ?",
                taskId);
    }

    private String statusOf(String taskId) {
        return jdbcTemplate.queryForObject("select status from task where task_id = ?", String.class, taskId);
    }

    private int attemptOf(String taskId) {
        return jdbcTemplate.queryForObject("select attempt from task where task_id = ?", Integer.class, taskId);
    }

    /** 造一条指定状态的行：非 pending 的状态带上归属三列，attempt 按 CHECK 的规则取。 */
    private String taskInStatus(String status) {
        return switch (status) {
            case "pending" -> pendingTask();
            case "expired" -> claimedTask("worker-owner", 1, 60, "expired");
            case "succeeded", "failed" -> claimedTask("worker-owner", 1, 60, status);
            case "exhausted" -> claimedTask("worker-owner", 3, 60, "exhausted");
            default -> throw new IllegalArgumentException(status);
        };
    }

    private String pendingTask() {
        String taskId = UUID.randomUUID().toString();
        TestDatasets.ensure(jdbcTemplate);
        jdbcTemplate.update(
                "insert into task (task_id, agent_config_id, executor, payload, status, dataset_id, instance_id, experiment_id, repetition) "
                        + "values (?, ?, 'swebench_generate', cast('{}' as json), 'pending', 'test-ds', 'test-inst', '" + TestExperiments.SHARED_EXPERIMENT_ID + "', 1)",
                taskId, newConfig());
        return taskId;
    }

    private String claimedTask(String workerId, int attempt, int leaseOffsetSeconds) {
        return claimedTask(workerId, attempt, leaseOffsetSeconds, "claimed");
    }

    private String claimedTask(String workerId, int attempt, int leaseOffsetSeconds, String status) {
        String taskId = UUID.randomUUID().toString();
        TestDatasets.ensure(jdbcTemplate);
        jdbcTemplate.update(
                "insert into task (task_id, agent_config_id, executor, payload, status, attempt, "
                        + "worker_id, claimed_at, lease_expires_at, dataset_id, instance_id, experiment_id, repetition) "
                        + "values (?, ?, 'swebench_generate', cast('{}' as json), ?, ?, ?, now(3), "
                        + "date_add(now(3), interval ? second), 'test-ds', 'test-inst', '" + TestExperiments.SHARED_EXPERIMENT_ID + "', 1)",
                taskId, newConfig(), status, attempt, workerId, leaseOffsetSeconds);
        return taskId;
    }

    private String newConfig() {
        String configId = UUID.randomUUID().toString();
        jdbcTemplate.update(
                "insert into agent_config (agent_config_id, name, description, config) values (?, ?, null, '{}')",
                configId, "尝试心跳-" + configId.substring(0, 8));
        return configId;
    }
}
