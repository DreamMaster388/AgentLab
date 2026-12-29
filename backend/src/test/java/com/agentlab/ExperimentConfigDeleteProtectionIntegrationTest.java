package com.agentlab;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.context.annotation.Import;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 07 配置删除保护扩到实验引用：被实验引用（即使名下任务已无引用）的配置删除返回 409，
 * 计数为任务引用与实验引用之和；两类引用都不存在时仍可删除成功。
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Import(TestcontainersConfiguration.class)
class ExperimentConfigDeleteProtectionIntegrationTest {

    @Autowired
    private TestRestTemplate restTemplate;

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @Test
    @DisplayName("仅被实验引用的配置删除返回 409，错误体为管理端包装体")
    void configReferencedOnlyByExperimentReturns409() {
        String configId = newConfig("只被实验引用");
        String experimentId = insertExperiment(configId);
        // 名下的任务全部删掉：此时引用只剩实验这一条
        jdbcTemplate.update("delete from task where experiment_id = ?", experimentId);

        ResponseEntity<Map> response = delete(configId);

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
        assertThat(response.getBody()).containsEntry("code", 409);
        assertThat(String.valueOf(response.getBody().get("message"))).contains("1 个任务引用");
        assertThat(response.getBody().get("data")).isNull();
        assertThat(configExists(configId)).isTrue();
    }

    @Test
    @DisplayName("任务与实验同时引用时计数为两者之和")
    void countIsTaskPlusExperimentReferences() {
        String configId = newConfig("两类引用都有");
        String experimentId = insertExperiment(configId);
        insertGenerateTask(experimentId, configId);

        ResponseEntity<Map> response = delete(configId);

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
        assertThat(String.valueOf(response.getBody().get("message")))
                .isEqualTo("agent 配置已被 2 个任务引用，禁止删除");
    }

    @Test
    @DisplayName("没有任何引用的配置仍可删除成功，删除后配置视图 404")
    void unreferencedConfigCanStillBeDeleted() {
        String configId = newConfig("无引用");

        assertThat(delete(configId).getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(restTemplate.getForEntity("/api/admin/agent-configs/" + configId, Map.class)
                .getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
    }

    @Test
    @DisplayName("被实验引用的数据集由外键兜底，直接 SQL 删不掉")
    void datasetReferencedByExperimentCannotBeDeleted() {
        String configId = newConfig("数据集外键");
        TestDatasets.ensure(jdbcTemplate);
        String datasetId = "fk-ds-" + Long.toHexString(System.nanoTime());
        jdbcTemplate.update(
                "insert into dataset (id, name, revision, instance_count) values (?, ?, ?, 1)",
                datasetId, "外键测试数据集", "rev-test");
        String experimentId = java.util.UUID.randomUUID().toString();
        jdbcTemplate.update(
                "insert into experiment (experiment_id, name, agent_config_id, dataset_id, "
                        + "instance_count, repetitions, status) values (?, ?, ?, ?, 1, 1, 'running')",
                experimentId, "数据集外键", configId, datasetId);

        assertThat(
                org.assertj.core.api.Assertions.catchThrowable(() -> jdbcTemplate.update(
                        "delete from dataset where id = ?", datasetId)))
                .as("外键 ON DELETE RESTRICT 应拒绝删除被实验引用的数据集")
                .isInstanceOf(org.springframework.dao.DataIntegrityViolationException.class);
    }

    // ---------- helpers ----------

    private String newConfig(String name) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("name", name);
        body.put("config", Map.of("tools", List.of("Read")));
        ResponseEntity<Map> response = restTemplate.postForEntity("/api/admin/agent-configs", body, Map.class);
        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.CREATED);
        @SuppressWarnings("unchecked")
        Map<String, Object> data = (Map<String, Object>) response.getBody().get("data");
        return String.valueOf(data.get("agent_config_id"));
    }

    private String insertExperiment(String configId) {
        TestDatasets.ensure(jdbcTemplate);
        String experimentId = java.util.UUID.randomUUID().toString();
        jdbcTemplate.update(
                "insert into experiment (experiment_id, name, agent_config_id, dataset_id, "
                        + "instance_count, repetitions, status) values (?, ?, ?, ?, 1, 1, 'running')",
                experimentId, "删除保护测试实验", configId, TestDatasets.DATASET_ID);
        return experimentId;
    }

    private void insertGenerateTask(String experimentId, String configId) {
        jdbcTemplate.update(
                "insert into task (task_id, agent_config_id, executor, payload, status, dataset_id, "
                        + "instance_id, experiment_id, repetition) "
                        + "values (?, ?, 'swebench_generate', cast(? as json), 'pending', ?, ?, ?, 1)",
                java.util.UUID.randomUUID().toString(), configId, TestPayloads.generate("prot__case-1"),
                TestDatasets.DATASET_ID, TestDatasets.INSTANCE_ID, experimentId);
    }

    private ResponseEntity<Map> delete(String configId) {
        return restTemplate.exchange("/api/admin/agent-configs/" + configId, HttpMethod.DELETE, null, Map.class);
    }

    private boolean configExists(String configId) {
        return jdbcTemplate.queryForObject(
                "select count(*) from agent_config where agent_config_id = ?", Integer.class, configId) > 0;
    }
}
