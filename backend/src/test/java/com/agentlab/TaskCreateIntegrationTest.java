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
 * 01 任务创建：201 完整任务视图、宽松忽略额外字段、载荷严格校验、配置不存在 404、不幂等。
 *
 * <p>载荷取自契约示例 {@code contracts/examples/task-envelope/astropy-12907.json}，
 * 期望值直接来自该文件与规格，不由被测代码推导。
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Import(TestcontainersConfiguration.class)
class TaskCreateIntegrationTest {

    private static final String EXAMPLE_PATH = "contracts/examples/task-envelope/astropy-12907.json";

    @Autowired
    private TestRestTemplate restTemplate;

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @Test
    @DisplayName("用示例载荷创建任务返回 201 与完整任务视图")
    void createReturns201AndFullTaskView() {
        String configId = createConfig("创建任务用配置");
        Map<String, Object> examplePayload = examplePayload();

        ResponseEntity<Map> response = post(taskBody(configId, examplePayload));

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.CREATED);
        Map<String, Object> data = dataOf(response);
        assertThat(data).containsOnlyKeys(
                "task_id", "agent_config_id", "source_task_id", "executor", "payload", "status", "attempt", "created_at", "updated_at");
        assertThat(data.get("attempt")).as("新建任务 attempt 为 0").isEqualTo(0);
        assertThat(data.get("agent_config_id")).isEqualTo(configId);
        assertThat(data.get("status")).isEqualTo("pending");
        assertThat(data.get("executor")).isEqualTo("swebench_generate");
        assertThat(data.get("created_at")).isNotNull();
        assertThat(data.get("updated_at")).isNotNull();

        String taskId = String.valueOf(data.get("task_id"));
        assertThat(UUID.fromString(taskId).toString()).as("带连字符 UUID").isEqualTo(taskId);

