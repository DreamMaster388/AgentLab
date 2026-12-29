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

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 03 实验列表：分页形状与夹紧口径同任务列表、按创建时间倒序、列表项给出全部实验字段。
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Import(TestcontainersConfiguration.class)
class ExperimentListIntegrationTest {

    @Autowired
    private TestRestTemplate restTemplate;

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @Test
    @DisplayName("列表返回 page/size/total/items，缺省第 1 页每页 20 条")
    void listReturnsPagingEnvelopeWithDefaults() {
        createExperiment("列表默认值");

        Map<String, Object> page = dataOfOk(get("/api/admin/experiments"));

        assertThat(page).containsOnlyKeys("page", "size", "total", "items");
        assertThat(page.get("page")).isEqualTo(1);
        assertThat(page.get("size")).isEqualTo(20);
        assertThat(((Number) page.get("total")).longValue()).isPositive();
        assertThat((List<?>) page.get("items")).isNotEmpty();
    }

    @Test
    @DisplayName("越界参数被夹紧：size 超上限夹到 100，page 小于 1 夹到 1")
    void outOfRangeParamsAreClamped() {
        ResponseEntity<Map> tooLarge = get("/api/admin/experiments?page=0&size=9999");
        assertThat(tooLarge.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(dataOfOk(tooLarge).get("page")).isEqualTo(1);
        assertThat(dataOfOk(tooLarge).get("size")).isEqualTo(100);

        ResponseEntity<Map> negative = get("/api/admin/experiments?page=-5&size=-1");
        assertThat(negative.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(dataOfOk(negative).get("page")).isEqualTo(1);
        assertThat(((Number) dataOfOk(negative).get("size")).intValue()).isPositive();
    }

    @Test
    @DisplayName("非数字分页参数返回 400 包装体，而不是 500")
    void malformedPagingParamsReturn400() {
        for (String param : List.of("page", "size")) {
            ResponseEntity<Map> response = get("/api/admin/experiments?" + param + "=abc");
            assertThat(response.getStatusCode()).as("参数 %s", param).isEqualTo(HttpStatus.BAD_REQUEST);
            assertThat(response.getBody()).containsKey("code");
            assertThat(((Number) response.getBody().get("code")).intValue()).isNotZero();
        }
    }

    @Test
    @DisplayName("列表按创建时间倒序，最新创建的实验排在最前")
    void listIsOrderedByCreatedAtDesc() {
        String marker = "倒序-" + System.nanoTime();
        String first = createExperiment(marker + "-早");
        String second = createExperiment(marker + "-中");
        String third = createExperiment(marker + "-晚");

        List<String> ids = idsOf(get("/api/admin/experiments?size=100"));

        assertThat(ids.indexOf(third)).isLessThan(ids.indexOf(second));
        assertThat(ids.indexOf(second)).isLessThan(ids.indexOf(first));
    }

    @Test
    @DisplayName("列表项含全部实验字段")
    void listItemContainsAllExperimentFields() {
        String experimentId = createExperiment("字段齐全");

        Map<String, Object> item = itemsOf(get("/api/admin/experiments?size=100")).stream()
                .filter(row -> experimentId.equals(row.get("experiment_id")))
                .findFirst()
                .orElseThrow();

        assertThat(item).containsOnlyKeys(
                "experiment_id", "name", "description", "agent_config_id", "dataset_id",
                "instance_count", "repetitions", "status", "created_at", "completed_at");
        assertThat(item.get("name")).isEqualTo("字段齐全");
        assertThat(item.get("status")).isEqualTo("running");
        assertThat(item.get("completed_at")).isNull();
        assertThat(item.get("created_at")).isNotNull();
    }

    @Test
    @DisplayName("分页真实切片：size=2 时当页两条，total 仍是全量")
    void pagingActuallySlices() {
        String marker = "切片-" + System.nanoTime();
        for (int i = 0; i < 3; i++) {
            createExperiment(marker + "-" + i);
        }

        Map<String, Object> page = dataOfOk(get("/api/admin/experiments?page=1&size=2"));

        assertThat((List<?>) page.get("items")).hasSize(2);
        assertThat(((Number) page.get("total")).longValue()).isGreaterThanOrEqualTo(3);
    }

    // ---------- helpers ----------

    private String createExperiment(String name) {
        String datasetId = "lst-" + Long.toHexString(System.nanoTime());
        jdbcTemplate.update(
                "insert into dataset (id, name, revision, instance_count) values (?, ?, ?, 1)",
                datasetId, "列表测试数据集", "rev-test");
        String instanceId = "lst__case-1";
        jdbcTemplate.update(
                "insert into dataset_instance (id, dataset_id, instance_id, data) values (?, ?, ?, cast(? as json))",
                datasetId + ":" + instanceId, datasetId, instanceId,
                TestPayloads.generate(instanceId));

        Map<String, Object> configBody = new LinkedHashMap<>();
        configBody.put("name", "列表用配置-" + name);
        configBody.put("config", Map.of("tools", List.of("Read")));
        ResponseEntity<Map> configResponse =
                restTemplate.postForEntity("/api/admin/agent-configs", configBody, Map.class);
        assertThat(configResponse.getStatusCode()).isEqualTo(HttpStatus.CREATED);
        String configId = String.valueOf(
                ((Map<String, Object>) configResponse.getBody().get("data")).get("agent_config_id"));

        Map<String, Object> body = new LinkedHashMap<>();
        body.put("name", name);
        body.put("agent_config_id", configId);
        body.put("dataset_id", datasetId);
        body.put("instance_count", 1);
        body.put("repetitions", 1);
        ResponseEntity<Map> response =
                restTemplate.postForEntity("/api/admin/experiments", body, Map.class);
        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.CREATED);
        return String.valueOf(((Map<String, Object>) response.getBody().get("data")).get("experiment_id"));
    }

    private ResponseEntity<Map> get(String url) {
        return restTemplate.getForEntity(url, Map.class);
    }

    private static Map<String, Object> dataOfOk(ResponseEntity<Map> response) {
        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(response.getBody()).containsEntry("code", 0);
        return (Map<String, Object>) response.getBody().get("data");
    }

    private static List<Map<String, Object>> itemsOf(ResponseEntity<Map> response) {
        return (List<Map<String, Object>>) dataOfOk(response).get("items");
    }

    private static List<String> idsOf(ResponseEntity<Map> response) {
        List<String> ids = new ArrayList<>();
        for (Map<String, Object> item : itemsOf(response)) {
            ids.add(String.valueOf(item.get("experiment_id")));
        }
        return ids;
    }
}
