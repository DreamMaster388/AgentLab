package com.agentlab;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.context.annotation.Import;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 01 领取一条任务：命中返回信封裸对象、租约 60 秒、库里置为已领；
 * 无匹配任务 204；请求体不合规立即 400；错误体只含 detail。
 *
 * <p>期望值来自契约与规格：信封五个键、租约默认 60、载荷原样透出，
 * 不由被测代码推导。
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Import(TestcontainersConfiguration.class)
class TaskClaimIntegrationTest {

    private static final String EXAMPLE_PATH = "contracts/examples/task-envelope/astropy-12907.json";

    @Autowired
    private TestRestTemplate restTemplate;

    @Autowired
    private JdbcTemplate jdbcTemplate;

    /**
     * 清空可领取行：领取不定序，其它用例留下的 pending / expired 行会让
     * 「我建的那条被领到」这类断言失效。已领与终态的行仍保留以便追溯。
     */
    @BeforeEach
    void drainPendingTasks() {
        // 判分任务自引用外键 RESTRICT：先删判分任务（及其结果行），再删可领取的生成任务
        jdbcTemplate.update("delete from task_result where task_id in "
                + "(select task_id from (select task_id from task where source_task_id is not null) t)");
        jdbcTemplate.update("delete from task where source_task_id is not null");
        jdbcTemplate.update("delete from task where status in ('pending', 'expired')");
    }

    @Test
    @DisplayName("领取命中返回 200 与信封裸对象，六个键齐全且载荷原样透出")
    void claimReturnsEnvelope() {
        String configId = createConfig("领取信封");
        Map<String, Object> payload = examplePayload();
        String taskId = createTask(configId, payload);

        ResponseEntity<Map> response = claim(capability("worker-a", "swebench_generate"));

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
        Map<String, Object> envelope = response.getBody();
        assertThat(envelope).containsOnlyKeys(
                "task_id", "agent_config_id", "executor", "payload", "attempt", "lease_seconds");
        assertThat(envelope.get("task_id")).isEqualTo(taskId);
        assertThat(envelope.get("agent_config_id")).isEqualTo(configId);
        assertThat(envelope.get("executor")).isEqualTo("swebench_generate");
        assertThat(((Number) envelope.get("attempt")).intValue()).isEqualTo(1);
        assertThat(((Number) envelope.get("lease_seconds")).doubleValue()).isEqualTo(60.0);

        Map<String, Object> envelopePayload = (Map<String, Object>) envelope.get("payload");
        assertThat(envelopePayload).isEqualTo(payload);
        assertThat(envelopePayload).doesNotContainKey("patch");
    }

    @Test
    @DisplayName("领取成功后库里置为已领，三个归属列非空且租约由数据库时钟算出 60 秒")
    void claimMarksTaskClaimed() {
        String configId = createConfig("领取落库");
        String taskId = createTask(configId, examplePayload());

        assertThat(claim(capability("worker-clock", "swebench_generate")).getStatusCode())
                .isEqualTo(HttpStatus.OK);

        Map<String, Object> row = jdbcTemplate.queryForMap(
                "select status, attempt, worker_id, claimed_at, lease_expires_at, "
                        + "timestampdiff(microsecond, claimed_at, lease_expires_at) / 1000000 as lease_seconds "
                        + "from task where task_id = ?",
                taskId);
        assertThat(row.get("status")).isEqualTo("claimed");
        assertThat(((Number) row.get("attempt")).intValue()).isEqualTo(1);
        assertThat(row.get("worker_id")).isEqualTo("worker-clock");
        assertThat(row.get("claimed_at")).isNotNull();
        assertThat(row.get("lease_expires_at")).isNotNull();
        assertThat(((Number) row.get("lease_seconds")).doubleValue()).isEqualTo(60.0);
    }

