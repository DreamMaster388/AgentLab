package com.agentlab;

import com.agentlab.service.ExperimentCompletionSweeper;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Import;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 08 mock worker 端到端验证：真实 MySQL + Flyway + 随机端口启动服务，拉起两个 mock worker
 * 子进程（先生成、后判分），跑通「创建实验展开生成任务 → 生成 worker 领取并续租 →
 * 实验完成后管理端按实验触发判分 → 判分 worker 领取续租 → 判分 ok 带 resolved」。
 *
 * <p>期望值来自规格：两个终态成功、判分任务关联来源、数据集/实例两列一致、17 字段载荷、
 * 全程续租（lease_expires_at 相对 claimed_at 被心跳推过 60 秒）。用系统 python3 跑脚本
 * （脚本只需 requests，不依赖 agent_env）。
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Import(TestcontainersConfiguration.class)
class MockWorkerEndToEndIntegrationTest {

    private static final ObjectMapper JSON = new ObjectMapper();

    private final List<Process> spawned = new ArrayList<>();

    private String createdDatasetId;

    @LocalServerPort
    private int port;

    @Autowired
    private TestRestTemplate restTemplate;

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @Autowired
    private ExperimentCompletionSweeper experimentCompletionSweeper;

    @AfterEach
    void cleanUp() {
        for (Process process : spawned) {
            process.destroyForcibly();
        }
        spawned.clear();
        if (createdDatasetId != null) {
            jdbcTemplate.update("delete from task_result where task_id in "
                    + "(select task_id from (select task_id from task where dataset_id = ?) t)",
                    createdDatasetId);
            // 判分任务通过 source_task_id 引用生成任务，先删判分任务再删剩余任务
            jdbcTemplate.update(
                    "delete from task where source_task_id is not null and dataset_id = ?",
                    createdDatasetId);
            jdbcTemplate.update("delete from task where dataset_id = ?", createdDatasetId);
            // 实验也引用着数据集：任务删干净的下一步是把本次实验行删掉，否则外键挡住删数据集
            jdbcTemplate.update("delete from experiment where dataset_id = ? and experiment_id <> ?",
                    createdDatasetId, TestExperiments.SHARED_EXPERIMENT_ID);
            jdbcTemplate.update("delete from dataset_instance where dataset_id = ?", createdDatasetId);
            jdbcTemplate.update("delete from dataset where id = ?", createdDatasetId);
            createdDatasetId = null;
        }
    }

    @Test
    @DisplayName("两个并发 mock worker 跑通生成 → 判分完整链路，两个任务均成功且全程有续租")
    void twoMockWorkersRunFullChain() throws Exception {
        Path python = findPython();
        Assumptions.assumeTrue(python != null, "本机找不到 python3 + requests，跳过 mock worker 用例");
        Path repoRoot = repoRoot();

        // 清掉其它用例留下的可领取行与判分任务：两个 mock worker 是共享队列的，避免它们领走别人的活
        jdbcTemplate.update("delete from task_result where task_id in "
                + "(select task_id from (select task_id from task) t)");
        jdbcTemplate.update("delete from task where source_task_id is not null");
        jdbcTemplate.update("delete from task where status in ('pending', 'expired')");

        String datasetId = "mwe2e-" + Long.toHexString(System.nanoTime());
        createdDatasetId = datasetId;
        String instanceId = "mwe2e__case-1";
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("instance_id", instanceId);
        data.put("image", "swebench/example:latest");
        data.put("problem_statement", "mock worker e2e 问题");
        data.put("eval_script", "source /opt/miniconda3/bin/activate");
        data.put("test_patch", "");
        data.put("FAIL_TO_PASS", List.of("tests/test_x.py::test_ok"));
        data.put("PASS_TO_PASS", List.of("tests/test_x.py::test_keep"));
        data.put("repo", "astropy/astropy");
        data.put("version", "4.3");
        data.put("log_parser", "parse_log_astropy");
        data.put("eval_type", "pass_and_fail");
        data.put("base_commit", "d16bfe05a744909de4b27f5875fe0d4ed41ce607");
        data.put("environment_setup_commit", "298ccb478e6bf092953bca67a3d29dc6c35f6752");
        data.put("created_at", "2022-03-03T15:14:54Z");
        data.put("difficulty", "15 min - 1 hour");
        data.put("hints_text", "");
        TestDatasets.insertInstance(jdbcTemplate, datasetId, instanceId, JSON.writeValueAsString(data));

        String configId = createConfig("mock 链路");
        String experimentId = TestExperiments.createExperiment(restTemplate, configId, datasetId, 1, 1);
        String generateTaskId = TestExperiments.onlyTaskOf(jdbcTemplate, experimentId);

        String baseUrl = "http://127.0.0.1:" + port;
        startWorker(python, repoRoot, baseUrl, "mock-gen-" + UUID.randomUUID().toString().substring(0, 6),
                "swebench_generate");

        waitForStatus(generateTaskId, "succeeded", 40);
        assertThat(jdbcTemplate.queryForObject(
                "select count(*) from task where source_task_id = ?", Integer.class, generateTaskId)).isZero();

        experimentCompletionSweeper.sweepOnce();
        assertThat(jdbcTemplate.queryForObject(
                "select status from experiment where experiment_id = ?", String.class, experimentId))
                .isEqualTo("completed");

        ResponseEntity<Map> judgeResponse = restTemplate.postForEntity(
                "/api/admin/experiments/" + experimentId + "/judge", null, Map.class);
        assertThat(judgeResponse.getStatusCode()).as("触发判分应 200：%s", judgeResponse.getBody())
                .isEqualTo(HttpStatus.OK);
        @SuppressWarnings("unchecked")
        Map<String, Object> judgeData = (Map<String, Object>) judgeResponse.getBody().get("data");
        @SuppressWarnings("unchecked")
        List<String> judgeIds = (List<String>) judgeData.get("judge_task_ids");
        assertThat(judgeIds).hasSize(1);
        String judgeTaskId = judgeIds.get(0);

        startWorker(python, repoRoot, baseUrl, "mock-judge-" + UUID.randomUUID().toString().substring(0, 6),
                "swebench_judge");

        waitForStatus(judgeTaskId, "succeeded", 40);

        assertThat(statusOf(generateTaskId)).isEqualTo("succeeded");
        assertThat(statusOf(judgeTaskId)).isEqualTo("succeeded");

        assertThat(countResults(generateTaskId)).isEqualTo(1);
        assertThat(countResults(judgeTaskId)).isEqualTo(1);

        Map<String, Object> judgeRow = jdbcTemplate.queryForMap(
                "select source_task_id, dataset_id, instance_id, payload from task where task_id = ?",
                judgeTaskId);
        assertThat(judgeRow.get("source_task_id")).isEqualTo(generateTaskId);
        assertThat(judgeRow.get("dataset_id")).isEqualTo(datasetId);
        assertThat(judgeRow.get("instance_id")).isEqualTo(instanceId);

        @SuppressWarnings("unchecked")
        Map<String, Object> judgePayload = JSON.readValue(String.valueOf(judgeRow.get("payload")), Map.class);
        assertThat(judgePayload).containsOnlyKeys(
                "instance_id", "image", "problem_statement", "eval_script",
                "test_patch", "FAIL_TO_PASS", "PASS_TO_PASS",
                "repo", "version", "log_parser", "eval_type",
                "base_commit", "environment_setup_commit", "created_at", "difficulty", "hints_text",
                "model_patch");
        assertThat(judgePayload.get("model_patch")).isInstanceOf(String.class);

        // 全程有续租：心跳把 lease_expires_at 推过了「claimed_at + 60s」（无心跳时恰好 60 秒）
        for (String taskId : List.of(generateTaskId, judgeTaskId)) {
            Double span = jdbcTemplate.queryForObject(
                    "select timestampdiff(microsecond, claimed_at, lease_expires_at) / 1000000 from task where task_id = ?",
                    Double.class, taskId);
            assertThat(span).as("任务 %s 的续租跨度 > 60 秒", taskId).isGreaterThan(60.0);
        }

        Map<String, Object> judgeResult = resultOf(judgeTaskId);
        assertThat(judgeResult.get("resolved")).isEqualTo(true);
        assertThat(judgeResult.get("instance_id")).isEqualTo(instanceId);
    }

