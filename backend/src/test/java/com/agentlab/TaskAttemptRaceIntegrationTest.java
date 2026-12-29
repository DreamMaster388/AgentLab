package com.agentlab;

import com.agentlab.service.TaskLeaseSweeper;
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
import java.util.function.Supplier;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 并发串扰下的不变量（第 15 条场景）：过期时间刚过时心跳与扫描器同时动作、结果提交与重领
 * 并发、旧 attempt 的迟到请求与新一次领取并发、多个并发提交同一次 attempt。
 * 断言只看「库里最终是什么」与「状态与结果行是否自洽」，不看谁先谁后。
 *
 * <p>期望值来自规格：终态取值范围、{@code attempt} 数值、结果行与终态的对应关系。
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Import(TestcontainersConfiguration.class)
class TaskAttemptRaceIntegrationTest {

    private static final int THREADS = 8;

    @Autowired
    private TestRestTemplate restTemplate;

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @Autowired
    private TaskLeaseSweeper sweeper;

    /**
     * 领取会挑队列里任意一条可领取行：其它用例留下的 pending / expired 行会让「我造的这条被领到」
     * 失效，因此先清空可领取行（已领与终态的行保留以便追溯）。
     */
    @BeforeEach
    void drainClaimableTasks() {
        // 判分任务自引用外键 RESTRICT：先删判分任务（及其结果行），再删可领取的生成任务
        jdbcTemplate.update("delete from task_result where task_id in "
                + "(select task_id from (select task_id from task where source_task_id is not null) t)");
        jdbcTemplate.update("delete from task where source_task_id is not null");
        jdbcTemplate.update("delete from task where status in ('pending', 'expired')");
    }

    @Test
    @DisplayName("attempt = 3 的过期行：心跳与扫描器并发，最终必是 exhausted，不会被续回去")
    void heartbeatRacingSweeperOnThirdAttemptEndsExhausted() throws Exception {
        String taskId = claimedTask("worker-race", 3, -10, "claimed", "race__case-1");

        List<Object> results = runConcurrently(
                () -> heartbeat(taskId, "worker-race", 3),
                () -> sweeper.sweepOnce());

        assertThat(statusOf(taskId)).as("两条路径都写终态 exhausted").isEqualTo("exhausted");
        assertThat(attemptOf(taskId)).isEqualTo(3);
        assertThat(remainingSeconds(taskId)).as("租约没有被续回去").isNegative();
        assertThat(results).hasSize(2);
    }

    @Test
    @DisplayName("attempt = 2 的过期行：心跳与扫描器并发，最终是 expired 且可被重领")
    void heartbeatRacingSweeperOnSecondAttemptEndsExpired() throws Exception {
        String taskId = claimedTask("worker-race2", 2, -10, "claimed", "race__case-2");

        runConcurrently(
                () -> heartbeat(taskId, "worker-race2", 2),
                () -> sweeper.sweepOnce());

        assertThat(statusOf(taskId)).isEqualTo("expired");
        assertThat(attemptOf(taskId)).isEqualTo(2);
        assertThat(remainingSeconds(taskId)).isNegative();
    }

    @Test
    @DisplayName("旧 attempt 的迟到提交与新一次领取并发：旧提交一律 410，结果表始终为空")
    void staleCompleteRacingReclaimNeverStoresResult() throws Exception {
        String taskId = claimedTask("worker-old", 1, 60, "expired", "race__case-3");
        Map<String, Object> completeBody = completeBody("worker-old", 1, "ok", "race__case-3");
        Map<String, Object> claimBody = claimBody("worker-new");

        List<Object> results = runConcurrently(
                () -> restTemplate.postForEntity("/api/tasks/" + taskId + "/complete", completeBody, Map.class),
                () -> restTemplate.postForEntity("/api/tasks/claim", claimBody, Map.class));

        assertThat(((ResponseEntity<Map>) results.get(0)).getStatusCode())
                .as("旧 attempt 的提交一律 410").isEqualTo(HttpStatus.GONE);
        // SKIP LOCKED 下重领可能撞上提交持有的行锁而返回 204，两种结果都合法；
        // 无论哪种，结果表都必须是空的，attempt 与状态必须自洽
        String status = statusOf(taskId);
        assertThat(status).isIn("expired", "claimed");
        if ("claimed".equals(status)) {
            assertThat(attemptOf(taskId)).isEqualTo(2);
            assertThat(ownerOf(taskId)).isEqualTo("worker-new");
        } else {
            assertThat(attemptOf(taskId)).isEqualTo(1);
        }
        assertThat(countResults(taskId)).as("旧 attempt 的结果一行也不写").isZero();
    }

