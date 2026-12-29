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
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 05 判分任务继承实验与轮次：生成任务提交 ok 自动入队的判分任务带同一个
 * {@code experiment_id} 与 {@code repetition}；生成失败、重复提交、过期与旧尝试都不新建判分任务；
 * 判分任务自身的提交不产生新任务、也不改写自己的两列。
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Import(TestcontainersConfiguration.class)
class ExperimentJudgeInheritanceIntegrationTest {

    @Autowired
    private TestRestTemplate restTemplate;

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @Test
    @DisplayName("生成 ok 入队的判分任务继承同一实验与轮次")
    void judgeTaskInheritsExperimentAndRepetition() {
        String datasetId = datasetWithInstances("inh", 1);
        String configId = createConfig("继承用配置");
        // R=2：同一实例展开两轮，判分任务必须各自继承自己那条生成任务的轮次
        String experimentId = TestExperiments.createExperiment(restTemplate, configId, datasetId, 1, 2);

        List<Map<String, Object>> generateRows = jdbcTemplate.queryForList(
                "select task_id, repetition from task where experiment_id = ? and executor = 'swebench_generate' "
                        + "order by repetition", experimentId);
        assertThat(generateRows).hasSize(2);

        Map<String, Object> roundOne = claimedRowOf(
                String.valueOf(generateRows.get(0).get("task_id")));
        completeOk(String.valueOf(generateRows.get(0).get("task_id")), (Integer) roundOne.get("attempt"));

        String judgeId = judgeTaskIdOf(String.valueOf(generateRows.get(0).get("task_id")));
        Map<String, Object> judge = jdbcTemplate.queryForMap(
                "select experiment_id, repetition, executor from task where task_id = ?", judgeId);
        assertThat(judge.get("experiment_id")).isEqualTo(experimentId);
        assertThat(judge.get("repetition")).isEqualTo(1);
        assertThat(judge.get("executor")).isEqualTo("swebench_judge");

        Map<String, Object> roundTwo = claimedRowOf(
                String.valueOf(generateRows.get(1).get("task_id")));
        completeOk(String.valueOf(generateRows.get(1).get("task_id")), (Integer) roundTwo.get("attempt"));

        String secondJudgeId = judgeTaskIdOf(String.valueOf(generateRows.get(1).get("task_id")));
        Map<String, Object> secondJudge = jdbcTemplate.queryForMap(
                "select experiment_id, repetition from task where task_id = ?", secondJudgeId);
        assertThat(secondJudge.get("experiment_id")).isEqualTo(experimentId);
        assertThat(secondJudge.get("repetition")).isEqualTo(2);
    }

    @Test
    @DisplayName("生成提交 error 时不新建判分任务，生成任务自己仍带实验与轮次")
    void failedGenerateCreatesNoJudgeTask() {
        String datasetId = datasetWithInstances("inhfail", 1);
        String configId = createConfig("失败不建判分");
        String experimentId = TestExperiments.createExperiment(restTemplate, configId, datasetId, 1, 1);
        String taskId = TestExperiments.onlyTaskOf(jdbcTemplate, experimentId);
        Map<String, Object> claimed = claimedRowOf(taskId);

        Map<String, Object> body = new LinkedHashMap<>();
        body.put("worker_id", claimed.get("worker_id"));
        body.put("attempt", claimed.get("attempt"));
        body.put("status", "error");
        body.put("result", Map.of("instance_id", claimed.get("instance_id"), "error", "boom"));
        ResponseEntity<Map> response =
                restTemplate.postForEntity("/api/tasks/" + taskId + "/complete", body, Map.class);

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(response.getBody().get("judge_task_id")).isNull();
        assertThat(jdbcTemplate.queryForObject(
                "select count(*) from task where source_task_id = ?", Integer.class, taskId)).isZero();
        assertThat(jdbcTemplate.queryForObject(
                "select experiment_id from task where task_id = ?", String.class, taskId)).isEqualTo(experimentId);
    }