        Map<String, Object> storedPayload = (Map<String, Object>) data.get("payload");
        assertThat(storedPayload).isEqualTo(examplePayload);
        assertThat(storedPayload).containsOnlyKeys(
                "instance_id", "image", "problem_statement", "eval_script",
                "test_patch", "test_files", "FAIL_TO_PASS", "PASS_TO_PASS");
    }

    @Test
    @DisplayName("请求体里的执行器、编号、状态与租约被宽松忽略")
    void extraBodyFieldsAreIgnored() {
        String configId = createConfig("忽略额外字段");
        Map<String, Object> body = taskBody(configId, examplePayload());
        body.put("task_id", UUID.randomUUID().toString());
        body.put("executor", "swebench_judge");
        body.put("status", "succeeded");
        body.put("lease_seconds", 9999);

        ResponseEntity<Map> response = post(body);

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.CREATED);
        Map<String, Object> data = dataOf(response);
        assertThat(data.get("executor")).isEqualTo("swebench_generate");
        assertThat(data.get("status")).isEqualTo("pending");
        assertThat(data).doesNotContainKey("lease_seconds");
        assertThat(String.valueOf(data.get("task_id"))).isNotEqualTo(body.get("task_id"));
    }

    @Test
    @DisplayName("调用方提交的时间戳被忽略，创建与详情一致")
    void timestampsAreServerGenerated() {
        String configId = createConfig("任务时间戳");
        Map<String, Object> body = taskBody(configId, examplePayload());
        body.put("created_at", "1970-01-01T00:00:00");
        body.put("updated_at", "1970-01-01T00:00:00");

        Map<String, Object> created = dataOf(post(body));
        String taskId = String.valueOf(created.get("task_id"));

        assertThat(String.valueOf(created.get("created_at"))).doesNotStartWith("1970");

        Map<String, Object> fetched = dataOfOk(getTask(taskId));
        assertThat(fetched.get("created_at")).isEqualTo(created.get("created_at"));
        assertThat(fetched.get("updated_at")).isEqualTo(created.get("updated_at"));
    }

    @Test
    @DisplayName("载荷缺字段返回 400 包装体")
    void missingPayloadFieldReturns400() {
        String configId = createConfig("缺字段");
        Map<String, Object> payload = examplePayload();
        payload.remove("eval_script");

        assertWrappedBadRequest(post(taskBody(configId, payload)));
    }

    @Test
    @DisplayName("载荷出现未知字段（含 gold patch）返回 400 包装体")
    void unknownPayloadFieldReturns400() {
        String configId = createConfig("未知字段");
        Map<String, Object> withGoldPatch = examplePayload();
        withGoldPatch.put("patch", "diff --git a/astropy/modeling/separable.py ...");
        assertWrappedBadRequest(post(taskBody(configId, withGoldPatch)));

        Map<String, Object> withUnknown = examplePayload();
        withUnknown.put("whatever", 1);
        assertWrappedBadRequest(post(taskBody(configId, withUnknown)));
    }

    @Test
    @DisplayName("载荷字段类型错误返回 400 包装体")
    void wrongPayloadFieldTypeReturns400() {
        String configId = createConfig("类型错误");

        Map<String, Object> notArray = examplePayload();
        notArray.put("test_files", "astropy/modeling/tests/test_separable.py");
        assertWrappedBadRequest(post(taskBody(configId, notArray)));

        Map<String, Object> notString = examplePayload();
        notString.put("image", 42);
        assertWrappedBadRequest(post(taskBody(configId, notString)));

        Map<String, Object> blankString = examplePayload();
        blankString.put("problem_statement", "");
        assertWrappedBadRequest(post(taskBody(configId, blankString)));

        Map<String, Object> blankElement = examplePayload();
        blankElement.put("FAIL_TO_PASS", List.of(""));
        assertWrappedBadRequest(post(taskBody(configId, blankElement)));
    }

    @Test
    @DisplayName("实例编号格式不合规返回 400 包装体")
    void malformedInstanceIdReturns400() {
        String configId = createConfig("实例编号");

        for (String bad : List.of("astropy-12907", "astropy__astropy", "__-1", "a__b_1", "astropy__astropy-12907x")) {
            Map<String, Object> payload = examplePayload();
            payload.put("instance_id", bad);
            assertWrappedBadRequest(post(taskBody(configId, payload)));
        }
    }

    @Test
    @DisplayName("空串 test_patch 与空数组 test_files / FAIL_TO_PASS / PASS_TO_PASS 被接受")
    void emptyValuesAreAccepted() {
        String configId = createConfig("空值可接受");
        Map<String, Object> payload = examplePayload();
        payload.put("test_patch", "");
        payload.put("test_files", List.of());
        payload.put("FAIL_TO_PASS", List.of());
        payload.put("PASS_TO_PASS", List.of());

        ResponseEntity<Map> response = post(taskBody(configId, payload));

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.CREATED);
        Map<String, Object> stored = (Map<String, Object>) dataOf(response).get("payload");
        assertThat(stored.get("test_patch")).isEqualTo("");
        assertThat((List<?>) stored.get("test_files")).isEmpty();
        assertThat((List<?>) stored.get("FAIL_TO_PASS")).isEmpty();
        assertThat((List<?>) stored.get("PASS_TO_PASS")).isEmpty();
    }

    @Test
    @DisplayName("引用不存在的配置返回 404 包装体且不落行")
    void missingConfigReturns404AndNoRow() {
        String missingConfigId = UUID.randomUUID().toString();
        // 实例编号在全库范围内去重，避免与其它用例落在同一实例上
        String uniqueInstanceId = "missing__config-" + (System.nanoTime() % 1_000_000_000L);
        Map<String, Object> payload = examplePayload();
        payload.put("instance_id", uniqueInstanceId);

        ResponseEntity<Map> response = post(taskBody(missingConfigId, payload));

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
        assertThat(response.getBody()).containsKey("code");
        assertThat(((Number) response.getBody().get("code")).intValue()).isNotZero();
        assertThat(String.valueOf(response.getBody().get("message"))).isEqualTo("agent 配置不存在");

        Integer rows = jdbcTemplate.queryForObject(
                "select count(*) from task where agent_config_id = ?", Integer.class, missingConfigId);
        assertThat(rows).as("不存在配置时不落行").isZero();
        Integer byInstance = jdbcTemplate.queryForObject(
                "select count(*) from task where json_unquote(json_extract(payload, '$.instance_id')) = ?",
                Integer.class, uniqueInstanceId);
        assertThat(byInstance).as("载荷没有被写入任何行").isZero();
    }

    @Test
    @DisplayName("重复提交同一实例产生两条任务，不做幂等")
    void duplicateSubmissionCreatesTwoTasks() {
        String configId = createConfig("重复提交");
        Map<String, Object> payload = examplePayload();

        String first = String.valueOf(dataOf(post(taskBody(configId, payload))).get("task_id"));
        String second = String.valueOf(dataOf(post(taskBody(configId, payload))).get("task_id"));

        assertThat(first).isNotEqualTo(second);
        Integer rows = jdbcTemplate.queryForObject(
                "select count(*) from task where agent_config_id = ?", Integer.class, configId);
        assertThat(rows).isEqualTo(2);
    }

    // ---------- helpers ----------

    private ResponseEntity<Map> post(Map<String, Object> body) {
        return restTemplate.postForEntity("/api/admin/tasks", body, Map.class);
    }

    private ResponseEntity<Map> getTask(String taskId) {
        return restTemplate.getForEntity("/api/admin/tasks/" + taskId, Map.class);
    }

    private String createConfig(String name) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("name", name);
        body.put("config", Map.of("tools", "Read"));
        ResponseEntity<Map> response = restTemplate.postForEntity("/api/admin/agent-configs", body, Map.class);
        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.CREATED);
        return String.valueOf(((Map<String, Object>) response.getBody().get("data")).get("agent_config_id"));
    }

    private static Map<String, Object> taskBody(String configId, Map<String, Object> payload) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("agent_config_id", configId);
        body.put("payload", payload);
        return body;
    }

    /** 从契约示例文件里取出 {@code payload} 一份新拷贝，避免测试间互相污染。 */
    @SuppressWarnings("unchecked")
    private static Map<String, Object> examplePayload() {
        try {
            String json = Files.readString(exampleFile());
            Map<String, Object> envelope = new com.fasterxml.jackson.databind.ObjectMapper()
                    .readValue(json, Map.class);
            return new LinkedHashMap<>((Map<String, Object>) envelope.get("payload"));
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

    private static Map<String, Object> dataOf(ResponseEntity<Map> response) {
        assertThat(response.getStatusCode()).as("成功响应").isEqualTo(HttpStatus.CREATED);
        Map<String, Object> body = response.getBody();
        assertThat(body).containsEntry("code", 0);
        Object data = body.get("data");
        assertThat(data).as("包装体的 data").isInstanceOf(Map.class);
        return (Map<String, Object>) data;
    }

    /** 详情返回 200，与创建共用同样的包装形状。 */
    private static Map<String, Object> dataOfOk(ResponseEntity<Map> response) {
        assertThat(response.getStatusCode()).as("详情响应").isEqualTo(HttpStatus.OK);
        Map<String, Object> body = response.getBody();
        assertThat(body).containsEntry("code", 0);
        Object data = body.get("data");
        assertThat(data).as("包装体的 data").isInstanceOf(Map.class);
        return (Map<String, Object>) data;
    }

    private static void assertWrappedBadRequest(ResponseEntity<Map> response) {
        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        Map<String, Object> body = response.getBody();
        assertThat(body).as("错误体也是包装形状").containsKey("code");
        assertThat(((Number) body.get("code")).intValue()).isNotZero();
        assertThat(String.valueOf(body.get("message"))).isNotBlank();
    }
}
