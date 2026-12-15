package com.agentlab;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;

import java.util.LinkedHashMap;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 03 数据库取不到连接时提交结果的失败路径：应返回 503 与「任务队列不可用」，
 * 而不是 500——worker 据此退避重试。
 *
 * <p>不导入 {@link TestcontainersConfiguration}：这里需要的就是一个连不上的数据源，
 * 走真实的 controller + 事务管理器 + 全局异常处理链路，不 mock 任何组件。
 */
@SpringBootTest(
        webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {
                "spring.flyway.enabled=false",
                "spring.datasource.url=jdbc:mysql://127.0.0.1:1/agentlab",
                "spring.datasource.username=agentlab",
                "spring.datasource.password=agentlab",
                "spring.datasource.hikari.minimum-idle=0",
                "spring.datasource.hikari.connection-timeout=500",
                "spring.datasource.hikari.initialization-fail-timeout=-1"
        })
class TaskCompleteUnavailableIntegrationTest {

    @Autowired
    private TestRestTemplate restTemplate;

    @Test
    @DisplayName("数据库取不到连接时提交结果返回 503 与「任务队列不可用」")
    void databaseUnavailableReturns503() {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("worker_id", "worker-db-down");
        body.put("status", "ok");
        body.put("instance_id", "down__case-1");
        body.put("model_patch", "patch");
        body.put("error", "");
        body.put("steps", 1);
        body.put("tokens", 1);
        body.put("total_cost", 0);
        body.put("duration_seconds", 0);

        ResponseEntity<Map> response = restTemplate.postForEntity(
                "/api/tasks/some-task/complete", body, Map.class);

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.SERVICE_UNAVAILABLE);
        assertThat(response.getBody()).containsOnlyKeys("detail");
        assertThat(response.getBody().get("detail")).isEqualTo("任务队列不可用");
    }
}
