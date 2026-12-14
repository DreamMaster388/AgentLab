package com.agentlab;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.context.annotation.Import;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 05 worker 视图：裸对象、字段集只有编号与配置内容、错误体只有 detail。
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Import(TestcontainersConfiguration.class)
class WorkerAgentConfigViewIntegrationTest {

    @Autowired
    private TestRestTemplate restTemplate;

    @Test
    @DisplayName("按有效编号读取返回 200，响应体只有编号与配置内容两项")
    void workerViewHasOnlyIdAndConfig() {
        String id = create("worker 视图", "管理端描述", Map.of("tools", "Read"));

        ResponseEntity<Map> response = get(id);

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(response.getBody()).containsOnlyKeys("agent_config_id", "config");
        assertThat(response.getBody().get("agent_config_id")).isEqualTo(id);
    }

    @Test
    @DisplayName("响应里不出现任何管理元数据字段")
    void workerViewExcludesAdminMetadata() {
        String id = create("不该出现", "描述也不该出现", Map.of());

        Map<String, Object> body = get(id).getBody();

        assertThat(body).doesNotContainKeys("name", "description", "created_at", "updated_at");
        assertThat(String.valueOf(body)).doesNotContain("不该出现").doesNotContain("描述也不该出现");
    }

    @Test
    @DisplayName("配置内容与提交时完全一致，未知键不裁剪")
    void configMatchesSubmissionIncludingUnknownKeys() {
        Map<String, Object> config = new LinkedHashMap<>();
        config.put("window", 128000);
        config.put("not_in_contract", Map.of("k", "v"));

        String id = create("透传一致", null, config);
        Map<String, Object> fetchedConfig = (Map<String, Object>) get(id).getBody().get("config");

        assertThat(fetchedConfig).containsOnlyKeys("window", "not_in_contract");
        assertThat(fetchedConfig.get("window")).isEqualTo(128000);
        assertThat(fetchedConfig.get("not_in_contract")).isEqualTo(Map.of("k", "v"));
    }

    @Test
    @DisplayName("编号不存在返回 404，错误体是只含 detail 的裸对象，不带包装")
    void missingIdReturnsBareDetailError() {
        ResponseEntity<Map> response = get(UUID.randomUUID().toString());

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
        assertThat(response.getBody()).containsOnlyKeys("detail");
        assertThat(response.getBody()).doesNotContainKeys("code", "data", "message");
        assertThat(String.valueOf(response.getBody().get("detail"))).isNotBlank();
    }

    // ---------- helpers ----------

    private String create(String name, String description, Map<String, Object> config) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("name", name);
        if (description != null) {
            body.put("description", description);
        }
        body.put("config", config);
        ResponseEntity<Map> response = restTemplate.postForEntity("/api/admin/agent-configs", body, Map.class);
        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.CREATED);
        return String.valueOf(((Map<String, Object>) response.getBody().get("data")).get("agent_config_id"));
    }

    private ResponseEntity<Map> get(String id) {
        return restTemplate.getForEntity("/api/agent-configs/" + id, Map.class);
    }
}
