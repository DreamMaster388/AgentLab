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
 * 04 任务绑定数据集实例：创建任务只认配置编号 + 数据集编号 + 实例编号，载荷由平台从
 * {@code dataset_instance.data} 解析；旧的手写 {@code payload} 不再支持。
 *
 * <p>期望值来自契约示例与规格：任务视图带数据集编号与实例编号、载荷等于实例原始样本；
 * 缺字段 400、实例不存在 404「数据集实例不存在」、配置不存在 404。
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
    @DisplayName("按数据集实例创建任务：201、任务视图带两列、载荷等于实例 data")
    void createResolvesPayloadFromDatasetInstance() {
        String configId = createConfig("创建任务用配置");
        String datasetId = "ct-" + Long.toHexString(System.nanoTime());
        String instanceId = "ct__case-1";
        Map<String, Object> instanceData = examplePayload();
        createInstance(datasetId, instanceId, instanceData);

        ResponseEntity<Map> response = post(taskBody(configId, datasetId, instanceId));

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.CREATED);
        Map<String, Object> data = dataOf(response);
        assertThat(data).containsOnlyKeys(
                "task_id", "agent_config_id", "source_task_id", "dataset_id", "instance_id",
                "executor", "payload", "status", "attempt", "created_at", "updated_at");
        assertThat(data.get("attempt")).as("新建任务 attempt 为 0").isEqualTo(0);
        assertThat(data.get("agent_config_id")).isEqualTo(configId);
        assertThat(data.get("dataset_id")).isEqualTo(datasetId);
        assertThat(data.get("instance_id")).isEqualTo(instanceId);
        assertThat(data.get("status")).isEqualTo("pending");
        assertThat(data.get("executor")).isEqualTo("swebench_generate");
        assertThat(data.get("created_at")).isNotNull();
        assertThat(data.get("updated_at")).isNotNull();

        String taskId = String.valueOf(data.get("task_id"));
        assertThat(UUID.fromString(taskId).toString()).as("带连字符 UUID").isEqualTo(taskId);

        Map<String, Object> storedPayload = (Map<String, Object>) data.get("payload");
        assertThat(storedPayload).isEqualTo(instanceData);
        assertThat(storedPayload).containsOnlyKeys(
                "instance_id", "image", "problem_statement", "eval_script",
                "test_patch", "FAIL_TO_PASS", "PASS_TO_PASS",
                "repo", "version", "log_parser", "eval_type",
                "base_commit", "environment_setup_commit", "created_at", "difficulty", "hints_text");
    }

    @Test
    @DisplayName("请求体里的执行器、编号、状态与租约被宽松忽略")
    void extraBodyFieldsAreIgnored() {
        String configId = createConfig("忽略额外字段");
        String datasetId = "ct-" + Long.toHexString(System.nanoTime());
        createInstance(datasetId, "ct__extra-1", examplePayload());
        Map<String, Object> body = taskBody(configId, datasetId, "ct__extra-1");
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
    @DisplayName("旧的手写 payload 字段不再支持、传入被忽略")
    void legacyPayloadFieldIsIgnored() {
        String configId = createConfig("旧载荷字段");
        String datasetId = "ct-" + Long.toHexString(System.nanoTime());
        Map<String, Object> instanceData = examplePayload();
        createInstance(datasetId, "ct__legacy-1", instanceData);

        Map<String, Object> body = taskBody(configId, datasetId, "ct__legacy-1");
        body.put("payload", Map.of("whatever", 1));

        ResponseEntity<Map> response = post(body);

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.CREATED);
        assertThat((Map<String, Object>) dataOf(response).get("payload")).isEqualTo(instanceData);
    }

    @Test
    @DisplayName("调用方提交的时间戳被忽略，创建与详情一致")
    void timestampsAreServerGenerated() {
        String configId = createConfig("任务时间戳");
        String datasetId = "ct-" + Long.toHexString(System.nanoTime());
        createInstance(datasetId, "ct__ts-1", examplePayload());
        Map<String, Object> body = taskBody(configId, datasetId, "ct__ts-1");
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
    @DisplayName("缺 dataset_id 或 instance_id 返回 400 包装体且不落行")
    void missingDatasetOrInstanceReturns400() {
        String configId = createConfig("缺数据集字段");
        String datasetId = "ct-" + Long.toHexString(System.nanoTime());
        createInstance(datasetId, "ct__req-1", examplePayload());

        for (Map<String, Object> body : List.of(
                bodyWith(configId, null, "ct__req-1"),
                bodyWith(configId, null, null),
                bodyWith(configId, "", "ct__req-1"),
                bodyWith(configId, datasetId, ""),
                bodyWith(configId, datasetId, null))) {
            assertWrappedBadRequest(post(body));
        }
        Integer rows = jdbcTemplate.queryForObject(
                "select count(*) from task where agent_config_id = ?", Integer.class, configId);
        assertThat(rows).isZero();
    }

    @Test
    @DisplayName("数据集实例不存在返回 404「数据集实例不存在」且不落行")
    void missingInstanceReturns404() {
        String configId = createConfig("缺实例");

        ResponseEntity<Map> response = post(taskBody(configId, "no-such-dataset-xyz", "a__b-1"));

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
        assertThat(response.getBody()).containsEntry("code", 404);
        assertThat(String.valueOf(response.getBody().get("message"))).isEqualTo("数据集实例不存在");
        assertThat(response.getBody().get("data")).isNull();
        Integer rows = jdbcTemplate.queryForObject(
                "select count(*) from task where agent_config_id = ?", Integer.class, configId);
        assertThat(rows).isZero();
    }

    @Test
    @DisplayName("引用不存在的配置返回 404 包装体且不落行")
    void missingConfigReturns404AndNoRow() {
        String missingConfigId = UUID.randomUUID().toString();
        String datasetId = "ct-" + Long.toHexString(System.nanoTime());
        String instanceId = "ct__noconfig-1";
        createInstance(datasetId, instanceId, examplePayload());

        ResponseEntity<Map> response = post(taskBody(missingConfigId, datasetId, instanceId));

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
        assertThat(response.getBody()).containsKey("code");
        assertThat(((Number) response.getBody().get("code")).intValue()).isNotZero();
        assertThat(String.valueOf(response.getBody().get("message"))).isEqualTo("agent 配置不存在");

        Integer rows = jdbcTemplate.queryForObject(
                "select count(*) from task where agent_config_id = ?", Integer.class, missingConfigId);
        assertThat(rows).as("不存在配置时不落行").isZero();
    }

    @Test
    @DisplayName("重复提交同一实例产生两条任务，不做幂等")
    void duplicateSubmissionCreatesTwoTasks() {
        String configId = createConfig("重复提交");
        String datasetId = "ct-" + Long.toHexString(System.nanoTime());
        createInstance(datasetId, "ct__dup-1", examplePayload());

        String first = String.valueOf(dataOf(post(taskBody(configId, datasetId, "ct__dup-1"))).get("task_id"));
        String second = String.valueOf(dataOf(post(taskBody(configId, datasetId, "ct__dup-1"))).get("task_id"));

        assertThat(first).isNotEqualTo(second);
        Integer rows = jdbcTemplate.queryForObject(
                "select count(*) from task where agent_config_id = ?", Integer.class, configId);
        assertThat(rows).isEqualTo(2);
    }

    @Test
    @DisplayName("实例样本混入未知字段（含金标 patch）时创建任务 400，不落行")
    void invalidInstanceDataReturns400() {
        String configId = createConfig("坏实例样本");
        String datasetId = "ct-" + Long.toHexString(System.nanoTime());
        Map<String, Object> withGoldPatch = examplePayload();
        withGoldPatch.put("patch", "diff --git a/x b/x");
        createInstance(datasetId, "ct__bad-1", withGoldPatch);

        assertWrappedBadRequest(post(taskBody(configId, datasetId, "ct__bad-1")));
        Integer rows = jdbcTemplate.queryForObject(
                "select count(*) from task where agent_config_id = ?", Integer.class, configId);
        assertThat(rows).isZero();
    }

    // ---------- helpers ----------

    private void createInstance(String datasetId, String instanceId, Map<String, Object> data) {
        TestDatasets.ensure(jdbcTemplate);
        jdbcTemplate.update("insert into dataset (id, name, revision, instance_count) values (?, ?, ?, ?)",
                datasetId, "数据集 " + datasetId, "rev-test", 1);
        jdbcTemplate.update(
                "insert into dataset_instance (id, dataset_id, instance_id, data) values (?, ?, ?, cast(? as json))",
                datasetId + ":" + instanceId, datasetId, instanceId, jsonOf(data));
    }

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

    private static Map<String, Object> bodyWith(String configId, String datasetId, String instanceId) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("agent_config_id", configId);
        if (datasetId != null) {
            body.put("dataset_id", datasetId);
        }
        if (instanceId != null) {
            body.put("instance_id", instanceId);
        }
        return body;
    }

    private static Map<String, Object> taskBody(String configId, String datasetId, String instanceId) {
        return bodyWith(configId, datasetId, instanceId);
    }

    private static String jsonOf(Map<String, Object> map) {
        try {
            return new com.fasterxml.jackson.databind.ObjectMapper().writeValueAsString(map);
        } catch (Exception ex) {
            throw new IllegalStateException(ex);
        }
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
