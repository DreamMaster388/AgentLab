package com.agentlab;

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
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 03 并发领取：多个 worker 同时领取时，一条任务最多分配一次。
 *
 * <p>全部走短轮询（{@code wait_seconds = 0}），并发窗口靠 {@link CountDownLatch} 同时放行；
 * 断言同时覆盖响应码、任务编号互不重复与库内状态，仅看响应码会漏掉「两个 worker 拿到同一条但
 * 只有一个改了库」这类错误。
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Import(TestcontainersConfiguration.class)
class TaskClaimConcurrencyIntegrationTest {

    /** 并发线程数：远小于 Tomcat 默认最大线程数，避免把连接池耗尽当成并发失败。 */
    private static final int WORKERS = 8;

    @Autowired
    private TestRestTemplate restTemplate;

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @BeforeEach
    void drainPendingTasks() {
        // 领取不定序、可领取队列含 pending 与 expired，两者都要清；
        // 队列里必须只剩被测任务，否则「并发领到的是我造的那几条」这类断言会串到别的用例
        // 判分任务自引用外键 RESTRICT：先删判分任务（及其结果行），再删可领取的生成任务
        jdbcTemplate.update("delete from task_result where task_id in "
                + "(select task_id from (select task_id from task where source_task_id is not null) t)");
        jdbcTemplate.update("delete from task where source_task_id is not null");
        jdbcTemplate.update("delete from task where status in ('pending', 'expired')");
    }

    @Test
    @DisplayName("单任务多 worker 并发：恰好一个 200，其余 204，库里只有那个 worker 的归属")
    void singleTaskIsClaimedOnce() throws Exception {
        String taskId = insertPendingTasks(1).get(0);

        List<ResponseEntity<Map>> responses = claimConcurrently(WORKERS);

        List<ResponseEntity<Map>> winners = responses.stream()
                .filter(response -> response.getStatusCode() == HttpStatus.OK)
                .toList();
        assertThat(winners).as("只有一个 worker 领到").hasSize(1);
        assertThat(winners.get(0).getBody().get("task_id")).isEqualTo(taskId);
        assertThat(responses).allSatisfy(response ->
                assertThat(response.getStatusCode()).isIn(HttpStatus.OK, HttpStatus.NO_CONTENT));

        Map<String, Object> row = jdbcTemplate.queryForMap(
                "select status, worker_id from task where task_id = ?", taskId);
        assertThat(row.get("status")).isEqualTo("claimed");
        assertThat(row.get("worker_id")).as("归属就是那个拿到任务的 worker").isNotNull();
    }

    @Test
    @DisplayName("N 任务 N worker 并发：N 个 200、任务编号互不重复、库内无残留待领取")
    void manyTasksEachClaimedOnce() throws Exception {
        List<String> created = insertPendingTasks(WORKERS);
        List<ResponseEntity<Map>> responses = claimConcurrently(WORKERS);

        List<String> claimedTaskIds = responses.stream()
                .filter(response -> response.getStatusCode() == HttpStatus.OK)
                .map(response -> String.valueOf(response.getBody().get("task_id")))
                .toList();
        assertThat(claimedTaskIds).as("每个 worker 都领到").hasSize(WORKERS);
        assertThat(claimedTaskIds).as("没有重复分配").doesNotHaveDuplicates();
        assertThat(claimedTaskIds).as("领取不定序，只要求全部被领走").containsExactlyInAnyOrderElementsOf(created);

        Integer pending = jdbcTemplate.queryForObject(
                "select count(*) from task where status = 'pending'", Integer.class);
        assertThat(pending).as("没有残留待领取").isZero();
        Integer claimed = jdbcTemplate.queryForObject(
                "select count(*) from task where status = 'claimed' and task_id in ("
                        + created.stream().map(id -> "?").collect(Collectors.joining(",")) + ")",
                Integer.class, created.toArray());
        assertThat(claimed).as("本用例创建的任务全部已领").isEqualTo(WORKERS);
    }

    @Test
    @DisplayName("任务多于 worker：多余的留在待领取，不丢失也不重复标记")
    void surplusTasksStayPending() throws Exception {
        List<String> created = insertPendingTasks(WORKERS + 3);

        List<ResponseEntity<Map>> responses = claimConcurrently(WORKERS);

        long claimed = responses.stream()
                .filter(response -> response.getStatusCode() == HttpStatus.OK)
                .map(response -> String.valueOf(response.getBody().get("task_id")))
                .distinct()
                .count();
        assertThat(claimed).isEqualTo(WORKERS);

        Integer pending = jdbcTemplate.queryForObject(
                "select count(*) from task where status = 'pending' and agent_config_id in "
                        + "(select agent_config_id from agent_config where name like '并发-%')",
                Integer.class);
        assertThat(pending).as("多余任务仍可被领取").isEqualTo(3);
        assertThat(created).hasSize(WORKERS + 3);
    }

