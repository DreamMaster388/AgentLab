package com.agentlab;

import com.agentlab.service.ExperimentCompletionSweeper;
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
 * 06 实验完成态扫描：名下任务都已落终态（succeeded / failed / exhausted）的实验被刷成
 * completed 并写完成时间；只要还有非终态任务就保持 running；重复扫描幂等。
 *
 * <p>直接调用扫描器的 {@code sweepOnce} 触发一次扫描，不等 5 秒周期。
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Import(TestcontainersConfiguration.class)
class ExperimentCompletionSweeperIntegrationTest {

    @Autowired
    private ExperimentCompletionSweeper experimentCompletionSweeper;

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @Test
    @DisplayName("生成任务全部失败（缺判分任务）的实验同样被刷成已完成")
    void allFailedGenerateTasksCompleteTheExperiment() {
        String configId = newConfig();
        String experimentId = experiment(configId, "全失败");
        insertTask(experimentId, configId, "failed", 1);

        experimentCompletionSweeper.sweepOnce();

        Map<String, Object> row = jdbcTemplate.queryForMap(
                "select status, completed_at from experiment where experiment_id = ?", experimentId);
        assertThat(row.get("status")).isEqualTo("completed");
        assertThat(row.get("completed_at")).isNotNull();
    }

    @Test
    @DisplayName("生成成功且判分任务也终态的实验被刷成已完成")
    void generateAndJudgeTerminalCompletesTheExperiment() {
        String configId = newConfig();
        String experimentId = experiment(configId, "生成判分都终态");
        String generateId = insertTask(experimentId, configId, "succeeded", 1);
        insertJudgeTask(experimentId, generateId, "succeeded");

        experimentCompletionSweeper.sweepOnce();

        assertThat(statusOf(experimentId)).isEqualTo("completed");
    }

    @Test
    @DisplayName("尝试耗尽的生成任务也算终态，实验被刷成已完成")
    void exhaustedIsTerminal() {
        String configId = newConfig();
        String experimentId = experiment(configId, "耗尽");
        insertTask(experimentId, configId, "exhausted", 3);

        experimentCompletionSweeper.sweepOnce();

        assertThat(statusOf(experimentId)).isEqualTo("completed");
    }

    @Test
    @DisplayName("只要还有 non-terminal 任务，实验保持运行中且完成时间为空")
    void nonTerminalTasksKeepExperimentRunning() {
        for (String status : new String[]{"pending", "claimed", "expired"}) {
            String configId = newConfig();
            String experimentId = experiment(configId, "非终态-" + status);
            insertTask(experimentId, configId, "succeeded", 1);
            insertTaskWithStatus(experimentId, configId, status);

            experimentCompletionSweeper.sweepOnce();

            Map<String, Object> row = jdbcTemplate.queryForMap(
                    "select status, completed_at from experiment where experiment_id = ?", experimentId);
            assertThat(row.get("status")).as("状态 %s 属非终态", status).isEqualTo("running");
            assertThat(row.get("completed_at")).as("状态 %s 属非终态", status).isNull();
        }
    }

    @Test
    @DisplayName("重复扫描幂等：已完成的实验不被改写完成时间，也不重复计数")
    void repeatedSweepsAreIdempotent() {
        String configId = newConfig();
        String experimentId = experiment(configId, "幂等");
        insertTask(experimentId, configId, "succeeded", 1);

        experimentCompletionSweeper.sweepOnce();
        Object completedAt = jdbcTemplate.queryForObject(
                "select completed_at from experiment where experiment_id = ?", Object.class, experimentId);

        int secondRun = experimentCompletionSweeper.sweepOnce();

        assertThat(secondRun).as("第二次扫描不应再刷已完成的行").isZero();
        assertThat(jdbcTemplate.queryForObject(
                "select completed_at from experiment where experiment_id = ?", Object.class, experimentId))
                .isEqualTo(completedAt);
    }