    @Test
    @DisplayName("旧 attempt 的迟到心跳与重领并发：租约绝不被旧 attempt 延长，重领成功则被新 attempt 持有")
    void staleHeartbeatRacingReclaimDoesNotExtendLease() throws Exception {
        String taskId = claimedTask("worker-old", 1, 60, "expired", "race__case-4");
        Map<String, Object> leaseBefore = rowOf(taskId);
        Map<String, Object> heartbeatBody = heartbeatBody("worker-old", 1);
        Map<String, Object> claimBody = claimBody("worker-new");

        List<Object> results = runConcurrently(
                () -> restTemplate.postForEntity("/api/tasks/" + taskId + "/heartbeat", heartbeatBody, Map.class),
                () -> restTemplate.postForEntity("/api/tasks/claim", claimBody, Map.class));

        ResponseEntity<Map> heartbeatResponse = (ResponseEntity<Map>) results.get(0);
        assertThat(heartbeatResponse.getStatusCode()).as("旧 attempt 的心跳一律 410").isEqualTo(HttpStatus.GONE);

        // SKIP LOCKED 下重领可能撞上心跳持有的行锁而返回 204，两种结果都合法；
        // 无论哪种，租约都不能被旧 attempt 延长，attempt 也不能回到 1
        String status = statusOf(taskId);
        assertThat(status).isIn("expired", "claimed");
        assertThat(attemptOf(taskId)).isIn(1, 2);
        if ("claimed".equals(status)) {
            assertThat(attemptOf(taskId)).isEqualTo(2);
            assertThat(ownerOf(taskId)).isEqualTo("worker-new");
        } else {
            assertThat(attemptOf(taskId)).isEqualTo(1);
            assertThat(leaseOf(taskId)).as("旧 attempt 的请求不改租约").isEqualTo(leaseBefore.get("lease_expires_at"));
        }
    }

    @Test
    @DisplayName("同一次 attempt 的多个并发提交：只落一条结果，终态与请求一致")
    void concurrentCompletesOnSameAttemptStoreOneResult() throws Exception {
        String taskId = claimedTask("worker-dup", 2, 60, "claimed", "race__case-5");
        Map<String, Object> body = completeBody("worker-dup", 2, "ok", "race__case-5");

        List<Object> results = runConcurrentlyN(THREADS,
                () -> restTemplate.postForEntity("/api/tasks/" + taskId + "/complete", body, Map.class));

        long okCount = results.stream()
                .map(ResponseEntity.class::cast)
                .filter(r -> r.getStatusCode() == HttpStatus.OK)
                .count();
        assertThat(okCount).as("至少一个 200，其余同 attempt 同 worker 的请求幂等").isEqualTo(THREADS);
        assertThat(countResults(taskId)).isEqualTo(1);
        assertThat(statusOf(taskId)).isEqualTo("succeeded");
    }

    @Test
    @DisplayName("提交与扫描器并发在 attempt = 2 上：终态唯一，终态与结果行是否存在的对应关系自洽")
    void completeRacingSweeperKeepsStateAndResultConsistent() throws Exception {
        for (int round = 0; round < 3; round++) {
            String taskId = claimedTask("worker-sweep", 2, -10, "claimed", "race__case-6");
            Map<String, Object> body = completeBody("worker-sweep", 2, "ok", "race__case-6");

            runConcurrently(
                    () -> restTemplate.postForEntity("/api/tasks/" + taskId + "/complete", body, Map.class),
                    () -> sweeper.sweepOnce());

            String status = statusOf(taskId);
            assertThat(status).as("终态只能落在 expired 或 succeeded 之一").isIn("expired", "succeeded");
            if ("expired".equals(status)) {
                assertThat(countResults(taskId)).as("过期任务不保存结果").isZero();
                assertThat(attemptOf(taskId)).as("结果未写入，attempt 不变").isEqualTo(2);
            } else {
                assertThat(countResults(taskId)).as("成功任务恰好一条结果").isEqualTo(1);
                assertThat(attemptOf(taskId)).as("完成不改变 attempt").isEqualTo(2);
            }
        }
    }

    @Test
    @DisplayName("过期重领与心跳并发在仍 claimed 的行上不可能同时成功：attempt 只增一次")
    void singleReclaimPerExpiredRowUnderContention() throws Exception {
        String taskId = claimedTask("worker-old", 1, 60, "expired", "race__case-7");
        Map<String, Object> claimBody = claimBody("worker-new");

        List<Object> results = runConcurrentlyN(THREADS,
                () -> restTemplate.postForEntity("/api/tasks/claim", claimBody, Map.class));

        long claimedCount = results.stream()
                .map(ResponseEntity.class::cast)
                .filter(r -> r.getStatusCode() == HttpStatus.OK)
                .count();
        assertThat(claimedCount).as("同一条过期任务只被重领一次").isEqualTo(1);
        assertThat(attemptOf(taskId)).isEqualTo(2);
    }

