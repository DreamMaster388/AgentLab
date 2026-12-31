package com.agentlab;

import com.fasterxml.jackson.databind.ObjectMapper;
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
 * 管理端按实验触发判分：只有已完成实验可选；只为成功生成任务（含空补丁）创建判分任务，
 * 跳过失败/耗尽与已有判分任务；载荷来自数据集实例与来源结果；重复与并发选择保持幂等。
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Import(TestcontainersConfiguration.class)
class ExperimentJudgeActionIntegrationTest {

    private static final ObjectMapper JSON = new ObjectMapper();

    private static final List<String> JUDGE_PAYLOAD_KEYS = List.of(
            "instance_id", "image", "problem_statement", "eval_script",
            "test_patch", "FAIL_TO_PASS", "PASS_TO_PASS",
            "repo", "version", "log_parser", "eval_type",
            "base_commit", "environment_setup_commit", "created_at", "difficulty", "hints_text",
            "model_patch");

    @Autowired
    private TestRestTemplate restTemplate;

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @Test
    @DisplayName("按实验为成功生成任务创建判分任务（含空补丁），跳过失败与耗尽任务")
    void createsJudgeTasksForEligibleSucceededGenerateTasks() throws Exception {
        TestFixtures f = fixtures("judge-basic", 4);
        String experimentId = completedExperiment(f);

        String first = succeededGenerate(f, experimentId, "judge-basic__case-a", 1, "first patch");
        String second = succeededGenerate(f, experimentId, "judge-basic__case-b", 2, "");
        String failed = terminalGenerate(f, experimentId, "judge-basic__case-f", 3, "failed");
        String exhausted = terminalGenerate(f, experimentId, "judge-basic__case-e", 4, "exhausted");

        // 判分输入应回读当前数据集实例，而不是生成任务落库时的载荷副本
        String instanceA = "judge-basic__case-a";
        Map<String, Object> replaced = parseMap(TestPayloads.generate(instanceA));
        replaced.put("problem_statement", "updated instance text");
        jdbcTemplate.update("update dataset_instance set data = cast(? as json) where id = ?",
                JSON.writeValueAsString(replaced), f.datasetId() + ":" + instanceA);
        Object completedAtBefore = jdbcTemplate.queryForObject(
                "select completed_at from experiment where experiment_id = ?", Object.class, experimentId);

        ResponseEntity<Map> response = judge(experimentId);

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
        Map<String, Object> data = dataOf(response);
        assertThat(data).containsOnlyKeys("experiment_id", "judge_task_ids");
        assertThat(data.get("experiment_id")).isEqualTo(experimentId);
        List<String> judgeIds = judgeIdsOf(response);
        assertThat(judgeIds).hasSize(2);
        assertThat(jdbcTemplate.queryForObject(
                "select count(*) from task where source_task_id in (?, ?)", Integer.class, failed, exhausted))
                .isZero();

        String firstJudge = judgeIdOf(first);
        String secondJudge = judgeIdOf(second);
        assertThat(judgeIds).containsExactlyInAnyOrder(firstJudge, secondJudge);

        Map<String, Object> firstDetail = taskDetail(firstJudge);
        assertThat(firstDetail.get("source_task_id")).isEqualTo(first);
        assertThat(firstDetail.get("experiment_id")).isEqualTo(experimentId);
        assertThat(firstDetail.get("repetition")).isEqualTo(1);
        assertThat(firstDetail.get("dataset_id")).isEqualTo(f.datasetId());
        assertThat(firstDetail.get("instance_id")).isEqualTo(instanceA);
        assertThat(firstDetail.get("agent_config_id")).isNull();
        assertThat(firstDetail.get("executor")).isEqualTo("swebench_judge");
        assertThat(firstDetail.get("status")).isEqualTo("pending");
        assertThat(firstDetail.get("attempt")).isEqualTo(0);
        Map<String, Object> firstPayload = asMap(firstDetail.get("payload"));
        assertThat(firstPayload).containsOnlyKeys(JUDGE_PAYLOAD_KEYS);
        assertThat(firstPayload.get("model_patch")).isEqualTo("first patch");
        assertThat(firstPayload.get("problem_statement")).isEqualTo("updated instance text");

        Map<String, Object> secondDetail = taskDetail(secondJudge);
        assertThat(secondDetail.get("repetition")).isEqualTo(2);
        assertThat(asMap(secondDetail.get("payload")).get("model_patch")).isEqualTo("");

        assertThat(jdbcTemplate.queryForObject(
                "select status from experiment where experiment_id = ?", String.class, experimentId))
                .isEqualTo("completed");
        assertThat(jdbcTemplate.queryForObject(
                "select completed_at from experiment where experiment_id = ?", Object.class, experimentId))
                .isEqualTo(completedAtBefore);
    }

