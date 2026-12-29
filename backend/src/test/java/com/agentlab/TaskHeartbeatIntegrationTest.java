package com.agentlab;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.context.annotation.Import;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 01 续租一条自己的任务：命中返回 200 与裸对象 {@code {lease_seconds}}、
 * 到期时刻被推后而领取时刻不变、可反复续租；请求体不合规 400；
 * 任务不存在 404；归属不符 409；错误体只含 detail。
 *
 * <p>请求体必须带 {@code attempt}：本类里任务一律处于 {@code attempt = 1}，
 * {@code attempt} 的完整判定矩阵见 {@code TaskAttemptHeartbeatIntegrationTest}。
 *
 * <p>期望值来自契约与规格：响应只有一个键、租约默认 60，不由被测代码推导。
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Import(TestcontainersConfiguration.class)
class TaskHeartbeatIntegrationTest {

    @Autowired
    private TestRestTemplate restTemplate;

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @Test
    @DisplayName("用自己的身份心跳命中：200，响应体是裸对象且只有 lease_seconds 一个键")
    void heartbeatReturnsLeaseSecondsOnly() {
        String taskId = claimedTask("worker-own", 60);

        ResponseEntity<Map> response = heartbeat(taskId, "worker-own");

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
        Map<String, Object> body = response.getBody();
        assertThat(body).containsOnlyKeys("lease_seconds");
        assertThat(((Number) body.get("lease_seconds")).doubleValue()).isEqualTo(60.0);
    }

    @Test
    @DisplayName("心跳成功后到期时刻被推后到「此刻 + 租约时长」，领取时刻与归属不变")
    void heartbeatPushesLeaseExpiry() {
        String taskId = claimedTask("worker-push", 5);
        Map<String, Object> before = rowOf(taskId);

        assertThat(heartbeat(taskId, "worker-push").getStatusCode()).isEqualTo(HttpStatus.OK);

        Map<String, Object> after = rowOf(taskId);
        assertThat(after.get("status")).isEqualTo("claimed");
        assertThat(after.get("worker_id")).isEqualTo("worker-push");
        assertThat(after.get("claimed_at")).isEqualTo(before.get("claimed_at"));
        // 「此刻 + 60」：查询时刻的 now(3) 晚于更新时刻，所以剩余略小于 60
        double remainingSeconds = ((Number) after.get("remaining_seconds")).doubleValue();
        assertThat(remainingSeconds).isBetween(50.0, 60.5);
        assertThat(after.get("lease_expires_at").toString())
                .isGreaterThan(before.get("lease_expires_at").toString());
    }

    @Test
    @DisplayName("同一任务连续心跳多次都返回 200，每次都把到期时刻再往后推")
    void repeatedHeartbeatsKeepSucceeding() {
        String taskId = claimedTask("worker-repeat", 30);
        String firstExpiry = rowOf(taskId).get("lease_expires_at").toString();

        for (int i = 0; i < 3; i++) {
            ResponseEntity<Map> response = heartbeat(taskId, "worker-repeat");
            assertThat(response.getStatusCode()).as("第 %d 次心跳", i + 1).isEqualTo(HttpStatus.OK);
            assertThat(response.getBody()).containsOnlyKeys("lease_seconds");
        }

        assertThat(rowOf(taskId).get("lease_expires_at").toString()).isGreaterThan(firstExpiry);
    }

    @Test
    @DisplayName("请求体不合规返回 400 裸错误体，且不改动租约")
    void invalidHeartbeatBodiesReturn400() {
        String taskId = claimedTask("worker-bad", 60);
        Map<String, Object> before = rowOf(taskId);

        Map<String, Object> nullAttempt = new LinkedHashMap<>();
        nullAttempt.put("worker_id", "worker-bad");
        nullAttempt.put("attempt", null);

        List<Map<String, Object>> invalidBodies = List.of(
                Map.of(),
                Map.of("worker_id", "worker-bad"),
                Map.of("attempt", 1),
                Map.of("worker_id", "worker-bad", "attempt", 0),
                Map.of("worker_id", "worker-bad", "attempt", -1),
                Map.of("worker_id", "worker-bad", "attempt", "1"),
                Map.of("worker_id", "worker-bad", "attempt", 1.5),
                nullAttempt,
                Map.of("worker_id", "", "attempt", 1),
                Map.of("worker_id", "   ", "attempt", 1),
                Map.of("worker_id", 123, "attempt", 1),
                Map.of("worker_id", "x".repeat(129), "attempt", 1),
                Map.of("worker_id", "worker-bad", "attempt", 1, "unknown_field", 1)
        );

        for (Map<String, Object> body : invalidBodies) {
            ResponseEntity<Map> response = restTemplate.postForEntity(
                    "/api/tasks/" + taskId + "/heartbeat", body, Map.class);
            assertThat(response.getStatusCode()).as("请求体 %s", body).isEqualTo(HttpStatus.BAD_REQUEST);
            Map<String, Object> error = response.getBody();
            assertThat(error).as("错误体只含 detail").containsOnlyKeys("detail");
            assertThat(String.valueOf(error.get("detail"))).isNotBlank();
        }

        assertThat(rowOf(taskId).get("lease_expires_at")).isEqualTo(before.get("lease_expires_at"));
    }

