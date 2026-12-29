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
 * 结果提交的 attempt 判定矩阵（不变量 2 与 3）：只有当前 {@code attempt} 的合法持有者能首次
 * 提交；{@code attempt} 小于当前一律 410 且不写结果（旧执行永不复活）；大于当前 409
 * 「执行编号冲突」；等于当前而归属不符 409「任务不属于该 worker」；{@code succeeded} /
 * {@code failed} 的幂等 200 要求 {@code attempt} 与 {@code worker_id} 都对得上，其余情形 410；
 * 租约到期时按 {@code attempt} 惰性翻成 {@code expired} 或 {@code exhausted}。
 *
 * <p>期望值来自规格字面量：HTTP 状态码、文案、库里状态与结果表行数，不由被测代码推导。
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Import(TestcontainersConfiguration.class)
class TaskAttemptCompleteIntegrationTest {

    private static final String LEASE_LOST = "任务租约已失效";
    private static final String NOT_OWNED = "任务不属于该 worker";
    private static final String ATTEMPT_CONFLICT = "执行编号冲突";

    @Autowired
    private TestRestTemplate restTemplate;

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @Test
    @DisplayName("当前 attempt 的持有者首次提交：200，落终态并写一条结果")
    void currentAttemptOwnerSubmits() {
        String taskId = claimedTask("worker-owner", 2, 60, "claimed", "ok__case-1");

        ResponseEntity<Map> response = complete(taskId, "worker-owner", 2, "ok", "ok__case-1");

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(response.getBody()).containsOnlyKeys("accepted", "judge_task_id");
        assertThat(statusOf(taskId)).isEqualTo("succeeded");
        assertThat(countResults(taskId)).isEqualTo(1);
    }

    @Test
    @DisplayName("attempt 小于当前（旧执行迟到）：410，结果不写、任务不变")
    void staleAttemptIsGoneAndStoresNothing() {
        String taskId = claimedTask("worker-new", 2, 60, "claimed", "stale__case-1");
        Map<String, Object> before = rowOf(taskId);

        for (String caller : new String[]{"worker-new", "worker-old"}) {
            ResponseEntity<Map> response = complete(taskId, caller, 1, "ok", "stale__case-1");

            assertThat(response.getStatusCode()).as("调用方 %s", caller).isEqualTo(HttpStatus.GONE);
            assertThat(response.getBody().get("detail")).isEqualTo(LEASE_LOST);
        }
        assertThat(rowOf(taskId)).isEqualTo(before);
        assertThat(countResults(taskId)).isZero();
    }

    @Test
    @DisplayName("attempt 大于当前：409「执行编号冲突」，任务与结果表都不动")
    void futureAttemptConflicts() {
        String taskId = claimedTask("worker-owner", 1, 60, "claimed", "future__case-1");
        Map<String, Object> before = rowOf(taskId);

        for (String caller : new String[]{"worker-owner", "worker-other"}) {
            ResponseEntity<Map> response = complete(taskId, caller, 2, "ok", "future__case-1");

            assertThat(response.getStatusCode()).as("调用方 %s", caller).isEqualTo(HttpStatus.CONFLICT);
            assertThat(response.getBody().get("detail")).isEqualTo(ATTEMPT_CONFLICT);
        }
        assertThat(rowOf(taskId)).isEqualTo(before);
        assertThat(countResults(taskId)).isZero();
    }

    @Test
    @DisplayName("attempt 等于当前但归属不符：409「任务不属于该 worker」，先于结果体校验")
    void currentAttemptFromOtherWorkerConflicts() {
        String taskId = claimedTask("worker-owner", 2, 60, "claimed", "owner__case-1");
        Map<String, Object> before = rowOf(taskId);

        ResponseEntity<Map> response = complete(taskId, "worker-intruder", 2, "ok", "wrong__case-99");

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
        assertThat(response.getBody().get("detail")).as("不因结果体校验泄漏载荷").isEqualTo(NOT_OWNED);
        assertThat(rowOf(taskId)).isEqualTo(before);
        assertThat(countResults(taskId)).isZero();
    }