    @Test
    @DisplayName("判分任务自身的提交不产生新任务，也不改写自己的实验与轮次")
    void judgeSubmissionDoesNotRewriteItsColumns() {
        String datasetId = datasetWithInstances("inhjudge", 1);
        String configId = createConfig("判分提交不改写");
        String experimentId = TestExperiments.createExperiment(restTemplate, configId, datasetId, 1, 1);
        String generateId = TestExperiments.onlyTaskOf(jdbcTemplate, experimentId);
        Map<String, Object> claimedGenerate = claimedRowOf(generateId);
        completeOk(generateId, (Integer) claimedGenerate.get("attempt"));

        String judgeId = judgeTaskIdOf(generateId);
        Map<String, Object> claimedJudge = claimedRowOf(judgeId);

        Map<String, Object> body = new LinkedHashMap<>();
        body.put("worker_id", claimedJudge.get("worker_id"));
        body.put("attempt", claimedJudge.get("attempt"));
        body.put("status", "ok");
        body.put("result", Map.of("instance_id", claimedJudge.get("instance_id"), "resolved", true,
                "model_patch", ""));
        ResponseEntity<Map> response =
                restTemplate.postForEntity("/api/tasks/" + judgeId + "/complete", body, Map.class);

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(response.getBody().get("judge_task_id")).isNull();
        Map<String, Object> judge = jdbcTemplate.queryForMap(
                "select experiment_id, repetition from task where task_id = ?", judgeId);
        assertThat(judge.get("experiment_id")).isEqualTo(experimentId);
        assertThat(judge.get("repetition")).isEqualTo(1);
        assertThat(jdbcTemplate.queryForObject(
                "select count(*) from task where source_task_id = ?", Integer.class, judgeId)).isZero();
    }

    // ---------- helpers ----------

    private String datasetWithInstances(String prefix, int count) {
        String datasetId = prefix + "-" + Long.toHexString(System.nanoTime());
        jdbcTemplate.update(
                "insert into dataset (id, name, revision, instance_count) values (?, ?, ?, ?)",
                datasetId, "继承测试数据集", "rev-test", count);
        for (int i = 1; i <= count; i++) {
            String instanceId = prefix + "__case-" + i;
            jdbcTemplate.update(
                    "insert into dataset_instance (id, dataset_id, instance_id, data) values (?, ?, ?, cast(? as json))",
                    datasetId + ":" + instanceId, datasetId, instanceId, TestPayloads.generate(instanceId));
        }
        return datasetId;
    }

    private String createConfig(String name) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("name", name);
        body.put("config", Map.of("tools", List.of("Read")));
        ResponseEntity<Map> response = restTemplate.postForEntity("/api/admin/agent-configs", body, Map.class);
        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.CREATED);
        @SuppressWarnings("unchecked")
        Map<String, Object> data = (Map<String, Object>) response.getBody().get("data");
        return String.valueOf(data.get("agent_config_id"));
    }

    /** 用一条 claim 请求把任务领成 claimed，返回 claim 出来的信封关键字段。 */
    private Map<String, Object> claimedRowOf(String taskId) {
        jdbcTemplate.update(
                "update task set status = 'claimed', attempt = 1, worker_id = 'inh-worker', "
                        + "claimed_at = now(3), lease_expires_at = date_add(now(3), interval 60 second) "
                        + "where task_id = ?", taskId);
        return jdbcTemplate.queryForMap(
                "select worker_id, attempt, instance_id from task where task_id = ?", taskId);
    }

    private void completeOk(String taskId, int attempt) {
        Map<String, Object> row = jdbcTemplate.queryForMap(
                "select worker_id, dataset_id, instance_id from task where task_id = ?", taskId);
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("instance_id", row.get("instance_id"));
        result.put("model_patch", "");
        result.put("steps", 1);
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("worker_id", row.get("worker_id"));
        body.put("attempt", attempt);
        body.put("status", "ok");
        body.put("result", result);
        ResponseEntity<Map> response =
                restTemplate.postForEntity("/api/tasks/" + taskId + "/complete", body, Map.class);
        assertThat(response.getStatusCode()).as("提交应成功：%s", response.getBody()).isEqualTo(HttpStatus.OK);
    }

    private String judgeTaskIdOf(String generateTaskId) {
        return jdbcTemplate.queryForObject(
                "select task_id from task where source_task_id = ?", String.class, generateTaskId);
    }
}
