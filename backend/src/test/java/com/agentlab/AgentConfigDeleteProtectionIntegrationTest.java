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
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 03 配置删除保护：被任务引用的配置删除返回 409，文案带引用数；未被引用的仍可删除。
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Import(TestcontainersConfiguration.class)
class AgentConfigDeleteProtectionIntegrationTest {

    @Autowired
    private TestRestTemplate restTemplate;

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @Test
    @DisplayName("被一个任务引用的配置删除返回 409，包装体 code=409 且文案含数量")
    void deleteReferencedConfigReturns409() {
        String configId = createConfig("被引用");
        createTask(configId, "astropy__astropy-12907");

        ResponseEntity<Map> response = delete(configId);

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
        assertThat(response.getBody()).containsEntry("code", 409);
        assertThat(String.valueOf(response.getBody().get("message")))
                .isEqualTo("agent 配置已被 1 个任务引用，禁止删除");
        assertThat(response.getBody().get("data")).isNull();
    }

    @Test
    @DisplayName("引用数准确：同一配置两条任务时 N 为 2")
    void referenceCountIsAccurate() {
        String configId = createConfig("两条引用");
        createTask(configId, "astropy__astropy-12907");
        createTask(configId, "astropy__astropy-12908");

        ResponseEntity<Map> response = delete(configId);

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
        assertThat(String.valueOf(response.getBody().get("message")))
                .isEqualTo("agent 配置已被 2 个任务引用，禁止删除");
    }

    @Test
    @DisplayName("冲突时配置行仍在")
    void configRowSurvivesConflict() {
        String configId = createConfig("冲突后仍在");
        createTask(configId, "astropy__astropy-12907");

        delete(configId);

        assertThat(getAdmin(configId).getStatusCode()).isEqualTo(HttpStatus.OK);
    }

    @Test
    @DisplayName("没有任何任务引用的配置仍能删除，删后各读取路径 404")
    void deleteUnreferencedConfigStillWorks() {
        String configId = createConfig("无引用");

        ResponseEntity<Map> response = delete(configId);

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(response.getBody()).containsEntry("code", 0);
        assertThat(getAdmin(configId).getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
        assertThat(restTemplate.getForEntity("/api/agent-configs/" + configId, Map.class).getStatusCode())
                .isEqualTo(HttpStatus.NOT_FOUND);
    }

    @Test
    @DisplayName("删除不存在的配置仍返回 404")
    void deleteMissingConfigReturns404() {
        ResponseEntity<Map> response = delete(UUID.randomUUID().toString());

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
        assertThat(response.getBody()).containsKey("code");
        assertThat(((Number) response.getBody().get("code")).intValue()).isNotZero();
    }

    @Test
    @DisplayName("其它配置被引用不影响本配置删除")
    void otherConfigsReferencesDoNotBlock() {
        String referenced = createConfig("别人的引用");
        createTask(referenced, "astropy__astropy-12907");

        String free = createConfig("不受影响");
        assertThat(delete(free).getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(delete(referenced).getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
    }

    // ---------- helpers ----------

    private String createConfig(String name) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("name", name);
        body.put("config", Map.of("tools", "Read"));
        ResponseEntity<Map> response = restTemplate.postForEntity("/api/admin/agent-configs", body, Map.class);
        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.CREATED);
        return String.valueOf(((Map<String, Object>) response.getBody().get("data")).get("agent_config_id"));
    }

    private String createTask(String configId, String instanceId) {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("instance_id", instanceId);
        payload.put("image", "swebench/sweb.eval.x86_64.astropy_1776_" + instanceId + ":latest");
        payload.put("problem_statement", "删除保护测试用的问题描述");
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

        String datasetId = TestDatasets.createDatasetFor(jdbcTemplate, payload);
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("agent_config_id", configId);
        body.put("dataset_id", datasetId);
        body.put("instance_id", instanceId);
        ResponseEntity<Map> response = restTemplate.postForEntity("/api/admin/tasks", body, Map.class);
        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.CREATED);
        return String.valueOf(((Map<String, Object>) response.getBody().get("data")).get("task_id"));
    }

    private ResponseEntity<Map> getAdmin(String configId) {
        return restTemplate.getForEntity("/api/admin/agent-configs/" + configId, Map.class);
    }

    private ResponseEntity<Map> delete(String configId) {
        return restTemplate.exchange("/api/admin/agent-configs/" + configId, HttpMethod.DELETE, null, Map.class);
    }
}
