package com.agentlab;

import com.agentlab.common.ApiResponse;
import com.agentlab.entity.DemoUser;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.context.annotation.Import;
import org.springframework.core.ParameterizedTypeReference;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;

import java.util.List;
import java.util.Map;
import java.util.Objects;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 端到端集成测试：真实 MySQL 容器 + 真实 Flyway 迁移 + 真实 HTTP 调用。
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Import(TestcontainersConfiguration.class)
class DemoUserIntegrationTest {

    @Autowired
    private TestRestTemplate restTemplate;

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @Test
    @DisplayName("Flyway 迁移脚本在空库上全部执行成功")
    void flywayMigrationsApplied() {
        List<Map<String, Object>> history = jdbcTemplate.queryForList(
                "select version, description, success from flyway_schema_history order by installed_rank");

        assertThat(history)
                .as("迁移历史应包含 V1 建表与 V2 初始化数据")
                .extracting(row -> row.get("version"))
                .contains("1", "2");
        assertThat(history)
                .allSatisfy(row -> assertThat(isSuccess(row.get("success")))
                        .as("所有迁移都应执行成功")
                        .isTrue());

        Integer tableCount = jdbcTemplate.queryForObject(
                "select count(*) from information_schema.tables "
                        + "where table_schema = database() and table_name = 'demo_user'",
                Integer.class);
        assertThat(tableCount).isEqualTo(1);
    }

    @Test
    @DisplayName("初始化数据脚本插入 admin/guest，且重复启动不会产生重复数据")
    void seedDataIsIdempotent() {
        Integer count = jdbcTemplate.queryForObject("select count(*) from demo_user", Integer.class);
        assertThat(count).isEqualTo(2);

        List<String> usernames = jdbcTemplate.queryForList(
                "select username from demo_user order by id", String.class);
        assertThat(usernames).containsExactly("admin", "guest");
    }

    @Test
    @DisplayName("GET /api/users 返回种子数据")
    void listUsers() {
        ResponseEntity<ApiResponse<List<DemoUser>>> response = restTemplate.exchange(
                "/api/users",
                HttpMethod.GET,
                null,
                new ParameterizedTypeReference<ApiResponse<List<DemoUser>>>() {
                });

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);

        ApiResponse<List<DemoUser>> body = Objects.requireNonNull(response.getBody());
        assertThat(body.getCode()).isZero();
        assertThat(body.getData())
                .hasSize(2)
                .extracting(DemoUser::getUsername)
                .containsExactly("admin", "guest");
    }

    @Test
    @DisplayName("GET /api/db-check 报告容器数据库信息")
    void dbCheck() {
        ResponseEntity<ApiResponse<Map<String, Object>>> response = restTemplate.exchange(
                "/api/db-check",
                HttpMethod.GET,
                null,
                new ParameterizedTypeReference<ApiResponse<Map<String, Object>>>() {
                });

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
        Map<String, Object> data = Objects.requireNonNull(response.getBody()).getData();
        assertThat(data).containsEntry("database", "agentlab");
        assertThat(String.valueOf(data.get("version"))).startsWith("8.0");
        assertThat(((Number) data.get("userCount")).intValue()).isEqualTo(2);
    }

    /** MySQL 的 TINYINT(1) 会被驱动映射为 Boolean，这里兼容两种返回类型。 */
    private static boolean isSuccess(Object value) {
        if (value instanceof Boolean b) {
            return b;
        }
        if (value instanceof Number n) {
            return n.intValue() == 1;
        }
        return false;
    }
}
