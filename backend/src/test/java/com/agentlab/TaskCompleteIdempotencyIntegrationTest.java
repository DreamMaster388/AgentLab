package com.agentlab;

import com.agentlab.service.TaskLeaseSweeper;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.context.annotation.Import;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 03 幂等与并发一致性：同 worker 重复提交 200 且库里任何行不变（含 {@code updated_at}）、
 * 不比对请求体内容；多个并发 complete 只落一份；与过期扫描竞争时终态唯一；写入失败整事务
 * 回滚；503 之后仍可重试。
 *
 * <p>期望值来自规格：状态码、行数、行内容逐字段与第一次提交对照，不由被测代码推导。
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Import(TestcontainersConfiguration.class)
class TaskCompleteIdempotencyIntegrationTest {

    /** 并发线程数：远小于 Tomcat 默认最大线程数，避免把连接池耗尽当成并发失败。 */
    private static final int THREADS = 8;

    @Autowired
    private TestRestTemplate restTemplate;

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @Autowired
    private TaskLeaseSweeper sweeper;

    @Test
    @DisplayName("同 worker 重复提交相同内容：200，结果行与 task.updated_at 都不变")
    void duplicateSubmissionIsNoop() {
        String taskId = claimedTask("worker-dup", "dup__case-1", 60);
        Map<String, Object> firstBody = okBody("worker-dup", "dup__case-1", "first patch");
        assertThat(complete(taskId, firstBody).getStatusCode()).isEqualTo(HttpStatus.OK);
        Map<String, Object> resultBefore = resultOf(taskId);
        Map<String, Object> taskBefore = taskRowOf(taskId);

        ResponseEntity<Map> response = complete(taskId, firstBody);

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(response.getBody()).containsOnlyKeys("accepted");
        assertThat(resultOf(taskId)).isEqualTo(resultBefore);
        assertThat(resultOf(taskId).get("completed_at")).isEqualTo(resultBefore.get("completed_at"));
        assertThat(taskRowOf(taskId).get("updated_at"))
                .as("幂等重复提交不刷 updated_at")
                .isEqualTo(taskBefore.get("updated_at"));
        assertThat(countResults(taskId)).isEqualTo(1);
    }

    @Test
    @DisplayName("同 worker 重复提交不同内容：200 且不覆盖第一次结果，不比对内容")
    void duplicateWithDifferentContentKeepsFirstResult() {
        String taskId = claimedTask("worker-dup2", "dup__case-2", 60);
        complete(taskId, okBody("worker-dup2", "dup__case-2", "first patch"));
        Map<String, Object> firstResult = resultOf(taskId);

        Map<String, Object> secondBody = okBody("worker-dup2", "dup__case-2", "second patch");
        secondBody.put("steps", 999);
        secondBody.put("error", "");
        ResponseEntity<Map> response = complete(taskId, secondBody);

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(resultOf(taskId)).isEqualTo(firstResult);
        assertThat(resultOf(taskId).get("model_patch")).isEqualTo("first patch");
        assertThat(countResults(taskId)).isEqualTo(1);
    }

    @Test
    @DisplayName("同 worker 对已完成任务重复提交不同的 status（error 版）仍 200 且不覆盖")
    void duplicateWithDifferentStatusKeepsFirstResult() {
        String taskId = claimedTask("worker-dup3", "dup__case-3", 60);
        complete(taskId, okBody("worker-dup3", "dup__case-3", "first patch"));
        Map<String, Object> firstResult = resultOf(taskId);

        ResponseEntity<Map> response = complete(taskId, errorBody("worker-dup3", "dup__case-3", "boom"));

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(statusOf(taskId)).as("任务状态仍是第一次的 succeeded").isEqualTo("succeeded");
        assertThat(resultOf(taskId)).isEqualTo(firstResult);
        assertThat(resultOf(taskId).get("error")).isNull();
    }

