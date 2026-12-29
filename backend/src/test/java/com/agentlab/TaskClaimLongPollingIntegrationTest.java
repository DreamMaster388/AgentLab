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

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 02 长轮询：无任务时按固定 5 秒周期在请求内反复重试，期限用尽返回 204；
 * 挂起期间插入可领任务会转为 200。
 *
 * <p>断言依赖真实等待，因此给用例留出比等待时长更宽的余量，断言「发生了等待」与
 * 「等待没超过上限」两端，而不是期望精确耗时。
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Import(TestcontainersConfiguration.class)
class TaskClaimLongPollingIntegrationTest {

    @Autowired
    private TestRestTemplate restTemplate;

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @BeforeEach
    void drainPendingTasks() {
        // 判分任务自引用外键 RESTRICT：先删判分任务（及其结果行），再删可领取的生成任务
        jdbcTemplate.update("delete from task_result where task_id in "
                + "(select task_id from (select task_id from task where source_task_id is not null) t)");
        jdbcTemplate.update("delete from task where source_task_id is not null");
        jdbcTemplate.update("delete from task where status in ('pending', 'expired')");
    }

    @Test
    @DisplayName("空队列且 wait_seconds 为 1 时，约 1 秒后才返回 204")
    void emptyQueueWaitsThenReturns204() {
        long startedAt = System.currentTimeMillis();

        ResponseEntity<Map> response = claim(capability("worker-wait-1", 1));

        long elapsed = System.currentTimeMillis() - startedAt;
        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.NO_CONTENT);
        assertThat(response.getBody()).isNull();
        assertThat(elapsed).as("确实等待了 wait_seconds").isGreaterThanOrEqualTo(900L);
        assertThat(elapsed).as("不会超过 wait_seconds 太多").isLessThan(3_000L);
    }

    @Test
    @DisplayName("挂起期间插入可领任务，请求在扫描周期内转为 200")
    void waitsUntilTaskAppears() throws Exception {
        long startedAt = System.currentTimeMillis();
        CompletableFuture<ResponseEntity<Map>> pending = CompletableFuture.supplyAsync(
                () -> claim(capability("worker-wait-hit", 30)));

        // 让请求先进入挂起，再从另一个连接插入任务
        Thread.sleep(2_000);
        String taskId = createTaskWithConfig();

        ResponseEntity<Map> response = pending.get(20, TimeUnit.SECONDS);

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(response.getBody().get("task_id")).isEqualTo(taskId);
        long elapsed = System.currentTimeMillis() - startedAt;
        assertThat(elapsed).as("在首个扫描周期内被拾取").isLessThan(9_000L);
    }

    @Test
    @DisplayName("挂起期间插入的任务执行器不匹配时继续等待，期限用尽 204，任务仍是待领取")
    void mismatchedTaskDoesNotEndWaiting() throws Exception {
        CompletableFuture<ResponseEntity<Map>> pending = CompletableFuture.supplyAsync(
                () -> claim(capability("worker-wait-mismatch", 2, "swebench_judge")));

        Thread.sleep(1_000);
        String taskId = createTaskWithConfig();

        ResponseEntity<Map> response = pending.get(15, TimeUnit.SECONDS);

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.NO_CONTENT);
        assertThat(statusOf(taskId)).as("不匹配的任务不被动过").isEqualTo("pending");
    }

    @Test
    @DisplayName("wait_seconds 为小数时按毫秒精度计算期限")
    void fractionalWaitSecondsIsHonoured() {
        long startedAt = System.currentTimeMillis();

        ResponseEntity<Map> response = claim(capability("worker-fractional", 1.5));

        long elapsed = System.currentTimeMillis() - startedAt;
        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.NO_CONTENT);
        assertThat(elapsed).isGreaterThanOrEqualTo(1_400L);
        assertThat(elapsed).isLessThan(4_000L);
    }

    @Test
    @DisplayName("请求体不合规时立即 400，不进入挂起")
    void invalidBodyFailsImmediately() {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("worker_id", "worker-invalid");
        body.put("executors", List.of());
        body.put("wait_seconds", 30);

        long startedAt = System.currentTimeMillis();

        ResponseEntity<Map> response = restTemplate.postForEntity("/api/tasks/claim", body, Map.class);

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(System.currentTimeMillis() - startedAt).isLessThan(1_000);
    }

    // ---------- helpers ----------

    private ResponseEntity<Map> claim(Map<String, Object> body) {
        return restTemplate.postForEntity("/api/tasks/claim", body, Map.class);
    }

    private static Map<String, Object> capability(String workerId, Number waitSeconds) {
        return capability(workerId, waitSeconds, "swebench_generate");
    }

    private static Map<String, Object> capability(String workerId, Number waitSeconds, String executor) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("worker_id", workerId);
        body.put("executors", List.of(executor));
        body.put("wait_seconds", waitSeconds);
        return body;
    }

    private String statusOf(String taskId) {
        return jdbcTemplate.queryForObject("select status from task where task_id = ?", String.class, taskId);
    }

    /** 直接落库造一条可领任务：本用例只关心领取行为，走管理端接口只会引入无关依赖。 */
    private String createTaskWithConfig() {
        String configId = java.util.UUID.randomUUID().toString();
        jdbcTemplate.update(
                "insert into agent_config (agent_config_id, name, description, config) values (?, ?, null, '{}')",
                configId, "长轮询-" + configId.substring(0, 8));

        String taskId = java.util.UUID.randomUUID().toString();
        TestDatasets.ensure(jdbcTemplate);
        jdbcTemplate.update(
                "insert into task (task_id, agent_config_id, executor, payload, status, dataset_id, instance_id, experiment_id, repetition) values (?, ?, 'swebench_generate', ?, 'pending', 'test-ds', 'test-inst', '" + TestExperiments.SHARED_EXPERIMENT_ID + "', 1)",
                taskId, configId, "{\"instance_id\":\"poll__case-" + taskId.substring(0, 8) + "\"}");
        return taskId;
    }
}
