package com.agentlab;

import com.agentlab.service.TaskLeaseSweeper;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;

import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 03 后台扫描器兜底：一次扫描把「仍 claimed 且租约已到期」的行批量刷成 expired，
 * 保留归属三列，不动其它行，重复执行幂等。
 *
 * <p>扫描器方法直接调用触发一次扫描，不依赖定时周期——周期是硬编码常量，
 * 等它只会让测试变慢且不可控。
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Import(TestcontainersConfiguration.class)
class TaskLeaseSweeperIntegrationTest {

    @Autowired
    private TaskLeaseSweeper taskLeaseSweeper;

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @Test
    @DisplayName("一次扫描把过期行刷成 expired，保留归属三列，不动未过期与其它状态的行")
    void sweepExpiresOnlyOverdueClaimedRows() {
        String overdue = claimedTask("worker-overdue", -10);
        String fresh = claimedTask("worker-fresh", 60);
        String pending = pendingTask();
        Map<String, Object> before = rowOf(overdue);

        taskLeaseSweeper.sweepOnce();

        Map<String, Object> after = rowOf(overdue);
        assertThat(after.get("status")).isEqualTo("expired");
        assertThat(after.get("worker_id")).isEqualTo("worker-overdue");
        assertThat(after.get("claimed_at")).isEqualTo(before.get("claimed_at"));
        assertThat(after.get("lease_expires_at")).isEqualTo(before.get("lease_expires_at"));

        assertThat(rowOf(fresh).get("status")).isEqualTo("claimed");
        assertThat(rowOf(fresh).get("lease_expires_at")).isEqualTo(rowOf(fresh).get("lease_expires_at"));
        assertThat(rowOf(pending).get("status")).isEqualTo("pending");
    }

    @Test
    @DisplayName("连续两次扫描幂等：第二次不改动任何行")
    void sweepIsIdempotent() {
        String overdue = claimedTask("worker-idempotent", -10);

        taskLeaseSweeper.sweepOnce();
        Map<String, Object> afterFirst = rowOf(overdue);
        taskLeaseSweeper.sweepOnce();
        Map<String, Object> afterSecond = rowOf(overdue);

        assertThat(afterSecond.get("status")).isEqualTo("expired");
        assertThat(afterSecond.get("lease_expires_at")).isEqualTo(afterFirst.get("lease_expires_at"));
        assertThat(afterSecond.get("worker_id")).isEqualTo("worker-idempotent");
    }

    @Test
    @DisplayName("多条过期行一次扫描全部刷成 expired，不分批")
    void sweepHandlesManyOverdueRows() {
        String first = claimedTask("worker-batch-1", -10);
        String second = claimedTask("worker-batch-2", -20);
        String third = claimedTask("worker-batch-3", -30);

        taskLeaseSweeper.sweepOnce();

        assertThat(rowOf(first).get("status")).isEqualTo("expired");
        assertThat(rowOf(second).get("status")).isEqualTo("expired");
        assertThat(rowOf(third).get("status")).isEqualTo("expired");
    }

    @Test
    @DisplayName("attempt = 3 的过期行被扫描器直接刷成 exhausted（不是 expired、不是 failed）")
    void sweepExhaustsThirdAttempt() {
        String exhausted = claimedTask("worker-third", -10, 3);
        String second = claimedTask("worker-second", -10, 2);
        Map<String, Object> before = rowOf(exhausted);

        taskLeaseSweeper.sweepOnce();

        Map<String, Object> after = rowOf(exhausted);
        assertThat(after.get("status")).isEqualTo("exhausted");
        assertThat(after.get("attempt")).isEqualTo(3);
        assertThat(after.get("worker_id")).isEqualTo("worker-third");
        assertThat(after.get("claimed_at")).isEqualTo(before.get("claimed_at"));
        assertThat(rowOf(second).get("status")).as("attempt 2 仍落 expired，可再领一次").isEqualTo("expired");
    }

    @Test
    @DisplayName("二次扫描幂等：exhausted 行不会被再次改动")
    void sweepIsIdempotentOnExhausted() {
        String exhausted = claimedTask("worker-idem-exhaust", -10, 3);

        taskLeaseSweeper.sweepOnce();
        Map<String, Object> afterFirst = rowOf(exhausted);
        taskLeaseSweeper.sweepOnce();

        assertThat(rowOf(exhausted)).isEqualTo(afterFirst);
    }

    @Test
    @DisplayName("不依赖任何心跳请求：无人续租的过期任务也会被扫描器翻成 expired")
    void sweepDoesNotNeedAnyHeartbeat() {
        String overdue = claimedTask("worker-silent", -10);

        taskLeaseSweeper.sweepOnce();

        assertThat(rowOf(overdue).get("status")).isEqualTo("expired");
    }

    // ---------- helpers ----------

    private Map<String, Object> rowOf(String taskId) {
        return jdbcTemplate.queryForMap(
                "select status, attempt, worker_id, claimed_at, lease_expires_at from task where task_id = ?",
                taskId);
    }

    private String claimedTask(String workerId, int leaseOffsetSeconds) {
        return claimedTask(workerId, leaseOffsetSeconds, 1);
    }

    private String claimedTask(String workerId, int leaseOffsetSeconds, int attempt) {
        String configId = config();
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

    private String pendingTask() {
        String configId = config();
        String taskId = UUID.randomUUID().toString();
        TestDatasets.ensure(jdbcTemplate);
        jdbcTemplate.update(
                "insert into task (task_id, agent_config_id, executor, payload, status, dataset_id, instance_id, experiment_id, repetition) "
                        + "values (?, ?, 'swebench_generate', cast('{}' as json), 'pending', 'test-ds', 'test-inst', '" + TestExperiments.SHARED_EXPERIMENT_ID + "', 1)",
                taskId, configId);
        return taskId;
    }

    private String config() {
        String configId = UUID.randomUUID().toString();
        jdbcTemplate.update(
                "insert into agent_config (agent_config_id, name, description, config) values (?, ?, null, '{}')",
                configId, "扫描-" + configId.substring(0, 8));
        return configId;
    }
}