    @Test
    @DisplayName("服务重启后重复提交仍幂等：已完成状态与结果只从数据库读出，不依赖进程内记录")
    void duplicateAfterRestartIsStillIdempotent() {
        // 直接造出「另一个进程早已完成」的库状态：本进程从未见过这次提交，
        // 若幂等依赖进程内记录，下面这次提交就会变成第二次写入
        String taskId = claimedTask("worker-restart", "restart__case-1", 60);
        jdbcTemplate.update("update task set status = 'succeeded' where task_id = ?", taskId);
        jdbcTemplate.update(
                "insert into task_result (task_id, instance_id, model_patch, error, steps, tokens, "
                        + "total_cost, duration_seconds, completed_at) "
                        + "values (?, 'restart__case-1', 'first patch', null, 30, 260981, 0.0759, 92.305, now(3))",
                taskId);
        Map<String, Object> firstResult = resultOf(taskId);

        ResponseEntity<Map> response = complete(taskId, okBody("worker-restart", "restart__case-1", "again"));

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(response.getBody()).containsOnlyKeys("accepted");
        assertThat(resultOf(taskId)).isEqualTo(firstResult);
        assertThat(countResults(taskId)).isEqualTo(1);
    }

    @Test
    @DisplayName("同 worker 已完成任务重复提交不同 instance_id：200 且不覆盖第一次结果")
    void duplicateWithDifferentInstanceIdIsStillIdempotent() {
        String taskId = claimedTask("worker-dup4", "dup__case-4", 60);
        complete(taskId, okBody("worker-dup4", "dup__case-4", "first patch"));
        Map<String, Object> firstResult = resultOf(taskId);

        ResponseEntity<Map> response = complete(taskId, okBody("worker-dup4", "wrong__case-99", "second"));

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(response.getBody()).containsOnlyKeys("accepted");
        assertThat(response.getBody().get("accepted")).isEqualTo(true);
        assertThat(resultOf(taskId)).isEqualTo(firstResult);
    }

    @Test
    @DisplayName("多个并发 complete 同一任务：只保存一份结果，任务终态与该结果一致")
    void concurrentCompletesStoreExactlyOneResult() throws Exception {
        String taskId = claimedTask("worker-race", "race__case-1", 60);

        List<ResponseEntity<Map>> responses = completeConcurrently(taskId, "worker-race", "race__case-1");

        long okCount = responses.stream().filter(r -> r.getStatusCode() == HttpStatus.OK).count();
        assertThat(okCount).as("至少一个 200；同 worker 的其余请求幂等 200").isGreaterThanOrEqualTo(1);
        assertThat(responses).allSatisfy(response ->
                assertThat(response.getStatusCode()).isIn(HttpStatus.OK, HttpStatus.CONFLICT, HttpStatus.GONE));
        assertThat(countResults(taskId)).as("结果表恰好一条").isEqualTo(1);
        String status = statusOf(taskId);
        assertThat(status).isIn("succeeded", "failed");
    }

    @Test
    @DisplayName("complete 与过期扫描竞争：终态唯一，终态与结果表是否存在的对应关系一致")
    void completeRacingSweeperLeavesUniqueConsistentTerminalState() throws Exception {
        String taskId = claimedTask("worker-sweep", "sweep__case-1", -10);

        CountDownLatch start = new CountDownLatch(1);
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            Future<ResponseEntity<Map>> completeFuture = pool.submit(() -> {
                start.await(10, TimeUnit.SECONDS);
                return complete(taskId, okBody("worker-sweep", "sweep__case-1", "patch"));
            });
            Future<Integer> sweepFuture = pool.submit(() -> {
                start.await(10, TimeUnit.SECONDS);
                return sweeper.sweepOnce();
            });
            start.countDown();
            completeFuture.get(30, TimeUnit.SECONDS);
            sweepFuture.get(30, TimeUnit.SECONDS);
        } finally {
            pool.shutdownNow();
        }

