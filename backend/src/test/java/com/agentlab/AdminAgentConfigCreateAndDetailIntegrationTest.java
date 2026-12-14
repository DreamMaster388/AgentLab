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
 * 02 管理端新建与详情：真实 MySQL + 真实 HTTP。
 *
 * <p>断言只基于 HTTP 响应体本身，不引用实体或 DTO 类型，
 * 避免测试与实现结构耦合。
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Import(TestcontainersConfiguration.class)
class AdminAgentConfigCreateAndDetailIntegrationTest {

    @Autowired
    private TestRestTemplate restTemplate;

    @Test
    @DisplayName("新建成功返回 201 与完整管理视图")
    void createReturns201AndFullAdminView() {
        ResponseEntity<Map> response = post(configBody("全量配置", "覆盖所有维度", Map.of("tools", "yes")));

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.CREATED);
        Map<String, Object> data = dataOf(response);
        assertThat(data.get("agent_config_id")).isNotNull();
        assertThat(data.get("name")).isEqualTo("全量配置");
        assertThat(data.get("description")).isEqualTo("覆盖所有维度");
        assertThat(data.get("config")).isNotNull();
        assertThat(data.get("created_at")).isNotNull();
        assertThat(data.get("updated_at")).isNotNull();
    }

    @Test
    @DisplayName("编号由服务端生成为带连字符 UUID，调用方提交的编号被忽略")
    void idIsServerGeneratedUuid() {
        String callerSuppliedId = UUID.randomUUID().toString();
        Map<String, Object> body = configBody("带编号", null, Map.of());
        body.put("agent_config_id", callerSuppliedId);

        ResponseEntity<Map> response = post(body);

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.CREATED);
        String id = String.valueOf(dataOf(response).get("agent_config_id"));
        assertThat(id).isNotEqualTo(callerSuppliedId);
        assertThat(UUID.fromString(id).toString()).isEqualTo(id);
    }

    @Test
    @DisplayName("调用方提交的时间戳被忽略，服务端生成；新建与详情的时间戳一致")
    void timestampsAreServerGeneratedAndStable() {
        Map<String, Object> body = configBody("时间戳", null, Map.of());
        body.put("created_at", "1970-01-01T00:00:00");
        body.put("updated_at", "1970-01-01T00:00:00");

        Map<String, Object> created = dataOf(post(body));
        String id = String.valueOf(created.get("agent_config_id"));

        assertThat(String.valueOf(created.get("created_at"))).doesNotStartWith("1970");

        Map<String, Object> fetched = dataOf(getAdmin(id));
        assertThat(fetched.get("created_at")).isEqualTo(created.get("created_at"));
        assertThat(fetched.get("updated_at")).isEqualTo(created.get("updated_at"));
    }

    @Test
    @DisplayName("配置内容整份透传：未知键保留、空对象可接受")
    void configIsPassedThroughVerbatim() {
        Map<String, Object> config = new LinkedHashMap<>();
        config.put("tools", "Read");
        config.put("custom_unknown_key", Map.of("nested", 42));
        config.put("another_unknown", new String[]{"a", "b"});

        Map<String, Object> created = dataOf(post(configBody("透传", null, config)));
        String id = String.valueOf(created.get("agent_config_id"));

        Map<String, Object> fetched = dataOf(getAdmin(id));
        assertThat((Map<String, Object>) fetched.get("config"))
                .containsOnlyKeys("tools", "custom_unknown_key", "another_unknown");
        assertThat(((Map<String, Object>) fetched.get("config")).get("custom_unknown_key"))
                .isEqualTo(Map.of("nested", 42));

        ResponseEntity<Map> emptyConfig = post(configBody("空配置", null, Map.of()));
        assertThat(emptyConfig.getStatusCode()).isEqualTo(HttpStatus.CREATED);
        assertThat((Map<String, Object>) dataOf(emptyConfig).get("config")).isEmpty();
    }

    @Test
    @DisplayName("请求体里的未知字段被宽松忽略")
    void unknownTopLevelFieldsAreIgnored() {
        Map<String, Object> body = configBody("未知字段", null, Map.of());
        body.put("something_unknown", "whatever");
        body.put("enabled", false);

        ResponseEntity<Map> response = post(body);

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.CREATED);
        assertThat(dataOf(response)).doesNotContainKeys("something_unknown", "enabled");
    }

    @Test
    @DisplayName("缺少名称或配置内容返回 400，错误体是统一包装形状")
    void missingRequiredFieldsReturn400() {
        Map<String, Object> noName = configBody(null, null, Map.of());
        assertWrappedBadRequest(post(noName));

        Map<String, Object> noConfig = configBody("没有配置", null, null);
        noConfig.remove("config");
        assertWrappedBadRequest(post(noConfig));
    }

    @Test
    @DisplayName("名称超 128 字符、描述超 512 字符返回 400")
    void lengthLimitsAreEnforced() {
        assertWrappedBadRequest(post(configBody("x".repeat(129), null, Map.of())));
        assertWrappedBadRequest(post(configBody("名称", "y".repeat(513), Map.of())));
    }

    @Test
    @DisplayName("描述缺省时详情里表现为空值而不是空字符串")
    void absentDescriptionIsNull() {
        Map<String, Object> created = dataOf(post(configBody("无描述", null, Map.of())));
        String id = String.valueOf(created.get("agent_config_id"));

        assertThat(created.get("description")).isNull();
        assertThat(dataOf(getAdmin(id)).get("description")).isNull();
    }

    @Test
    @DisplayName("查询有效编号返回 200 同一形状；查询不存在编号返回 404 包装错误体")
    void detailSuccessAndNotFound() {
        Map<String, Object> created = dataOf(post(configBody("详情", "desc", Map.of("window", 1000))));
        String id = String.valueOf(created.get("agent_config_id"));

        ResponseEntity<Map> response = getAdmin(id);
        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(dataOf(response)).containsOnlyKeys(
                "agent_config_id", "name", "description", "config", "created_at", "updated_at");
        assertThat(dataOf(response)).isEqualTo(created);

        assertWrappedNotFound(getAdmin(UUID.randomUUID().toString()));
    }

    @Test
    @DisplayName("统一包装体的成功态可判定，失败态带原因")
    void wrapperShapeIsConsistent() {
        ResponseEntity<Map> ok = getAdmin(String.valueOf(
                dataOf(post(configBody("包装", null, Map.of()))).get("agent_config_id")));
        assertThat(ok.getBody()).containsEntry("code", 0);
        assertThat(ok.getBody()).containsKey("data");

        ResponseEntity<Map> notFound = getAdmin(UUID.randomUUID().toString());
        assertThat(notFound.getBody()).containsKey("code");
        assertThat(((Number) notFound.getBody().get("code")).intValue()).isNotZero();
        assertThat(String.valueOf(notFound.getBody().get("message"))).isNotBlank();
    }

    @Test
    @DisplayName("worker 路径返回裸对象，错误体只有 detail，不带管理端包装")
    void workerPathUsesBareObjectAndDetailError() {
        ResponseEntity<Map> notFound = restTemplate.getForEntity(
                "/api/agent-configs/" + UUID.randomUUID(), Map.class);

        assertThat(notFound.getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
        assertThat(notFound.getBody()).containsOnlyKeys("detail");
        assertThat(String.valueOf(notFound.getBody().get("detail"))).isNotBlank();
    }

    // ---------- helpers ----------

    private ResponseEntity<Map> post(Map<String, Object> body) {
        return restTemplate.postForEntity("/api/admin/agent-configs", body, Map.class);
    }

    private ResponseEntity<Map> getAdmin(String id) {
        return restTemplate.getForEntity("/api/admin/agent-configs/" + id, Map.class);
    }

    private static Map<String, Object> dataOf(ResponseEntity<Map> response) {
        Map<String, Object> body = response.getBody();
        assertThat(body).isNotNull();
        assertThat(body).containsEntry("code", 0);
        Object data = body.get("data");
        assertThat(data).as("包装体的 data").isInstanceOf(Map.class);
        return (Map<String, Object>) data;
    }

    private static void assertWrappedBadRequest(ResponseEntity<Map> response) {
        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(response.getBody()).as("错误体也是包装形状").containsKey("code");
        assertThat(((Number) response.getBody().get("code")).intValue()).isNotZero();
        assertThat(String.valueOf(response.getBody().get("message"))).isNotBlank();
    }

    private static void assertWrappedNotFound(ResponseEntity<Map> response) {
        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
        assertThat(response.getBody()).containsKey("code");
        assertThat(((Number) response.getBody().get("code")).intValue()).isNotZero();
    }

    private static Map<String, Object> configBody(String name, String description, Map<String, Object> config) {
        Map<String, Object> body = new LinkedHashMap<>();
        if (name != null) {
            body.put("name", name);
        }
        if (description != null) {
            body.put("description", description);
        }
        if (config != null) {
            body.put("config", config);
        }
        return body;
    }
}