    @Test
    @DisplayName("来源已有判分任务时跳过，重复选择返回空列表且不再新建")
    void skipsExistingJudgeTaskAndRepeatedSelectionCreatesNothing() {
        TestFixtures f = fixtures("judge-skip", 2);
        String experimentId = completedExperiment(f);
        String first = succeededGenerate(f, experimentId, "judge-skip__case-a", 1, "first patch");
        String second = succeededGenerate(f, experimentId, "judge-skip__case-b", 2, "second patch");

        String existing = TestTasks.judge(jdbcTemplate, first);
        jdbcTemplate.update(
                "update task set status = 'failed', attempt = 1, worker_id = 'old-judge-worker', "
                        + "claimed_at = now(3), lease_expires_at = date_add(now(3), interval 60 second) "
                        + "where task_id = ?", existing);

        ResponseEntity<Map> firstCall = judge(experimentId);
        assertThat(firstCall.getStatusCode()).isEqualTo(HttpStatus.OK);
        List<String> created = judgeIdsOf(firstCall);
        assertThat(created).containsExactly(judgeIdOf(second));
        assertThat(judgeIdsOf(judge(experimentId))).isEmpty();

        assertThat(jdbcTemplate.queryForObject(
                "select count(*) from task where source_task_id in (?, ?)", Integer.class, first, second))
                .isEqualTo(2);
        assertThat(jdbcTemplate.queryForObject(
                "select task_id from task where source_task_id = ?", String.class, first)).isEqualTo(existing);
    }