    @Test
    @DisplayName("管理端详情能看见任务已不再待领取")
    void claimedTaskIsNoLongerPendingInAdminView() {
        String configId = createConfig("领取后管理端");
        String taskId = createTask(configId, examplePayload());

        claim(capability("worker-admin", "swebench_generate"));

        ResponseEntity<Map> detail = restTemplate.getForEntity("/api/admin/tasks/" + taskId, Map.class);
        Map<String, Object> data = (Map<String, Object>) detail.getBody().get("data");
        assertThat(data.get("status")).isEqualTo("claimed");
    }

    @Test
    @DisplayName("wait_seconds 为 0 时只试一次，无任务立刻 204 且无响应体")
    void zeroWaitReturnsImmediately() {
        Map<String, Object> body = capability("worker-zero", "swebench_generate");
        long startedAt = System.currentTimeMillis();

        ResponseEntity<Map> response = claim(body);

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.NO_CONTENT);
        assertThat(System.currentTimeMillis() - startedAt).isLessThan(1000);
    }

    @Test
    @DisplayName("worker 未声明队列里的执行器时不误领，任务仍是待领取")
    void executorMismatchReturns204() {
        String configId = createConfig("执行器不匹配");
        String taskId = createTask(configId, examplePayload());

        ResponseEntity<Map> response = claim(capability("worker-mismatch", "swebench_judge"));

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.NO_CONTENT);
        assertThat(statusOf(taskId)).isEqualTo("pending");
    }

    @Test
    @DisplayName("同一 worker 连续领取两次不会拿到同一条任务")
    void secondClaimDoesNotReturnSameTask() {
        String configId = createConfig("领取两次");
        String taskId = createTask(configId, examplePayload());

        Map<String, Object> first = claim(capability("worker-twice", "swebench_generate")).getBody();
        assertThat(first.get("task_id")).isEqualTo(taskId);

        ResponseEntity<Map> second = claim(capability("worker-twice", "swebench_generate"));
        assertThat(second.getStatusCode()).isEqualTo(HttpStatus.NO_CONTENT);
    }

    @Test
    @DisplayName("请求体不合规返回 400 裸错误体，且不改动任何任务")
    void invalidRequestsReturn400() {
        String configId = createConfig("请求体不合规");
        String taskId = createTask(configId, examplePayload());

        List<Map<String, Object>> invalidBodies = List.of(
                Map.of(),
                Map.of("executors", List.of("swebench_generate")),
                Map.of("worker_id", "w", "executors", List.of()),
                Map.of("worker_id", "w", "executors", List.of("swebench_generate"), "wait_seconds", -1),
                Map.of("worker_id", "w", "executors", List.of("swebench_generate"), "wait_seconds", 61),
                Map.of("worker_id", "w", "executors", List.of("swebench_generate"), "wait_seconds", "30"),
                Map.of("worker_id", "", "executors", List.of("swebench_generate")),
                Map.of("worker_id", "w", "executors", "swebench_generate")
        );

        for (Map<String, Object> body : invalidBodies) {
            ResponseEntity<Map> response = claim(body);
            assertThat(response.getStatusCode()).as("请求体 %s", body).isEqualTo(HttpStatus.BAD_REQUEST);
            Map<String, Object> error = response.getBody();
            assertThat(error).as("错误体只含 detail").containsOnlyKeys("detail");
            assertThat(String.valueOf(error.get("detail"))).isNotBlank();
        }

        assertThat(statusOf(taskId)).as("非法请求不消耗任务").isEqualTo("pending");
    }

    @Test
    @DisplayName("未知执行器、重复执行器与多余字段都不拒绝：匹配不到就 204，其余照常领取")
    void harmlessCapabilityExtrasAreIgnored() {
        String configId = createConfig("能力声明宽松");
        String taskId = createTask(configId, examplePayload());

        ResponseEntity<Map> unknown = claim(Map.of(
                "worker_id", "w-unknown",
                "executors", List.of("unknown_executor"),
                "wait_seconds", 0));
        assertThat(unknown.getStatusCode()).isEqualTo(HttpStatus.NO_CONTENT);
        assertThat(statusOf(taskId)).isEqualTo("pending");

        ResponseEntity<Map> accepted = claim(Map.of(
                "worker_id", "w-duplicate",
                "executors", List.of("swebench_generate", "swebench_generate"),
                "wait_seconds", 0,
                "unknown_field", 1));
        assertThat(accepted.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(accepted.getBody().get("task_id")).isEqualTo(taskId);
    }

    @Test
    @DisplayName("wait_seconds 超出可表示范围的数字返回 400，而不是 500")
    void hugeWaitSecondsNumberReturns400() {
        String configId = createConfig("超大等待时长");
        String taskId = createTask(configId, examplePayload());

        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);
        String rawBody = "{\"worker_id\":\"w\",\"executors\":[\"swebench_generate\"],\"wait_seconds\":1e309}";

        ResponseEntity<Map> response = restTemplate.exchange(
                "/api/tasks/claim", HttpMethod.POST, new HttpEntity<>(rawBody, headers), Map.class);

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(response.getBody()).containsOnlyKeys("detail");
        assertThat(statusOf(taskId)).as("非法请求不消耗任务").isEqualTo("pending");
    }

    // ---------- helpers ----------

    private ResponseEntity<Map> claim(Map<String, Object> body) {
        return restTemplate.postForEntity("/api/tasks/claim", body, Map.class);
    }

    /**
     * 短轮询能力声明：本类的用例都在验证「有没有领到」，不应因默认的等待时长拖慢测试。
     * 长轮询行为另有专门的用例覆盖。
     */
    private static Map<String, Object> capability(String workerId, String executor) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("worker_id", workerId);
        body.put("executors", List.of(executor));
        body.put("wait_seconds", 0);
        return body;
    }

    private String statusOf(String taskId) {
        return jdbcTemplate.queryForObject("select status from task where task_id = ?", String.class, taskId);
    }

    private String createConfig(String name) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("name", name);
        body.put("config", Map.of("tools", "Read"));
        ResponseEntity<Map> response = restTemplate.postForEntity("/api/admin/agent-configs", body, Map.class);
        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.CREATED);
        return String.valueOf(((Map<String, Object>) response.getBody().get("data")).get("agent_config_id"));
    }

    /** 任务只能由实验展开产生：为该样本建数据集实例，再展成 N=1、R=1 的实验。 */
    private String createTask(String configId, Map<String, Object> payload) {
        String datasetId = TestDatasets.createDatasetFor(jdbcTemplate, payload);
        return TestExperiments.createSingleTask(restTemplate, jdbcTemplate, configId, datasetId);
    }

    /** 从契约示例文件里取出 {@code payload} 一份新拷贝，实例编号加上唯一后缀避免跨用例干扰。 */
    @SuppressWarnings("unchecked")
    private static Map<String, Object> examplePayload() {
        try {
            String json = Files.readString(exampleFile());
            Map<String, Object> envelope = new com.fasterxml.jackson.databind.ObjectMapper()
                    .readValue(json, Map.class);
            Map<String, Object> payload = new LinkedHashMap<>((Map<String, Object>) envelope.get("payload"));
            payload.put("instance_id", "claim__case-" + Math.abs(UUID.randomUUID().getLeastSignificantBits() % 1_000_000_000L));
            return payload;
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    private static Path exampleFile() {
        Path dir = Path.of(System.getProperty("user.dir")).toAbsolutePath();
        for (Path candidate = dir; candidate != null; candidate = candidate.getParent()) {
            Path file = candidate.resolve(EXAMPLE_PATH);
            if (Files.isReadable(file)) {
                return file;
            }
        }
        throw new IllegalStateException("找不到契约示例文件 " + EXAMPLE_PATH);
    }
}
