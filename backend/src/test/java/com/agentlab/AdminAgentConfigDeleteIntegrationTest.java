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

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 04 管理端删除：物理删除、删后各读取路径 404、重复删除 404。
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Import(TestcontainersConfiguration.class)
class AdminAgentConfigDeleteIntegrationTest {

    @Autowired
    private TestRestTemplate restTemplate;

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @Test
    @DisplayName("删除已存在配置返回 200，包装体成功态且数据为空")
    void deleteReturnsOkWithNullData() {
        String id = create("待删除", Map.of());

        ResponseEntity<Map> response = delete(id);

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(response.getBody()).containsEntry("code", 0);
        assertThat(response.getBody().get("data")).isNull();
    }

    @Test
    @DisplayName("删除后管理端详情返回 404")
    void detailIsGoneAfterDelete() {
        String id = create("删后查不到", Map.of());

        assertThat(getAdmin(id).getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(delete(id).getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(getAdmin(id).getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
    }

    @Test
    @DisplayName("删除后 worker 视图返回 404")
    void workerViewIsGoneAfterDelete() {
        String id = create("删后worker查不到", Map.of());

        assertThat(restTemplate.getForEntity("/api/agent-configs/" + id, Map.class).getStatusCode())
                .isEqualTo(HttpStatus.OK);
        assertThat(delete(id).getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(restTemplate.getForEntity("/api/agent-configs/" + id, Map.class).getStatusCode())
                .isEqualTo(HttpStatus.NOT_FOUND);
    }

    @Test
    @DisplayName("删除不存在的编号返回 404，错误体为包装形状")
    void deleteMissingReturns404() {
        ResponseEntity<Map> response = delete(UUID.randomUUID().toString());

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
        assertThat(response.getBody()).containsKey("code");
        assertThat(((Number) response.getBody().get("code")).intValue()).isNotZero();
        assertThat(String.valueOf(response.getBody().get("message"))).isNotBlank();
    }

    @Test
    @DisplayName("重复删除同一编号，第二次返回 404")
    void secondDeleteReturns404() {
        String id = create("重复删除", Map.of());

        assertThat(delete(id).getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(delete(id).getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
    }

    @Test
    @DisplayName("物理删除：库里不留行")
    void rowIsPhysicallyRemoved() {
        String id = create("物理删除", Map.of());
        assertThat(countRows(id)).isEqualTo(1);

        delete(id);

        assertThat(countRows(id)).isZero();
    }

    // ---------- helpers ----------

    private String create(String name, Map<String, Object> config) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("name", name);
        body.put("config", config);
        ResponseEntity<Map> response = restTemplate.postForEntity("/api/admin/agent-configs", body, Map.class);
        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.CREATED);
        return String.valueOf(((Map<String, Object>) response.getBody().get("data")).get("agent_config_id"));
    }

    private ResponseEntity<Map> getAdmin(String id) {
        return restTemplate.getForEntity("/api/admin/agent-configs/" + id, Map.class);
    }

    private ResponseEntity<Map> delete(String id) {
        return restTemplate.exchange("/api/admin/agent-configs/" + id, org.springframework.http.HttpMethod.DELETE,
                null, Map.class);
    }

    private int countRows(String id) {
        Integer count = jdbcTemplate.queryForObject(
                "select count(*) from agent_config where agent_config_id = ?", Integer.class, id);
        return count == null ? 0 : count;
    }
}