    @Test
    @DisplayName("实验不存在 404、未完成 409，且未完成时不创建判分任务")
    void onlyCompletedExperimentIsSelectable() {
        TestFixtures f = fixtures("judge-state", 1);
        String running = TestExperiments.insertExperiment(jdbcTemplate, "尚未完成", f.configId(), f.datasetId());
        String source = succeededGenerate(f, running, "judge-state__case-a", 1, "patch");

        ResponseEntity<Map> missing = judge(UUID.randomUUID().toString());
        assertThat(missing.getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
        assertError(missing, 404, "实验不存在");

        ResponseEntity<Map> incomplete = judge(running);
        assertThat(incomplete.getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
        assertError(incomplete, 409, "实验未完成，不能触发判分");
        assertThat(jdbcTemplate.queryForObject(
                "select count(*) from task where source_task_id = ?", Integer.class, source)).isZero();
    }

    @Test
    @DisplayName("已完成实验没有成功生成任务时返回空列表")
    void completedExperimentWithoutSucceededSourceReturnsEmpty() {
        TestFixtures f = fixtures("judge-empty", 1);
        String experimentId = completedExperiment(f);
        terminalGenerate(f, experimentId, "judge-empty__case-a", 1, "failed");

        ResponseEntity<Map> response = judge(experimentId);

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(dataOf(response).get("experiment_id")).isEqualTo(experimentId);
        assertThat(judgeIdsOf(response)).isEmpty();
    }

    @Test
    @DisplayName("多个管理端并发选择同一实验：只有一个请求新建任务，其余返回空列表")
    void concurrentSelectionsCreateAtMostOneBatch() throws Exception {
        TestFixtures f = fixtures("judge-race", 3);
        String experimentId = completedExperiment(f);
        List<String> sources = List.of(
                succeededGenerate(f, experimentId, "judge-race__case-a", 1, "p1"),
                succeededGenerate(f, experimentId, "judge-race__case-b", 2, "p2"),
                succeededGenerate(f, experimentId, "judge-race__case-c", 3, "p3"));

        int threads = 4;
        CountDownLatch ready = new CountDownLatch(threads);
        CountDownLatch start = new CountDownLatch(1);
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        List<Future<ResponseEntity<Map>>> futures = new ArrayList<>();
        try {
            for (int i = 0; i < threads; i++) {
                futures.add(pool.submit(() -> {
                    ready.countDown();
                    start.await(10, TimeUnit.SECONDS);
                    return judge(experimentId);
                }));
            }
            assertThat(ready.await(10, TimeUnit.SECONDS)).isTrue();
            start.countDown();
            List<ResponseEntity<Map>> responses = new ArrayList<>();
            for (Future<ResponseEntity<Map>> future : futures) {
                responses.add(future.get(30, TimeUnit.SECONDS));
            }
            assertThat(responses).allSatisfy(r -> assertThat(r.getStatusCode()).isEqualTo(HttpStatus.OK));
            long nonEmpty = responses.stream().filter(r -> !judgeIdsOf(r).isEmpty()).count();
            assertThat(nonEmpty).isEqualTo(1);
            assertThat(responses.stream().filter(r -> !judgeIdsOf(r).isEmpty())
                    .findFirst().orElseThrow()).satisfies(r -> assertThat(judgeIdsOf(r)).hasSize(3));
        } finally {
            pool.shutdownNow();
        }
        for (String source : sources) {
            assertThat(jdbcTemplate.queryForObject(
                    "select count(*) from task where source_task_id = ?", Integer.class, source)).isEqualTo(1);
        }
    }

    @Test
    @DisplayName("任一来源组装不出判分输入时整次选择失败，不新建任何判分任务")
    void missingJudgeInputRollsBackWholeSelection() {
        TestFixtures f = fixtures("judge-rollback", 2);
        String experimentId = completedExperiment(f);
        succeededGenerate(f, experimentId, "judge-rollback__case-a", 1, "valid patch");
        // 没有 task_result 的 succeeded 来源是损坏数据：平台无法组装判分输入
        TestTasks.builder(jdbcTemplate)
                .experiment(experimentId)
                .config(f.configId())
                .dataset(f.datasetId())
                .instance("judge-rollback__case-b")
                .repetition(2)
                .status("succeeded")
                .worker("worker-no-result")
                .payload(TestPayloads.generate("judge-rollback__case-b"))
                .insert();

        ResponseEntity<Map> response = judge(experimentId);

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.INTERNAL_SERVER_ERROR);
        assertThat(jdbcTemplate.queryForObject(
                "select count(*) from task where experiment_id = ? and source_task_id is not null",
                Integer.class, experimentId)).isZero();
    }

    @Test
    @DisplayName("判分任务自身提交不产生新任务，也不改写实验与轮次")
    void judgeSubmissionDoesNotCreateNewTaskOrRewriteColumns() {
        TestFixtures f = fixtures("judge-submit", 1);
        String experimentId = completedExperiment(f);
        String source = succeededGenerate(f, experimentId, "judge-submit__case-a", 1, "patch");

        String judgeId = judgeIdsOf(judge(experimentId)).get(0);
        jdbcTemplate.update(
                "update task set status = 'claimed', attempt = 1, worker_id = 'judge-worker', "
                        + "claimed_at = now(3), lease_expires_at = date_add(now(3), interval 60 second) "
                        + "where task_id = ?", judgeId);

        Map<String, Object> body = new LinkedHashMap<>();
        body.put("worker_id", "judge-worker");
        body.put("attempt", 1);
        body.put("status", "ok");
        body.put("result", Map.of("resolved", true));
        ResponseEntity<Map> response = restTemplate.postForEntity(
                "/api/tasks/" + judgeId + "/complete", body, Map.class);

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(response.getBody()).containsOnlyKeys("accepted");
        assertThat(jdbcTemplate.queryForObject(
                "select count(*) from task where source_task_id = ?", Integer.class, judgeId)).isZero();
        Map<String, Object> judgeRow = jdbcTemplate.queryForMap(
                "select experiment_id, repetition from task where task_id = ?", judgeId);
        assertThat(judgeRow.get("experiment_id")).isEqualTo(experimentId);
        assertThat(judgeRow.get("repetition")).isEqualTo(1);
        assertThat(jdbcTemplate.queryForObject(
                "select count(*) from task where source_task_id = ?", Integer.class, source)).isEqualTo(1);
    }

    // ---------- fixtures & helpers ----------

    private record TestFixtures(String configId, String datasetId) {
    }

    private TestFixtures fixtures(String prefix, int instanceCount) {
        String datasetId = prefix + "-" + UUID.randomUUID();
        TestDatasets.insertDataset(jdbcTemplate, datasetId, "判分动作测试数据集", "rev-test", instanceCount);
        List<String> suffixes = List.of("a", "b", "c", "d", "e");
        for (int i = 0; i < instanceCount; i++) {
            String instanceId = prefix + "__case-" + suffixes.get(i);
            TestDatasets.addInstance(jdbcTemplate, datasetId, instanceId, TestPayloads.generate(instanceId));
        }
        return new TestFixtures(TestConfigs.create(jdbcTemplate, "判分动作"), datasetId);
    }

    private String completedExperiment(TestFixtures f) {
        String id = TestExperiments.insertExperiment(jdbcTemplate, "判分动作实验", f.configId(), f.datasetId());
        jdbcTemplate.update(
                "update experiment set status = 'completed', completed_at = now(6) where experiment_id = ?", id);
        return id;
    }

    private String succeededGenerate(TestFixtures f, String experimentId, String instanceId,
                                     int repetition, String modelPatch) {
        String taskId = TestTasks.builder(jdbcTemplate)
                .experiment(experimentId)
                .config(f.configId())
                .dataset(f.datasetId())
                .instance(instanceId)
                .repetition(repetition)
                .status("succeeded")
                .worker("worker-" + repetition)
                .payload(TestPayloads.generate(instanceId))
                .insert();
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("model_patch", modelPatch);
        try {
            jdbcTemplate.update(
                    "insert into task_result (task_id, result, completed_at) values (?, cast(? as json), now(3))",
                    taskId, JSON.writeValueAsString(result));
        } catch (Exception ex) {
            throw new IllegalStateException(ex);
        }
        return taskId;
    }

    private String terminalGenerate(TestFixtures f, String experimentId, String instanceId,
                                    int repetition, String status) {
        return TestTasks.builder(jdbcTemplate)
                .experiment(experimentId)
                .config(f.configId())
                .dataset(f.datasetId())
                .instance(instanceId)
                .repetition(repetition)
                .status(status)
                .worker("worker-" + repetition)
                .payload(TestPayloads.generate(instanceId))
                .insert();
    }

    private ResponseEntity<Map> judge(String experimentId) {
        return restTemplate.postForEntity(
                "/api/admin/experiments/" + experimentId + "/judge", null, Map.class);
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> dataOf(ResponseEntity<Map> response) {
        return (Map<String, Object>) response.getBody().get("data");
    }

    @SuppressWarnings("unchecked")
    private static List<String> judgeIdsOf(ResponseEntity<Map> response) {
        return (List<String>) dataOf(response).get("judge_task_ids");
    }

    private Map<String, Object> taskDetail(String taskId) {
        ResponseEntity<Map> response = restTemplate.getForEntity("/api/admin/tasks/" + taskId, Map.class);
        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
        return dataOf(response);
    }

    private String judgeIdOf(String sourceTaskId) {
        return jdbcTemplate.queryForObject(
                "select task_id from task where source_task_id = ?", String.class, sourceTaskId);
    }

    private static void assertError(ResponseEntity<Map> response, int code, String message) {
        assertThat(response.getBody()).containsOnlyKeys("code", "message", "data");
        assertThat(response.getBody().get("code")).isEqualTo(code);
        assertThat(response.getBody().get("message")).isEqualTo(message);
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> asMap(Object value) {
        return (Map<String, Object>) value;
    }

    private static Map<String, Object> parseMap(String json) {
        try {
            return JSON.readValue(json, Map.class);
        } catch (Exception ex) {
            throw new IllegalStateException(ex);
        }
    }
}
