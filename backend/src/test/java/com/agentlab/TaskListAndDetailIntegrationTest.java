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

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 02 管理端任务列表与详情：分页默认值与夹紧、只出元数据、倒序、详情含载荷、404。
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Import(TestcontainersConfiguration.class)
class TaskListAndDetailIntegrationTest {

    @Autowired
    private TestRestTemplate restTemplate;

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @Test
    @DisplayName("列表返回 page/size/total/items，缺省第 1 页每页 20 条")
    void listReturnsPagingEnvelopeWithDefaults() {
        String configId = createConfig("列表默认值");
        createTask(configId, payload("astropy__astropy-12907"));

        Map<String, Object> page = dataOfOk(get("/api/admin/tasks"));

        assertThat(page).containsOnlyKeys("page", "size", "total", "items");
        assertThat(page.get("page")).isEqualTo(1);
        assertThat(page.get("size")).isEqualTo(20);
        assertThat(((Number) page.get("total")).longValue()).isPositive();
    }

    @Test
    @DisplayName("越界参数被夹紧：size 超上限夹到 100，page 小于 1 夹到 1")
    void outOfRangeParamsAreClamped() {
        ResponseEntity<Map> tooLarge = get("/api/admin/tasks?page=0&size=9999");
        assertThat(tooLarge.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(dataOfOk(tooLarge).get("page")).isEqualTo(1);
        assertThat(dataOfOk(tooLarge).get("size")).isEqualTo(100);

        ResponseEntity<Map> negative = get("/api/admin/tasks?page=-5&size=-1");
        assertThat(negative.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(dataOfOk(negative).get("page")).isEqualTo(1);
        assertThat(((Number) dataOfOk(negative).get("size")).intValue()).isPositive();
    }

    @Test
    @DisplayName("非数字或超出 int 的分页参数返回 400 包装体，而不是 500")
    void malformedPagingParamsReturn400() {
        for (String param : List.of("page", "size")) {
            ResponseEntity<Map> response = get("/api/admin/tasks?" + param + "=abc");

            assertThat(response.getStatusCode()).as(param).isEqualTo(HttpStatus.BAD_REQUEST);
            assertThat(response.getBody()).as(param).containsEntry("code", 400);
            assertThat(String.valueOf(response.getBody().get("message"))).as(param).contains(param);
        }

        ResponseEntity<Map> huge = get("/api/admin/tasks?page=99999999999");
        assertThat(huge.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(huge.getBody()).containsEntry("code", 400);
    }

    @Test
    @DisplayName("列表项只有六个元数据字段，不含载荷与配置名")
    void listItemsAreMetadataOnly() {
        String configId = createConfig("列表元数据");
        String taskId = createTask(configId, payload("astropy__astropy-12907"));

        Map<String, Object> item = findItem(taskId);

        assertThat(item).containsOnlyKeys(
                "task_id", "agent_config_id", "source_task_id", "dataset_id", "instance_id", "executor", "status", "attempt", "created_at", "updated_at");
        assertThat(item.get("attempt")).as("新建任务 attempt 为 0").isEqualTo(0);
        assertThat(item).doesNotContainKeys("payload", "agent_config_name", "lease_seconds");
    }

    @Test
    @DisplayName("列表按创建时间倒序，最新的在前")
    void listIsOrderedByCreatedAtDesc() {
        String configId = createConfig("任务列表排序-" + System.nanoTime());
        List<String> created = new ArrayList<>();
        for (int i = 0; i < 3; i++) {
            created.add(createTask(configId, payload("astropy__astropy-1290" + i)));
        }

        List<Map<String, Object>> items = itemsOf(dataOfOk(get("/api/admin/tasks?size=100")));
        List<String> order = items.stream()
                .map(i -> String.valueOf(i.get("task_id")))
                .filter(created::contains)
                .toList();

        List<String> reversed = new ArrayList<>(created);
        java.util.Collections.reverse(reversed);
        assertThat(order).containsExactlyElementsOf(reversed);
    }

    @Test
    @DisplayName("分页真实生效：size=2 时当页 2 条，总数是全量")
    void pagingActuallySlices() {
        String configId = createConfig("分页任务");
        for (int i = 0; i < 3; i++) {
            createTask(configId, payload("astropy__astropy-1291" + i));
        }

        Map<String, Object> first = dataOfOk(get("/api/admin/tasks?page=1&size=2"));

        assertThat(((Number) first.get("total")).longValue()).isGreaterThanOrEqualTo(3);
        assertThat((List<?>) first.get("items")).hasSize(2);
    }

    @Test
    @DisplayName("详情返回列表字段加完整载荷")
    void detailIncludesPayload() {
        String configId = createConfig("详情载荷");
        Map<String, Object> payload = payload("astropy__astropy-12907");
        String taskId = createTask(configId, payload);

        Map<String, Object> detail = dataOfOk(get("/api/admin/tasks/" + taskId));

        assertThat(detail).containsOnlyKeys(
                "task_id", "agent_config_id", "source_task_id", "dataset_id", "instance_id", "executor", "payload", "status", "attempt", "created_at", "updated_at");
        assertThat(detail.get("payload")).isEqualTo(payload);
        assertThat(detail.get("status")).isEqualTo("pending");
        assertThat(detail.get("attempt")).isEqualTo(0);
    }

    @Test
    @DisplayName("详情与列表项在共有字段上完全一致")
    void detailAgreesWithListOnSharedFields() {
        String configId = createConfig("字段一致");
        String taskId = createTask(configId, payload("astropy__astropy-12907"));

        Map<String, Object> item = findItem(taskId);
        Map<String, Object> detail = dataOfOk(get("/api/admin/tasks/" + taskId));

        for (Map.Entry<String, Object> entry : item.entrySet()) {
            assertThat(detail.get(entry.getKey()))
                    .as("字段 %s 在列表与详情中应一致", entry.getKey())
                    .isEqualTo(entry.getValue());
        }
    }

    @Test
    @DisplayName("不存在的任务编号返回 404 包装体")
    void missingTaskReturns404() {
        ResponseEntity<Map> response = get("/api/admin/tasks/" + UUID.randomUUID());

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
        assertThat(response.getBody()).containsKey("code");
        assertThat(((Number) response.getBody().get("code")).intValue()).isNotZero();
        assertThat(String.valueOf(response.getBody().get("message"))).isNotBlank();
        assertThat(response.getBody().get("data")).isNull();
    }

    // ---------- helpers ----------

    private Map<String, Object> findItem(String taskId) {
        return itemsOf(dataOfOk(get("/api/admin/tasks?size=100"))).stream()
                .filter(i -> taskId.equals(i.get("task_id")))
                .findFirst()
                .orElseThrow(() -> new AssertionError("列表里应能看到任务 " + taskId));
    }

    private List<Map<String, Object>> itemsOf(Map<String, Object> page) {
        return (List<Map<String, Object>>) page.get("items");
    }

    private String createConfig(String name) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("name", name);
        body.put("config", Map.of("tools", "Read"));
        ResponseEntity<Map> response = restTemplate.postForEntity("/api/admin/agent-configs", body, Map.class);
        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.CREATED);
        return String.valueOf(((Map<String, Object>) response.getBody().get("data")).get("agent_config_id"));
    }

    private String createTask(String configId, Map<String, Object> payload) {
        String datasetId = TestDatasets.createDatasetFor(jdbcTemplate, payload);
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("agent_config_id", configId);
        body.put("dataset_id", datasetId);
        body.put("instance_id", payload.get("instance_id"));
        ResponseEntity<Map> response = restTemplate.postForEntity("/api/admin/tasks", body, Map.class);
        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.CREATED);
        return String.valueOf(((Map<String, Object>) response.getBody().get("data")).get("task_id"));
    }