    // ---------- helpers ----------

    private void startWorker(Path python, Path repoRoot, String baseUrl, String workerId, String executor)
            throws IOException {
        ProcessBuilder builder = new ProcessBuilder(
                python.toString(), "scripts/mock_worker.py",
                "--base-url", baseUrl,
                "--worker-id", workerId,
                "--executors", executor,
                "--work-seconds", "1.5",
                "--heartbeat-interval", "0.3",
                "--count", "0",
                "--poll-interval", "0.5");
        builder.directory(repoRoot.toFile());
        builder.redirectErrorStream(true);
        Process process = builder.start();
        spawned.add(process);
    }

    private void waitForStatus(String taskId, String expectedStatus, int timeoutSeconds) throws InterruptedException {
        long deadline = System.nanoTime() + timeoutSeconds * 1_000_000_000L;
        while (System.nanoTime() < deadline) {
            if (statusOf(taskId).equals(expectedStatus)) {
                return;
            }
            Thread.sleep(300);
        }
        throw new AssertionError("超时未等到任务 " + taskId + " 达到 " + expectedStatus + ": " + workerOutput());
    }

    private String workerOutput() {
        StringBuilder out = new StringBuilder();
        for (Process process : spawned) {
            try {
                out.append(new String(process.getInputStream().readAllBytes()));
            } catch (IOException e) {
                out.append("<no output: ").append(e.getMessage()).append(">");
            }
        }
        return out.toString();
    }

    private String createConfig(String name) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("name", name);
        body.put("config", Map.of("tools", "Read"));
        ResponseEntity<Map> response = restTemplate.postForEntity("/api/admin/agent-configs", body, Map.class);
        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.CREATED);
        @SuppressWarnings("unchecked")
        Map<String, Object> data = (Map<String, Object>) response.getBody().get("data");
        return String.valueOf(data.get("agent_config_id"));
    }

    private String statusOf(String taskId) {
        return jdbcTemplate.queryForObject("select status from task where task_id = ?", String.class, taskId);
    }

    private int countResults(String taskId) {
        return jdbcTemplate.queryForObject(
                "select count(*) from task_result where task_id = ?", Integer.class, taskId);
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> resultOf(String taskId) {
        String json = jdbcTemplate.queryForObject(
                "select result from task_result where task_id = ?", String.class, taskId);
        try {
            return JSON.readValue(json, Map.class);
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
    }

    private static Path findPython() {
        for (String candidate : new String[]{"/usr/bin/python3", "/usr/local/bin/python3"}) {
            Path path = Path.of(candidate);
            if (Files.isExecutable(path)) {
                return path;
            }
        }
        return null;
    }

    private static Path repoRoot() {
        Path dir = Path.of(System.getProperty("user.dir")).toAbsolutePath();
        for (Path candidate = dir; candidate != null; candidate = candidate.getParent()) {
            if (Files.isRegularFile(candidate.resolve("scripts/mock_worker.py"))) {
                return candidate;
            }
        }
        throw new IllegalStateException("找不到仓库根目录（scripts/mock_worker.py）");
    }
}
