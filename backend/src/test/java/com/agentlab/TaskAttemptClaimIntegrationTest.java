package com.agentlab;

import com.agentlab.mapper.TaskMapper;
import com.agentlab.service.TaskLeaseSweeper;
import org.apache.ibatis.session.SqlSessionFactory;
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

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 不变量 1「一次成功领取对应一个唯一的 attempt」与重新入队链路：
 * {@code pending → claimed(1) → expired → claimed(2) → expired → claimed(3) → 到期 → exhausted}；
 * 领取对 {@code expired} 行开放，对上一次领它的 worker 同样开放；{@code exhausted} 永远领不到；
 * 并发领取同一条过期任务只有一个人成功、且 {@code attempt} 恰好加一。
 *
 * <p>期望值来自规格字面量：状态、attempt 数值、HTTP 状态码，不由被测代码推导。
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Import(TestcontainersConfiguration.class)
class TaskAttemptClaimIntegrationTest {

    private static final int WORKERS = 8;

    @Autowired
    private TestRestTemplate restTemplate;

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @Autowired
    private TaskLeaseSweeper sweeper;

    @Autowired
    private SqlSessionFactory sqlSessionFactory;

    @BeforeEach
    void drainClaimableTasks() {
        // 判分任务自引用外键 RESTRICT：先删判分任务（及其结果行），再删可领取的生成任务
        jdbcTemplate.update("delete from task_result where task_id in "
                + "(select task_id from (select task_id from task where source_task_id is not null) t)");
        jdbcTemplate.update("delete from task where source_task_id is not null");
        jdbcTemplate.update("delete from task where status in ('pending', 'expired')");
    }

    @Test
    @DisplayName("新建任务 attempt 为 0；每次领取把 attempt 加一，重领走 expired")
    void claimIncrementsAttemptAcrossRequeues() {
        String taskId = createTask("requeue");

        assertThat(attemptOf(taskId)).isZero();
        assertThat(statusOf(taskId)).isEqualTo("pending");

        // 第一次领取：attempt 1
        assertThat(claimOnce("worker-a")).extracting("task_id", "attempt").containsExactly(taskId, 1);
        assertThat(attemptOf(taskId)).isEqualTo(1);
        assertThat(statusOf(taskId)).isEqualTo("claimed");

        // 租约到期 → expired → 立即重领：attempt 2
        expire(taskId);
        assertThat(statusOf(taskId)).isEqualTo("expired");
        assertThat(claimOnce("worker-b")).extracting("task_id", "attempt").containsExactly(taskId, 2);
        assertThat(attemptOf(taskId)).isEqualTo(2);

        // 再到期再领：attempt 3
        expire(taskId);
        assertThat(statusOf(taskId)).isEqualTo("expired");
        assertThat(claimOnce("worker-a")).extracting("task_id", "attempt").containsExactly(taskId, 3);
        assertThat(attemptOf(taskId)).isEqualTo(3);
    }

    @Test
    @DisplayName("attempt = 3 的租约到期落终态 exhausted，不是 expired 也不是 failed")
    void thirdAttemptExpiryLandsExhausted() {
        String taskId = createTask("exhaust");
        claimToAttempt(taskId, 3);

        expire(taskId);

        assertThat(statusOf(taskId)).isEqualTo("exhausted");
        assertThat(attemptOf(taskId)).as("attempt 不再增长").isEqualTo(3);
        assertThat(countResults(taskId)).as("exhausted 与 failed 不同：不落结果行").isZero();
        assertThat(ownerOf(taskId)).as("归属三列保留").isNotBlank();
    }