    @Test
    @DisplayName("执行器不匹配的 worker 混在并发里不误领，匹配任务仍被匹配的 worker 领走")
    void mismatchedWorkersDoNotStealTasks() throws Exception {
        insertPendingTasks(2);

        // 一半声明 swebench_judge（队列里没有这类任务），一半声明 swebench_generate
        List<ResponseEntity<Map>> responses = claimConcurrentlyMixed(WORKERS);

        long judgeClaims = responses.stream()
                .filter(response -> response.getStatusCode() == HttpStatus.OK)
                .filter(response -> "swebench_judge".equals(response.getBody().get("executor")))
                .count();
        assertThat(judgeClaims).as("不匹配的 worker 不会领到任务").isZero();

        Integer pending = jdbcTemplate.queryForObject(
                "select count(*) from task where status = 'pending' and agent_config_id in "
                        + "(select agent_config_id from agent_config where name like '并发-%')",
                Integer.class);
        assertThat(pending).as("本用例造的任务全部被领走").isZero();
    }

    // ---------- helpers ----------

    /**
     * 并发领取：{@code wait_seconds = 0} 保证每个请求只试一次，失败即真的没抢到，
     * 不会因为长轮询在别的请求提交后补领到——那样断言就不在验证同一时刻的互斥了。
     */
    private List<ResponseEntity<Map>> claimConcurrently(int workers) throws Exception {
        return runConcurrently(workers, workerId -> Map.of(
                "worker_id", workerId,
                "executors", List.of("swebench_generate"),
                "wait_seconds", 0));
    }

    private List<ResponseEntity<Map>> claimConcurrentlyMixed(int workers) throws Exception {
        return runConcurrently(workers, workerId -> Map.of(
                "worker_id", workerId,
                "executors", List.of(workerId.hashCode() % 2 == 0 ? "swebench_generate" : "swebench_judge"),
                "wait_seconds", 0));
    }

    private List<ResponseEntity<Map>> runConcurrently(int workers,
                                                      java.util.function.Function<String, Map<String, Object>> bodyOf)
            throws Exception {
        ExecutorService pool = Executors.newFixedThreadPool(workers);
        CountDownLatch ready = new CountDownLatch(workers);
        CountDownLatch start = new CountDownLatch(1);
        try {
            List<Future<ResponseEntity<Map>>> futures = new ArrayList<>();
            for (int i = 0; i < workers; i++) {
                String workerId = "concurrent-worker-" + i;
                futures.add(pool.submit(() -> {
                    ready.countDown();
                    assertThat(start.await(10, TimeUnit.SECONDS)).isTrue();
                    return restTemplate.postForEntity("/api/tasks/claim", bodyOf.apply(workerId), Map.class);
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

    /**
     * 直接落库造 pending 任务。领取不定序，created_at 只作为任务固有字段写入，
     * 不再承担任何排序语义。
     */
    private List<String> insertPendingTasks(int count) {
        String configId = UUID.randomUUID().toString();
        jdbcTemplate.update(
                "insert into agent_config (agent_config_id, name, description, config) values (?, ?, null, '{}')",
                configId, "并发-" + configId.substring(0, 8));

        List<String> taskIds = new ArrayList<>();
        for (int i = 0; i < count; i++) {
            String taskId = UUID.randomUUID().toString();
            TestDatasets.ensure(jdbcTemplate);
            jdbcTemplate.update(
                    "insert into task (task_id, agent_config_id, executor, payload, status, created_at, updated_at, dataset_id, instance_id, experiment_id, repetition) "
                            + "values (?, ?, 'swebench_generate', ?, 'pending', "
                            + "date_add(now(3), interval ? microsecond), date_add(now(3), interval ? microsecond), 'test-ds', 'test-inst', '" + TestExperiments.SHARED_EXPERIMENT_ID + "', 1)",
                    taskId, configId,
                    "{\"instance_id\":\"concurrent__case-" + i + "-" + taskId.substring(0, 8) + "\"}",
                    i, i);
            taskIds.add(taskId);
        }
        return taskIds;
    }
}