    @Test
    @DisplayName("attempt 判定优先于归属：都不对时按 attempt 判 410 / 409")
    void attemptBeatsOwnership() {
        String taskId = claimedTask("worker-owner", 2, 60, "claimed", "prio__case-1");

        assertThat(complete(taskId, "worker-other", 1, "ok", "prio__case-1").getBody().get("detail"))
                .isEqualTo(LEASE_LOST);
        assertThat(complete(taskId, "worker-other", 3, "ok", "prio__case-1").getBody().get("detail"))
                .isEqualTo(ATTEMPT_CONFLICT);
    }

    @Test
    @DisplayName("已 succeeded 的任务：attempt 与 worker 都对 200 幂等不改库；attempt 或 worker 不对一律 410")
    void finishedTaskIdempotencyRequiresBothAttemptAndOwner() {
        String taskId = claimedTask("worker-owner", 2, 60, "claimed", "idem__case-1");
        assertThat(complete(taskId, "worker-owner", 2, "ok", "idem__case-1").getStatusCode())
                .isEqualTo(HttpStatus.OK);
        Map<String, Object> rowBefore = rowOf(taskId);
        Map<String, Object> resultBefore = resultOf(taskId);

        ResponseEntity<Map> duplicate = complete(taskId, "worker-owner", 2, "ok", "idem__case-1");

        assertThat(duplicate.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(duplicate.getBody()).containsOnlyKeys("accepted", "judge_task_id");
        assertThat(rowOf(taskId)).isEqualTo(rowBefore);
        assertThat(resultOf(taskId)).isEqualTo(resultBefore);

        // 上一次尝试的 worker 重发同一条结果：不能当成幂等成功，必须是 410
        for (String caller : new String[]{"worker-owner", "worker-old"}) {
            ResponseEntity<Map> stale = complete(taskId, caller, 1, "ok", "idem__case-1");
            assertThat(stale.getStatusCode()).as("调用方 %s，attempt 1", caller).isEqualTo(HttpStatus.GONE);
            assertThat(stale.getBody().get("detail")).isEqualTo(LEASE_LOST);
        }

        ResponseEntity<Map> otherWorker = complete(taskId, "worker-other", 2, "ok", "idem__case-1");
        assertThat(otherWorker.getStatusCode()).as("别的 worker").isEqualTo(HttpStatus.GONE);
        assertThat(rowOf(taskId)).isEqualTo(rowBefore);
        assertThat(resultOf(taskId)).isEqualTo(resultBefore);
    }

    @Test
    @DisplayName("已 failed 的任务同样按 attempt + worker 幂等，其余 410")
    void failedTaskIdempotencyRequiresBothAttemptAndOwner() {
        String taskId = claimedTask("worker-owner", 3, 60, "claimed", "fail__case-1");
        assertThat(complete(taskId, "worker-owner", 3, "error", "fail__case-1").getStatusCode())
                .isEqualTo(HttpStatus.OK);
        assertThat(statusOf(taskId)).isEqualTo("failed");
        Map<String, Object> rowBefore = rowOf(taskId);

        assertThat(complete(taskId, "worker-owner", 3, "error", "fail__case-1").getStatusCode())
                .isEqualTo(HttpStatus.OK);
        assertThat(complete(taskId, "worker-owner", 2, "error", "fail__case-1").getStatusCode())
                .isEqualTo(HttpStatus.GONE);
        assertThat(complete(taskId, "worker-other", 3, "error", "fail__case-1").getStatusCode())
                .isEqualTo(HttpStatus.GONE);
        assertThat(rowOf(taskId)).isEqualTo(rowBefore);
    }

    @Test
    @DisplayName("pending / expired / exhausted 一律 410，不看 attempt 与归属，不写结果")
    void nonClaimedNonFinishedStatusesAreGone() {
        String[] statuses = {"pending", "expired", "exhausted"};
        for (String status : statuses) {
            String taskId = taskInStatus(status);

            for (int attempt : new int[]{1, 2, 3}) {
                ResponseEntity<Map> response = complete(taskId, "worker-owner", attempt, "ok", "nc__case-1");

                assertThat(response.getStatusCode()).as("状态 %s，attempt %d", status, attempt)
                        .isEqualTo(HttpStatus.GONE);
                assertThat(response.getBody().get("detail")).isEqualTo(LEASE_LOST);
            }
            assertThat(statusOf(taskId)).as("410 不改状态").isEqualTo(status);
            assertThat(countResults(taskId)).isZero();
        }
    }

    @Test
    @DisplayName("租约到期：410 并按 attempt 惰性翻成 expired 或 exhausted，不写结果")
    void overdueLeaseIsFlippedLazilyByAttempt() {
        String notExhausted = claimedTask("worker-late", 2, -10, "claimed", "late__case-1");
        Map<String, Object> before = rowOf(notExhausted);

        ResponseEntity<Map> first = complete(notExhausted, "worker-late", 2, "ok", "late__case-1");

        assertThat(first.getStatusCode()).isEqualTo(HttpStatus.GONE);
        Map<String, Object> after = rowOf(notExhausted);
        assertThat(after.get("status")).isEqualTo("expired");
        assertThat(after.get("worker_id")).isEqualTo(before.get("worker_id"));
        assertThat(after.get("lease_expires_at")).isEqualTo(before.get("lease_expires_at"));
        assertThat(countResults(notExhausted)).isZero();

        String exhaustion = claimedTask("worker-late-3", 3, -10, "claimed", "late__case-2");
        ResponseEntity<Map> second = complete(exhaustion, "worker-late-3", 3, "ok", "late__case-2");

        assertThat(second.getStatusCode()).isEqualTo(HttpStatus.GONE);
        assertThat(statusOf(exhaustion)).as("attempt = 3 的到期落终态 exhausted").isEqualTo("exhausted");
        assertThat(countResults(exhaustion)).isZero();
    }

    @Test
    @DisplayName("attempt 不等于当前时不再校验结果体：结果体有问题也是 410 / 409，而不是 400")
    void attemptJudgementComesBeforeResultValidation() {
        String taskId = claimedTask("worker-owner", 2, 60, "claimed", "body__case-1");

        // 结果体缺 instance_id（本该 400），但 attempt 已失效：先判 410
        ResponseEntity<Map> stale = completeWithRawResult(taskId, "worker-owner", 1, Map.of("model_patch", "x"));
        assertThat(stale.getStatusCode()).isEqualTo(HttpStatus.GONE);
        assertThat(stale.getBody().get("detail")).isEqualTo(LEASE_LOST);

        // 结果体缺 instance_id，attempt 大于当前：先判 409
        ResponseEntity<Map> future = completeWithRawResult(taskId, "worker-owner", 3, Map.of("model_patch", "x"));
        assertThat(future.getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
        assertThat(future.getBody().get("detail")).isEqualTo(ATTEMPT_CONFLICT);
        assertThat(statusOf(taskId)).isEqualTo("claimed");
        assertThat(countResults(taskId)).isZero();
    }

    @Test
    @DisplayName("attempt 缺失 / 非整数 / 小于 1 一律 400，且不改动任何行")
    void invalidAttemptBodiesReturn400() {
        String taskId = claimedTask("worker-owner", 1, 60, "claimed", "bad__case-1");
        Map<String, Object> before = rowOf(taskId);

        Map<String, Object> missing = new LinkedHashMap<>(body("worker-owner", "ok", "bad__case-1"));
        missing.remove("attempt");
        Map<String, Object> zero = new LinkedHashMap<>(body("worker-owner", "ok", "bad__case-1"));
        zero.put("attempt", 0);
        Map<String, Object> negative = new LinkedHashMap<>(body("worker-owner", "ok", "bad__case-1"));
        negative.put("attempt", -1);
        Map<String, Object> text = new LinkedHashMap<>(body("worker-owner", "ok", "bad__case-1"));
        text.put("attempt", "1");
        Map<String, Object> decimal = new LinkedHashMap<>(body("worker-owner", "ok", "bad__case-1"));
        decimal.put("attempt", 1.5);
        Map<String, Object> nil = new LinkedHashMap<>(body("worker-owner", "ok", "bad__case-1"));
        nil.put("attempt", null);

        for (Map<String, Object> invalid : new Map[]{
                missing, zero, negative, text, decimal, nil}) {
            ResponseEntity<Map> response = complete(taskId, invalid);

            assertThat(response.getStatusCode()).as("请求体 %s", invalid).isEqualTo(HttpStatus.BAD_REQUEST);
            assertThat(response.getBody()).containsOnlyKeys("detail");
            assertThat(String.valueOf(response.getBody().get("detail"))).isNotBlank();
        }

        assertThat(rowOf(taskId)).isEqualTo(before);
        assertThat(countResults(taskId)).isZero();
    }

    // ---------- helpers ----------

    private ResponseEntity<Map> complete(String taskId, String workerId, int attempt, String status,
                                         String instanceId) {
        return complete(taskId, body(workerId, attempt, status, instanceId));
    }

    private ResponseEntity<Map> complete(String taskId, Map<String, Object> body) {
        return restTemplate.postForEntity("/api/tasks/" + taskId + "/complete", body, Map.class);
    }

    private ResponseEntity<Map> completeWithRawResult(String taskId, String workerId, int attempt,
                                                      Map<String, Object> result) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("worker_id", workerId);
        body.put("attempt", attempt);
        body.put("status", "ok");
        body.put("result", result);
        return complete(taskId, body);
    }

    private static Map<String, Object> body(String workerId, String status, String instanceId) {
        return body(workerId, 1, status, instanceId);
    }

    private static Map<String, Object> body(String workerId, int attempt, String status, String instanceId) {
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("instance_id", instanceId);
        result.put("model_patch", "patch");

        Map<String, Object> body = new LinkedHashMap<>();
        body.put("worker_id", workerId);
        body.put("attempt", attempt);
        body.put("status", status);
        body.put("result", result);
        return body;
    }

    private String taskInStatus(String status) {
        return switch (status) {
            case "pending" -> {
                String taskId = UUID.randomUUID().toString();
                TestDatasets.ensure(jdbcTemplate);
                jdbcTemplate.update(
                        "insert into task (task_id, agent_config_id, executor, payload, status, dataset_id, instance_id, experiment_id, repetition) "
                                + "values (?, ?, 'swebench_generate', cast('{}' as json), 'pending', 'test-ds', 'test-inst', '" + TestExperiments.SHARED_EXPERIMENT_ID + "', 1)",
                        taskId, newConfig());
                yield taskId;
            }
            case "expired" -> claimedTask("worker-owner", 1, 60, "expired", "nc__case-1");
            case "exhausted" -> claimedTask("worker-owner", 3, 60, "exhausted", "nc__case-1");
            default -> throw new IllegalArgumentException(status);
        };
    }

    private String claimedTask(String workerId, int attempt, int leaseOffsetSeconds, String status,
                               String instanceId) {
        String taskId = UUID.randomUUID().toString();
        TestDatasets.ensure(jdbcTemplate);
        jdbcTemplate.update(
                "insert into task (task_id, agent_config_id, executor, payload, status, attempt, "
                        + "worker_id, claimed_at, lease_expires_at, dataset_id, instance_id, experiment_id, repetition) "
                        + "values (?, ?, 'swebench_generate', ?, ?, ?, ?, now(3), "
                        + "date_add(now(3), interval ? second), 'test-ds', 'test-inst', '" + TestExperiments.SHARED_EXPERIMENT_ID + "', 1)",
                taskId, newConfig(), TestPayloads.generate(instanceId),
                status, attempt, workerId, leaseOffsetSeconds);
        return taskId;
    }

    private String newConfig() {
        String configId = UUID.randomUUID().toString();
        jdbcTemplate.update(
                "insert into agent_config (agent_config_id, name, description, config) values (?, ?, null, '{}')",
                configId, "尝试提交-" + configId.substring(0, 8));
        return configId;
    }

    private String statusOf(String taskId) {
        return jdbcTemplate.queryForObject("select status from task where task_id = ?", String.class, taskId);
    }

    private Map<String, Object> rowOf(String taskId) {
        return jdbcTemplate.queryForMap(
                "select status, attempt, worker_id, claimed_at, lease_expires_at, updated_at "
                        + "from task where task_id = ?",
                taskId);
    }

    private Map<String, Object> resultOf(String taskId) {
        return jdbcTemplate.queryForMap("select * from task_result where task_id = ?", taskId);
    }

    private int countResults(String taskId) {
        return jdbcTemplate.queryForObject(
                "select count(*) from task_result where task_id = ?", Integer.class, taskId);
    }
}