    @Test
    @DisplayName("一次扫描同时处理多条实验，互不干扰")
    void oneSweepHandlesManyExperiments() {
        String doneConfig = newConfig();
        String done = experiment(doneConfig, "已完");
        insertTask(done, doneConfig, "succeeded", 1);

        String busyConfig = newConfig();
        String busy = experiment(busyConfig, "未完");
        insertTaskWithStatus(busy, busyConfig, "pending");

        experimentCompletionSweeper.sweepOnce();

        assertThat(statusOf(done)).isEqualTo("completed");
        assertThat(statusOf(busy)).isEqualTo("running");
    }

    // ---------- helpers ----------

    private String newConfig() {
        String configId = UUID.randomUUID().toString();
        jdbcTemplate.update(
                "insert into agent_config (agent_config_id, name, description, config) values (?, ?, null, '{}')",
                configId, "完成扫描-" + configId.substring(0, 8));
        TestDatasets.ensure(jdbcTemplate);
        return configId;
    }

    private String experiment(String configId, String name) {
        String experimentId = UUID.randomUUID().toString();
        jdbcTemplate.update(
                "insert into experiment (experiment_id, name, agent_config_id, dataset_id, "
                        + "instance_count, repetitions, status) values (?, ?, ?, ?, 1, 1, 'running')",
                experimentId, name, configId, TestDatasets.DATASET_ID);
        return experimentId;
    }

    private String insertTask(String experimentId, String configId, String status, int attempt) {
        String taskId = UUID.randomUUID().toString();
        jdbcTemplate.update(
                "insert into task (task_id, agent_config_id, executor, payload, status, attempt, "
                        + "worker_id, claimed_at, lease_expires_at, dataset_id, instance_id, experiment_id, repetition) "
                        + "values (?, ?, 'swebench_generate', cast(? as json), ?, ?, ?, now(3), "
                        + "date_add(now(3), interval 60 second), ?, ?, ?, 1)",
                taskId, configId, TestPayloads.generate("sweep__case-1"), status, attempt,
                "worker-sweep", TestDatasets.DATASET_ID, TestDatasets.INSTANCE_ID, experimentId);
        return taskId;
    }

    private void insertTaskWithStatus(String experimentId, String configId, String status) {
        String taskId = UUID.randomUUID().toString();
        if ("pending".equals(status)) {
            jdbcTemplate.update(
                    "insert into task (task_id, agent_config_id, executor, payload, status, dataset_id, "
                            + "instance_id, experiment_id, repetition) "
                            + "values (?, ?, 'swebench_generate', cast(? as json), 'pending', ?, ?, ?, 1)",
                    taskId, configId, TestPayloads.generate("sweep__case-2"),
                    TestDatasets.DATASET_ID, TestDatasets.INSTANCE_ID, experimentId);
            return;
        }
        int attempt = "expired".equals(status) ? 1 : 1;
        jdbcTemplate.update(
                "insert into task (task_id, agent_config_id, executor, payload, status, attempt, "
                        + "worker_id, claimed_at, lease_expires_at, dataset_id, instance_id, experiment_id, repetition) "
                        + "values (?, ?, 'swebench_generate', cast(? as json), ?, ?, 'worker-sweep', now(3), "
                        + "date_add(now(3), interval 60 second), ?, ?, ?, 1)",
                taskId, configId, TestPayloads.generate("sweep__case-3"), status, attempt,
                TestDatasets.DATASET_ID, TestDatasets.INSTANCE_ID, experimentId);
    }

    private void insertJudgeTask(String experimentId, String generateTaskId, String status) {
        String taskId = UUID.randomUUID().toString();
        jdbcTemplate.update(
                "insert into task (task_id, agent_config_id, source_task_id, executor, payload, status, attempt, "
                        + "worker_id, claimed_at, lease_expires_at, dataset_id, instance_id, experiment_id, repetition) "
                        + "values (?, null, ?, 'swebench_judge', cast(? as json), ?, 1, 'worker-judge', now(3), "
                        + "date_add(now(3), interval 60 second), ?, ?, ?, 1)",
                taskId, generateTaskId, "{\"instance_id\":\"sweep__case-1\",\"model_patch\":\"\"}", status,
                TestDatasets.DATASET_ID, TestDatasets.INSTANCE_ID, experimentId);
    }

    private String statusOf(String experimentId) {
        return jdbcTemplate.queryForObject(
                "select status from experiment where experiment_id = ?", String.class, experimentId);
    }
}