    @Test
    @DisplayName("请求体不是 JSON 对象时返回 400")
    void nonObjectBodyReturns400() {
        String taskId = claimedTask("worker-array", 60);

        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);
        ResponseEntity<Map> response = restTemplate.exchange(
                "/api/tasks/" + taskId + "/heartbeat", org.springframework.http.HttpMethod.POST,
                new HttpEntity<>("[\"worker-array\"]", headers), Map.class);

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(response.getBody()).containsOnlyKeys("detail");
    }

    @Test
    @DisplayName("不存在的任务返回 404，路径里的 task_id 不是 UUID 时同样 404")
    void unknownTaskReturns404() {
        ResponseEntity<Map> missing = heartbeat(UUID.randomUUID().toString(), "worker-any");
        assertThat(missing.getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
        assertThat(missing.getBody()).containsOnlyKeys("detail");

        ResponseEntity<Map> malformed = heartbeat("not-a-uuid", "worker-any");
        assertThat(malformed.getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
        assertThat(malformed.getBody()).containsOnlyKeys("detail");
    }

    @Test
    @DisplayName("自己的任务租约已过期：410 并把该行刷成 expired，归属三列保留")
    void ownExpiredLeaseReturns410AndMarksExpired() {
        String taskId = claimedTask("worker-own-expired", -10);
        Map<String, Object> before = rowOf(taskId);

        ResponseEntity<Map> response = heartbeat(taskId, "worker-own-expired");

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.GONE);
        assertThat(response.getBody()).containsOnlyKeys("detail");
        assertThat(response.getBody().get("detail")).isEqualTo("任务租约已失效");

        Map<String, Object> after = rowOf(taskId);
        assertThat(after.get("status")).isEqualTo("expired");
        assertThat(after.get("worker_id")).isEqualTo("worker-own-expired");
        assertThat(after.get("claimed_at")).isEqualTo(before.get("claimed_at"));
        assertThat(after.get("lease_expires_at")).isEqualTo(before.get("lease_expires_at"));
    }

    @Test
    @DisplayName("已 expired / succeeded / failed / exhausted 的任务，无论谁来心跳都是 410")
    void nonClaimedStatusesReturn410ForAnyWorker() {
        for (String status : List.of("expired", "succeeded", "failed", "exhausted")) {
            // exhausted 的 CHECK 要求 attempt = 3，其余状态 1..3 都合法
            int attempt = "exhausted".equals(status) ? 3 : 1;
            String taskId = claimedTask("worker-owner-" + status, 60, attempt);
            // 四个非 claimed 状态都保留归属三列
            jdbcTemplate.update("update task set status = ? where task_id = ?", status, taskId);

            for (String caller : List.of("worker-owner-" + status, "worker-other")) {
                ResponseEntity<Map> response = heartbeat(taskId, caller);
                assertThat(response.getStatusCode()).as("状态 %s，调用方 %s", status, caller)
                        .isEqualTo(HttpStatus.GONE);
                assertThat(response.getBody()).containsOnlyKeys("detail");
                assertThat(response.getBody().get("detail")).isEqualTo("任务租约已失效");
            }
        }
    }

    @Test
    @DisplayName("过期的任务被拒绝后不会续租回去：再心跳一次仍是 410，到期时刻不被推后")
    void rejectedExpiredTaskNeverBecomesRenewable() {
        String taskId = claimedTask("worker-no-revive", -10);
        heartbeat(taskId, "worker-no-revive");
        Map<String, Object> afterFirst = rowOf(taskId);

        ResponseEntity<Map> second = heartbeat(taskId, "worker-no-revive");

        assertThat(second.getStatusCode()).isEqualTo(HttpStatus.GONE);
        Map<String, Object> afterSecond = rowOf(taskId);
        assertThat(afterSecond.get("status")).isEqualTo("expired");
        assertThat(afterSecond.get("lease_expires_at")).isEqualTo(afterFirst.get("lease_expires_at"));
    }

    @Test
    @DisplayName("别人的任务已经过期：410 而不是 409（过期优先于归属）")
    void otherWorkerOnExpiredTaskReturns410() {
        String taskId = claimedTask("worker-original", -10);

        ResponseEntity<Map> response = heartbeat(taskId, "worker-late");

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.GONE);
        assertThat(response.getBody().get("detail")).isEqualTo("任务租约已失效");
        assertThat(rowOf(taskId).get("status")).isEqualTo("expired");
    }

    @Test
    @DisplayName("exhausted 是终态：耗尽尝试的过期行不会被 claim 重新领到")
    void exhaustedTaskIsNotClaimable() {
        // 判分任务自引用外键 RESTRICT：先删判分任务（及其结果行），再删可领取的生成任务
        jdbcTemplate.update("delete from task_result where task_id in "
                + "(select task_id from (select task_id from task where source_task_id is not null) t)");
        jdbcTemplate.update("delete from task where source_task_id is not null");
        jdbcTemplate.update("delete from task where status in ('pending', 'expired')");
        String taskId = claimedTask("worker-terminal", -10, 3);
        heartbeat(taskId, "worker-terminal", 3);
        assertThat(rowOf(taskId).get("status")).isEqualTo("exhausted");

        Map<String, Object> capability = new LinkedHashMap<>();
        capability.put("worker_id", "worker-new");
        capability.put("executors", List.of("swebench_generate"));
        capability.put("wait_seconds", 0);
        ResponseEntity<Map> claimed = restTemplate.postForEntity("/api/tasks/claim", capability, Map.class);

        assertThat(claimed.getStatusCode()).isEqualTo(HttpStatus.NO_CONTENT);
        assertThat(rowOf(taskId).get("status")).isEqualTo("exhausted");
    }

    @Test
    @DisplayName("别人的身份对仍是 claimed 且未过期的任务心跳返回 409，且不改动租约")
    void otherWorkerReturns409() {
        String taskId = claimedTask("worker-owner", 60);
        Map<String, Object> before = rowOf(taskId);

        ResponseEntity<Map> response = heartbeat(taskId, "worker-intruder");

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
        assertThat(response.getBody()).containsOnlyKeys("detail");
        assertThat(rowOf(taskId).get("lease_expires_at")).isEqualTo(before.get("lease_expires_at"));
        assertThat(rowOf(taskId).get("worker_id")).isEqualTo("worker-owner");
    }

    // ---------- helpers ----------

    private ResponseEntity<Map> heartbeat(String taskId, String workerId) {
        return heartbeat(taskId, workerId, 1);
    }

    private ResponseEntity<Map> heartbeat(String taskId, String workerId, int attempt) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("worker_id", workerId);
        body.put("attempt", attempt);
        return restTemplate.postForEntity("/api/tasks/" + taskId + "/heartbeat", body, Map.class);
    }

    private Map<String, Object> rowOf(String taskId) {
        return jdbcTemplate.queryForMap(
                "select status, worker_id, claimed_at, lease_expires_at, "
                        + "timestampdiff(microsecond, now(3), lease_expires_at) / 1000000 as remaining_seconds "
                        + "from task where task_id = ?",
                taskId);
    }

    /** 直接写一行已领任务；{@code leaseOffsetSeconds} 为租约到期相对此刻的偏移（负数表示已过期）。 */
    private String claimedTask(String workerId, int leaseOffsetSeconds) {
        return claimedTask(workerId, leaseOffsetSeconds, 1);
    }

    private String claimedTask(String workerId, int leaseOffsetSeconds, int attempt) {
        String configId = UUID.randomUUID().toString();
        jdbcTemplate.update(
                "insert into agent_config (agent_config_id, name, description, config) values (?, ?, null, '{}')",
                configId, "心跳-" + configId.substring(0, 8));

        String taskId = UUID.randomUUID().toString();
        TestDatasets.ensure(jdbcTemplate);
        jdbcTemplate.update(
                "insert into task (task_id, agent_config_id, executor, payload, status, attempt, "
                        + "worker_id, claimed_at, lease_expires_at, dataset_id, instance_id, experiment_id, repetition) "
                        + "values (?, ?, 'swebench_generate', cast('{}' as json), 'claimed', ?, ?, now(3), "
                        + "date_add(now(3), interval ? second), 'test-ds', 'test-inst', '" + TestExperiments.SHARED_EXPERIMENT_ID + "', 1)",
                taskId, configId, attempt, workerId, leaseOffsetSeconds);
        return taskId;
    }
}
