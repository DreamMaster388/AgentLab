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
 * 租约时长来自配置项：改配置后心跳返回新的 {@code lease_seconds}，
 * 并且库里的到期时刻同步按新值推后。
 *
 * <p>单独一个测试类（不同属性 → 不同 Spring 上下文 → 各自一个容器）是必要的：
 * 只有换掉配置值才能把「响应里的租约时长」与「库里的到期时刻」一起钉在配置上。
 */
@SpringBootTest(
        webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = "agentlab.claim.lease-seconds=17")
@Import(TestcontainersConfiguration.class)
class TaskHeartbeatConfiguredLeaseIntegrationTest {

    @Autowired
    private TestRestTemplate restTemplate;

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @Test
    @DisplayName("配置项改为 17 后，心跳返回 17 且库里的到期时刻按 17 秒推后")
    void heartbeatUsesConfiguredLeaseSeconds() {
        String taskId = claimedTask("worker-config");
        Map<String, Object> before = rowOf(taskId);

        Map<String, Object> body = new LinkedHashMap<>();
        body.put("worker_id", "worker-config");
        body.put("attempt", 1);
        ResponseEntity<Map> response = restTemplate.postForEntity(
                "/api/tasks/" + taskId + "/heartbeat", body, Map.class);

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(((Number) response.getBody().get("lease_seconds")).doubleValue()).isEqualTo(17.0);

        Map<String, Object> after = rowOf(taskId);
        double remainingSeconds = ((Number) after.get("remaining_seconds")).doubleValue();
        assertThat(remainingSeconds).isBetween(10.0, 17.5);
        assertThat(after.get("claimed_at")).isEqualTo(before.get("claimed_at"));
    }

    private Map<String, Object> rowOf(String taskId) {
        return jdbcTemplate.queryForMap(
                "select claimed_at, lease_expires_at, "
                        + "timestampdiff(microsecond, now(3), lease_expires_at) / 1000000 as remaining_seconds "
                        + "from task where task_id = ?",
                taskId);
    }

    private String claimedTask(String workerId) {
        String configId = UUID.randomUUID().toString();
        jdbcTemplate.update(
                "insert into agent_config (agent_config_id, name, description, config) values (?, ?, null, '{}')",
                configId, "租约配置-" + configId.substring(0, 8));

        String taskId = UUID.randomUUID().toString();
        TestDatasets.ensure(jdbcTemplate);
        jdbcTemplate.update(
                "insert into task (task_id, agent_config_id, executor, payload, status, attempt, "
                        + "worker_id, claimed_at, lease_expires_at, dataset_id, instance_id, experiment_id, repetition) "
                        + "values (?, ?, 'swebench_generate', cast('{}' as json), 'claimed', 1, ?, now(3), "
                        + "date_add(now(3), interval 60 second), 'test-ds', 'test-inst', '" + TestExperiments.SHARED_EXPERIMENT_ID + "', 1)",
                taskId, configId, workerId);
        return taskId;
    }
}