        String status = statusOf(taskId);
        int results = countResults(taskId);
        assertThat(status).as("终态唯一地落在过期或成功之一").isIn("expired", "succeeded");
        if ("expired".equals(status)) {
            assertThat(results).as("过期任务没有结果行").isZero();
        } else {
            assertThat(results).as("成功任务有且仅有一条结果行").isEqualTo(1);
        }
    }

    @Test
    @DisplayName("结果写入失败时整个事务回滚：任务状态与归属都不变，没有结果行")
    void writeFailureRollsBackWholeTransaction() {
        String taskId = claimedTask("worker-rollback", "rollback__case-1", 60);
        // 预先塞一条同主键结果行，让本次插入撞主键失败；同时把任务状态仍是 claimed
        jdbcTemplate.update(
                "insert into task_result (task_id, instance_id, model_patch, error, steps, tokens, "
                        + "total_cost, duration_seconds, completed_at) "
                        + "values (?, 'rollback__case-1', 'pre', null, 1, 1, 1, 1, now(3))",
                taskId);
        Map<String, Object> taskBefore = taskRowOf(taskId);

        ResponseEntity<Map> response = complete(taskId, okBody("worker-rollback", "rollback__case-1", "new"));

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.SERVICE_UNAVAILABLE);
        assertThat(response.getBody()).containsOnlyKeys("detail");
        assertThat(taskRowOf(taskId)).isEqualTo(taskBefore);
        assertThat(resultOf(taskId).get("model_patch")).as("原有结果行不被改动").isEqualTo("pre");
    }

    // ---------- helpers ----------

    private List<ResponseEntity<Map>> completeConcurrently(String taskId, String workerId, String instanceId)
            throws Exception {
        ExecutorService pool = Executors.newFixedThreadPool(THREADS);
        CountDownLatch ready = new CountDownLatch(THREADS);
        CountDownLatch start = new CountDownLatch(1);
        try {
            List<Future<ResponseEntity<Map>>> futures = new ArrayList<>();
            for (int i = 0; i < THREADS; i++) {
                futures.add(pool.submit(() -> {
                    ready.countDown();
                    assertThat(start.await(10, TimeUnit.SECONDS)).isTrue();
                    return complete(taskId, okBody(workerId, instanceId, "patch"));
                }));
            }
            assertThat(ready.await(10, TimeUnit.SECONDS)).isTrue();
            start.countDown();
            List<ResponseEntity<Map>> responses = new ArrayList<>();
            for (Future<ResponseEntity<Map>> future : futures) {
                responses.add(future.get(30, TimeUnit.SECONDS));
            }
            return responses;
        } finally {
            pool.shutdownNow();
        }
    }

    private ResponseEntity<Map> complete(String taskId, Map<String, Object> body) {
        return restTemplate.postForEntity("/api/tasks/" + taskId + "/complete", body, Map.class);
    }

    private static Map<String, Object> okBody(String workerId, String instanceId, String modelPatch) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("worker_id", workerId);
        body.put("status", "ok");
        body.put("instance_id", instanceId);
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

    private String claimedTask(String workerId, String instanceId, int leaseOffsetSeconds) {
        String configId = UUID.randomUUID().toString();
        jdbcTemplate.update(
                "insert into agent_config (agent_config_id, name, description, config) values (?, ?, null, '{}')",
                configId, "幂等-" + configId.substring(0, 8));

        String taskId = UUID.randomUUID().toString();
        jdbcTemplate.update(
                "insert into task (task_id, agent_config_id, executor, payload, status, "
                        + "worker_id, claimed_at, lease_expires_at) "
                        + "values (?, ?, 'swebench_generate', ?, 'claimed', ?, now(3), "
                        + "date_add(now(3), interval ? second))",
                taskId, configId, "{\"instance_id\":\"" + instanceId + "\"}", workerId, leaseOffsetSeconds);
        return taskId;
    }

    private String statusOf(String taskId) {
        return jdbcTemplate.queryForObject("select status from task where task_id = ?", String.class, taskId);
    }

    private Map<String, Object> taskRowOf(String taskId) {
        return jdbcTemplate.queryForMap(
                "select status, worker_id, claimed_at, lease_expires_at, updated_at from task where task_id = ?",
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