    // ---------- helpers ----------

    /** 两个动作同时起跑，返回两者的结果。 */
    private List<Object> runConcurrently(Supplier<?> first, Supplier<?> second) throws Exception {
        List<Supplier<?>> actions = new ArrayList<>();
        actions.add(first);
        actions.add(second);
        return runConcurrentlyN(actions);
    }

    /** N 个动作同时起跑。并发窗口靠 latch 放行，避免「串行执行也能通过」的假阳性。 */
    private List<Object> runConcurrentlyN(int n, Supplier<?> action) throws Exception {
        List<Supplier<?>> actions = new ArrayList<>();
        for (int i = 0; i < n; i++) {
            actions.add(action);
        }
        return runConcurrentlyN(actions);
    }

    private List<Object> runConcurrentlyN(List<Supplier<?>> actions) throws Exception {
        int n = actions.size();
        ExecutorService pool = Executors.newFixedThreadPool(n);
        CountDownLatch ready = new CountDownLatch(n);
        CountDownLatch start = new CountDownLatch(1);
        try {
            List<Future<Object>> futures = new ArrayList<>();
            for (Supplier<?> action : actions) {
                futures.add(pool.submit(() -> {
                    ready.countDown();
                    assertThat(start.await(10, TimeUnit.SECONDS)).isTrue();
                    return action.get();
                }));
            }
            assertThat(ready.await(10, TimeUnit.SECONDS)).isTrue();
            start.countDown();

            List<Object> results = new ArrayList<>();
            for (Future<Object> future : futures) {
                results.add(future.get(30, TimeUnit.SECONDS));
            }
            return results;
        } finally {
            pool.shutdownNow();
        }
    }

    private ResponseEntity<Map> heartbeat(String taskId, String workerId, int attempt) {
        return restTemplate.postForEntity(
                "/api/tasks/" + taskId + "/heartbeat", heartbeatBody(workerId, attempt), Map.class);
    }

    private static Map<String, Object> heartbeatBody(String workerId, int attempt) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("worker_id", workerId);
        body.put("attempt", attempt);
        return body;
    }

    private static Map<String, Object> claimBody(String workerId) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("worker_id", workerId);
        body.put("executors", List.of("swebench_generate"));
        body.put("wait_seconds", 0);
        return body;
    }

    private static Map<String, Object> completeBody(String workerId, int attempt, String status,
                                                    String instanceId) {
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

    private String claimedTask(String workerId, int attempt, int leaseOffsetSeconds, String status,
                               String instanceId) {
        String configId = UUID.randomUUID().toString();
        jdbcTemplate.update(
                "insert into agent_config (agent_config_id, name, description, config) values (?, ?, null, '{}')",
                configId, "尝试并发-" + configId.substring(0, 8));

        String taskId = UUID.randomUUID().toString();
        TestDatasets.ensure(jdbcTemplate);
        jdbcTemplate.update(
                "insert into task (task_id, agent_config_id, executor, payload, status, attempt, "
                        + "worker_id, claimed_at, lease_expires_at, dataset_id, instance_id, experiment_id, repetition) "
                        + "values (?, ?, 'swebench_generate', ?, ?, ?, ?, now(3), "
                        + "date_add(now(3), interval ? second), 'test-ds', 'test-inst', '" + TestExperiments.SHARED_EXPERIMENT_ID + "', 1)",
                taskId, configId, TestPayloads.generate(instanceId),
                status, attempt, workerId, leaseOffsetSeconds);
        return taskId;
    }

    private String statusOf(String taskId) {
        return jdbcTemplate.queryForObject("select status from task where task_id = ?", String.class, taskId);
    }

    private int attemptOf(String taskId) {
        return jdbcTemplate.queryForObject("select attempt from task where task_id = ?", Integer.class, taskId);
    }

    private String ownerOf(String taskId) {
        return jdbcTemplate.queryForObject("select worker_id from task where task_id = ?", String.class, taskId);
    }

    private Map<String, Object> rowOf(String taskId) {
        return jdbcTemplate.queryForMap(
                "select status, attempt, worker_id, claimed_at, lease_expires_at from task where task_id = ?",
                taskId);
    }

    private Object leaseOf(String taskId) {
        return jdbcTemplate.queryForObject(
                "select lease_expires_at from task where task_id = ?", Object.class, taskId);
    }

    private double remainingSeconds(String taskId) {
        return jdbcTemplate.queryForObject(
                "select timestampdiff(microsecond, now(3), lease_expires_at) / 1000000 "
                        + "from task where task_id = ?",
                Double.class, taskId);
    }

    private int countResults(String taskId) {
        return jdbcTemplate.queryForObject(
                "select count(*) from task_result where task_id = ?", Integer.class, taskId);
    }
}