    /** 最小合法载荷，字段值与契约定义的八个必填项对齐。 */
    private static Map<String, Object> payload(String instanceId) {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("instance_id", instanceId);
        payload.put("image", "swebench/sweb.eval.x86_64.astropy_1776_" + instanceId + ":latest");
        payload.put("problem_statement", "列表与详情测试用的问题描述");
        payload.put("eval_script", "#!/bin/bash\nset -uxo pipefail\n");
        payload.put("test_patch", "");
        payload.put("FAIL_TO_PASS", List.of("astropy/modeling/tests/test_separable.py::test_separable"));
        payload.put("PASS_TO_PASS", List.of("astropy/modeling/tests/test_separable.py::test_coord_matrix"));
        payload.put("repo", "astropy/astropy");
        payload.put("version", "4.3");
        payload.put("log_parser", "parse_log_astropy");
        payload.put("eval_type", "pass_and_fail");
        payload.put("base_commit", "d16bfe05a744909de4b27f5875fe0d4ed41ce607");
        payload.put("environment_setup_commit", "298ccb478e6bf092953bca67a3d29dc6c35f6752");
        payload.put("created_at", "2022-03-03T15:14:54Z");
        payload.put("difficulty", "15 min - 1 hour");
        payload.put("hints_text", "");
        return payload;
    }

    private ResponseEntity<Map> get(String path) {
        return restTemplate.getForEntity(path, Map.class);
    }

    private static Map<String, Object> dataOfOk(ResponseEntity<Map> response) {
        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
        Map<String, Object> body = response.getBody();
        assertThat(body).containsEntry("code", 0);
        return (Map<String, Object>) body.get("data");
    }
}