    @Test
    @DisplayName("exhausted 永远领不到：短轮询返回 204 且行不变")
    void exhaustedTaskIsNeverClaimed() {
        String taskId = createTask("no-reclaim");
        claimToAttempt(taskId, 3);
        expire(taskId);
        assertThat(statusOf(taskId)).isEqualTo("exhausted");

        ResponseEntity<Map> response = claim("worker-any");

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.NO_CONTENT);
        assertThat(statusOf(taskId)).isEqualTo("exhausted");
        assertThat(attemptOf(taskId)).isEqualTo(3);
    }

    @Test
    @DisplayName("expired 行对上一次领它的那个 worker 同样开放（不做 worker 回避）")
    void expiredTaskIsClaimableByTheSameWorker() {
        String taskId = createTask("same-worker");
        assertThat(claimOnce("worker-repeat").get("task_id")).isEqualTo(taskId);
        expire(taskId);

        Map<String, Object> envelope = claimOnce("worker-repeat");

        assertThat(envelope.get("task_id")).isEqualTo(taskId);
        assertThat(envelope.get("attempt")).isEqualTo(2);
        assertThat(ownerOf(taskId)).isEqualTo("worker-repeat");
    }

    @Test
    @DisplayName("expired 行不按创建时间排：新任务与过期任务都在队列里，两条都能被领走")
    void expiredAndPendingShareTheQueueWithoutOrdering() {
        String expiredId = createTask("old-then-expired");
        claimOnce("worker-x");
        expire(expiredId);
        String freshId = createTask("fresh");

        List<String> claimedIds = new ArrayList<>();
        for (int i = 0; i < 2; i++) {
            claimedIds.add(String.valueOf(claimOnce("worker-y" + i).get("task_id")));
        }

        assertThat(claimedIds).containsExactlyInAnyOrder(expiredId, freshId);
        assertThat(statusOf(expiredId)).isEqualTo("claimed");
        assertThat(attemptOf(expiredId)).isEqualTo(2);
        assertThat(attemptOf(freshId)).isEqualTo(1);
    }

    @Test
    @DisplayName("并发领取同一条 expired 任务：恰好一个 200，attempt 恰好加一，归属是赢家")
    void concurrentClaimOnExpiredTaskGrantsOneAttempt() throws Exception {
        String taskId = createTask("race-expired");
        claimOnce("worker-initial");
        expire(taskId);

        List<ResponseEntity<Map>> responses = claimConcurrently(WORKERS);

        List<ResponseEntity<Map>> winners = responses.stream()
                .filter(r -> r.getStatusCode() == HttpStatus.OK)
                .toList();
        assertThat(winners).as("同一条过期任务只被重领一次").hasSize(1);
        assertThat(winners.get(0).getBody().get("task_id")).isEqualTo(taskId);
        assertThat(winners.get(0).getBody().get("attempt")).isEqualTo(2);
        assertThat(attemptOf(taskId)).isEqualTo(2);
        assertThat(statusOf(taskId)).isEqualTo("claimed");
    }

    @Test
    @DisplayName("并发领取时 attempt 不跳号：每条任务的 attempt 都是 1")
    void concurrentClaimsNeverSkipAttempts() throws Exception {
        List<String> created = new ArrayList<>();
        for (int i = 0; i < WORKERS; i++) {
            created.add(createTask("fresh-race-" + i));
        }

        List<ResponseEntity<Map>> responses = claimConcurrently(WORKERS);

        assertThat(responses).allSatisfy(r -> {
            assertThat(r.getStatusCode()).isEqualTo(HttpStatus.OK);
            assertThat(r.getBody().get("attempt")).isEqualTo(1);
        });
        for (String taskId : created) {
            assertThat(attemptOf(taskId)).as("任务 %s 的 attempt", taskId).isEqualTo(1);
        }
    }

    @Test
    @DisplayName("领取语句按状态等值命中时走覆盖索引扫描，不会退化成全索引扫描")
    void claimQueryStillUsesCoveringIndex() {
        createTask("plan");
        String statementId = TaskMapper.class.getName() + ".selectClaimableIdForUpdate";
        for (String status : List.of("pending", "expired")) {
            for (String executor : List.of("swebench_generate", "swebench_judge")) {
                String sql = sqlSessionFactory.getConfiguration()
                        .getMappedStatement(statementId)
                        .getBoundSql(Map.of("executors", List.of(executor), "status", status))
                        .getSql();

                List<Map<String, Object>> plan = jdbcTemplate.queryForList(
                        "explain " + sql, status, executor);

                assertThat(plan).as("状态 %s，执行器 %s", status, executor).hasSize(1);
                assertThat(plan).allSatisfy(row -> {
                    assertThat(String.valueOf(row.get("key"))).isEqualTo("idx_task_queue");
                    assertThat(String.valueOf(row.get("type"))).isNotEqualTo("index");
                    assertThat(String.valueOf(row.get("Extra"))).contains("Using index");
                });
            }
        }
    }

    // ---------- helpers ----------

    /** 把任务的租约定到过去，并触发一次扫描让它离开 claimed。 */
    private void expire(String taskId) {
        jdbcTemplate.update(
                "update task set lease_expires_at = date_sub(now(3), interval 10 second) where task_id = ?",
                taskId);
        sweeper.sweepOnce();
    }

    /** 把任务一路领到目标 attempt：每次先领、再让它过期（不到上限时落 expired 可继续领）。 */
    private void claimToAttempt(String taskId, int targetAttempt) {
        for (int i = 1; i <= targetAttempt; i++) {
            Map<String, Object> envelope = claimOnce("worker-chain-" + i);
            assertThat(envelope.get("task_id")).isEqualTo(taskId);
            assertThat(envelope.get("attempt")).isEqualTo(i);
            if (i < targetAttempt) {
                expire(taskId);
                assertThat(statusOf(taskId)).isEqualTo("expired");
            }
        }
    }

    /**
     * 短轮询领一次，要求命中：本类每条用例都由 {@link #drainClaimableTasks} 清空可领取行并
     * 只造一条任务，因此只要队列里有可领任务就一定是被测那条。
     */
    @SuppressWarnings("unchecked")
    private Map<String, Object> claimOnce(String workerId) {
        ResponseEntity<Map> response = claim(workerId);
        assertThat(response.getStatusCode()).as("worker %s 应领到任务", workerId).isEqualTo(HttpStatus.OK);
        return response.getBody();
    }

    private ResponseEntity<Map> claim(String workerId) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("worker_id", workerId);
        body.put("executors", List.of("swebench_generate"));
        body.put("wait_seconds", 0);
        return restTemplate.postForEntity("/api/tasks/claim", body, Map.class);
    }

    private List<ResponseEntity<Map>> claimConcurrently(int workers) throws Exception {
        ExecutorService pool = Executors.newFixedThreadPool(workers);
        CountDownLatch ready = new CountDownLatch(workers);
        CountDownLatch start = new CountDownLatch(1);
        try {
            List<Future<ResponseEntity<Map>>> futures = new ArrayList<>();
            for (int i = 0; i < workers; i++) {
                String workerId = "concurrent-attempt-worker-" + i;
                futures.add(pool.submit(() -> {
                    ready.countDown();
                    assertThat(start.await(10, TimeUnit.SECONDS)).isTrue();
                    return claim(workerId);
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

    private String createTask(String tag) {
        String configId = UUID.randomUUID().toString();
        jdbcTemplate.update(
                "insert into agent_config (agent_config_id, name, description, config) values (?, ?, null, '{}')",
                configId, "尝试领取-" + configId.substring(0, 8));

        String taskId = UUID.randomUUID().toString();
        TestDatasets.ensure(jdbcTemplate);
        jdbcTemplate.update(
                "insert into task (task_id, agent_config_id, executor, payload, status, dataset_id, instance_id, experiment_id, repetition) "
                        + "values (?, ?, 'swebench_generate', ?, 'pending', 'test-ds', 'test-inst', '" + TestExperiments.SHARED_EXPERIMENT_ID + "', 1)",
                taskId, configId,
                "{\"instance_id\":\"attempt__" + tag + "-" + taskId.substring(0, 8) + "\"}");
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

    private int countResults(String taskId) {
        return jdbcTemplate.queryForObject(
                "select count(*) from task_result where task_id = ?", Integer.class, taskId);
    }
}
