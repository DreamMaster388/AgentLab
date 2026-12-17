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
 * 01 管理端数据集只读接口：列表全量按编号升序四字段；实例分页按实例编号升序只出三项、
 * 分页参数与任务列表同口径、不存在的数据集 404。
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Import(TestcontainersConfiguration.class)
class AdminDatasetReadIntegrationTest {

    @Autowired
    private TestRestTemplate restTemplate;

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @Test
    @DisplayName("数据集列表返回全量、按编号升序，每项只有四字段")
    void datasetListReturnsAllSortedByIdWithFourFields() {
        String suffix = Long.toHexString(System.nanoTime());
        String first = "zz-list-a-" + suffix;
        String second = "zz-list-b-" + suffix;
        createDataset(first, "A", "rev-a", 2);
        createDataset(second, "B", "rev-b", 0);

        ResponseEntity<Map> response = restTemplate.getForEntity("/api/admin/datasets", Map.class);

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
        Map<String, Object> body = response.getBody();
        assertThat(body).containsEntry("code", 0);
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> data = (List<Map<String, Object>>) body.get("data");
        assertThat(data).isNotEmpty();

        List<String> ids = data.stream().map(item -> String.valueOf(item.get("id"))).toList();
        assertThat(ids).isSortedAccordingTo(String::compareTo);

        Map<String, Object> ours = data.stream()
                .filter(item -> second.equals(item.get("id")))
                .findFirst().orElseThrow();
        assertThat(ours).containsOnlyKeys("id", "name", "revision", "instance_count");
        assertThat(ours.get("name")).isEqualTo("B");
        assertThat(ours.get("revision")).isEqualTo("rev-b");
        assertThat(ours.get("instance_count")).isEqualTo(0);
        assertThat(ids.indexOf(first)).isLessThan(ids.indexOf(second));
    }

    @Test
    @DisplayName("实例分页按实例编号升序、只返回三项、默认 page 1 size 20")
    void instancePageSortedAndTrimmedToThreeFields() {
        String suffix = Long.toHexString(System.nanoTime());
        String datasetId = "zz-inst-" + suffix;
        createDataset(datasetId, "Instances", "rev", 3);
        createInstance(datasetId, "repo__c-3");
        createInstance(datasetId, "repo__a-1");
        createInstance(datasetId, "repo__b-2");

        ResponseEntity<Map> response = restTemplate.getForEntity(
                "/api/admin/datasets/" + datasetId + "/instances", Map.class);

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
        Map<String, Object> body = response.getBody();
        assertThat(body).containsEntry("code", 0);
        @SuppressWarnings("unchecked")
        Map<String, Object> page = (Map<String, Object>) body.get("data");
        assertThat(page).containsOnlyKeys("page", "size", "total", "items");
        assertThat(page.get("page")).isEqualTo(1);
        assertThat(page.get("size")).isEqualTo(20);
        assertThat(((Number) page.get("total")).longValue()).isEqualTo(3);

        @SuppressWarnings("unchecked")
        List<Map<String, Object>> items = (List<Map<String, Object>>) page.get("items");
        assertThat(items).hasSize(3);
        assertThat(items.stream().map(item -> String.valueOf(item.get("instance_id"))).toList())
                .containsExactly("repo__a-1", "repo__b-2", "repo__c-3");
        assertThat(items.get(0)).containsOnlyKeys("id", "dataset_id", "instance_id");
        assertThat(items.get(0).get("id")).isEqualTo(datasetId + ":repo__a-1");
        assertThat(items.get(0).get("dataset_id")).isEqualTo(datasetId);
    }

    @Test
    @DisplayName("分页参数被夹紧，非整数分页参数返回 400 包装体")
    void pagingParamsClampAndMalformedReturn400() {
        String datasetId = "zz-page-" + Long.toHexString(System.nanoTime());
        createDataset(datasetId, "Paging", "rev", 5);
        for (int i = 1; i <= 5; i++) {
            createInstance(datasetId, "repo__p-" + i);
        }

        ResponseEntity<Map> clamped = restTemplate.getForEntity(
                "/api/admin/datasets/" + datasetId + "/instances?page=0&size=9999", Map.class);
        assertThat(clamped.getStatusCode()).isEqualTo(HttpStatus.OK);
        @SuppressWarnings("unchecked")
        Map<String, Object> page = (Map<String, Object>) clamped.getBody().get("data");
        assertThat(page.get("page")).isEqualTo(1);
        assertThat(page.get("size")).isEqualTo(100);

        ResponseEntity<Map> secondPage = restTemplate.getForEntity(
                "/api/admin/datasets/" + datasetId + "/instances?page=2&size=2", Map.class);
        assertThat(secondPage.getStatusCode()).isEqualTo(HttpStatus.OK);
        @SuppressWarnings("unchecked")
        Map<String, Object> second = (Map<String, Object>) secondPage.getBody().get("data");
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> items = (List<Map<String, Object>>) second.get("items");
        assertThat(items.stream().map(item -> String.valueOf(item.get("instance_id"))).toList())
                .containsExactly("repo__p-3", "repo__p-4");

        for (String param : List.of("page", "size")) {
            ResponseEntity<Map> bad = restTemplate.getForEntity(
                    "/api/admin/datasets/" + datasetId + "/instances?" + param + "=abc", Map.class);
            assertThat(bad.getStatusCode()).as(param).isEqualTo(HttpStatus.BAD_REQUEST);
            assertThat(bad.getBody()).as(param).containsEntry("code", 400);
            assertThat(bad.getBody()).containsKey("data");
        }
    }

    @Test
    @DisplayName("不存在的数据集返回 404 包装体；存在但无实例返回空列表 total 0")
    void missingDatasetReturns404AndEmptyDatasetReturnsEmptyPage() {
        ResponseEntity<Map> missing = restTemplate.getForEntity(
                "/api/admin/datasets/no-such-dataset-xyz/instances", Map.class);
        assertThat(missing.getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
        assertThat(missing.getBody()).containsEntry("code", 404);
        assertThat(missing.getBody().get("data")).isNull();
        assertThat(String.valueOf(missing.getBody().get("message"))).isNotBlank();

        String emptyId = "zz-empty-" + Long.toHexString(System.nanoTime());
        createDataset(emptyId, "Empty", "rev", 0);
        ResponseEntity<Map> empty = restTemplate.getForEntity(
                "/api/admin/datasets/" + emptyId + "/instances", Map.class);
        assertThat(empty.getStatusCode()).isEqualTo(HttpStatus.OK);
        @SuppressWarnings("unchecked")
        Map<String, Object> page = (Map<String, Object>) empty.getBody().get("data");
        assertThat(((Number) page.get("total")).longValue()).isZero();
        assertThat((List<?>) page.get("items")).isEmpty();
    }

    // ---------- helpers ----------

    private void createDataset(String id, String name, String revision, int count) {
        jdbcTemplate.update("insert into dataset (id, name, revision, instance_count) values (?, ?, ?, ?)",
                id, name, revision, count);
    }

    private void createInstance(String datasetId, String instanceId) {
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("instance_id", instanceId);
        jdbcTemplate.update(
                "insert into dataset_instance (id, dataset_id, instance_id, data) values (?, ?, ?, ?)",
                datasetId + ":" + instanceId, datasetId, instanceId, jsonOf(data));
    }

    private static String jsonOf(Map<String, Object> map) {
        try {
            return new com.fasterxml.jackson.databind.ObjectMapper().writeValueAsString(map);
        } catch (Exception ex) {
            throw new IllegalStateException(ex);
        }
    }
}
