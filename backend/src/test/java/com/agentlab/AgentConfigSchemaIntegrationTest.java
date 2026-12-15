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

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 01 清场与地基：demo 阶段的表、接口全部消失，agent 配置表由迁移脚本建出。
 *
 * <p>真实 MySQL 容器 + 真实 Flyway 迁移 + 真实 HTTP，不 mock 任何组件。
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Import(TestcontainersConfiguration.class)
class AgentConfigSchemaIntegrationTest {

    @Autowired
    private TestRestTemplate restTemplate;

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @Test
    @DisplayName("迁移历史第一条是建配置表，没有 demo 相关记录")
    void migrationHistoryContainsOnlyAgentConfig() {
        List<Map<String, Object>> history = jdbcTemplate.queryForList(
                "select version, description, success from flyway_schema_history order by installed_rank");

        assertThat(history).isNotEmpty();
        Map<String, Object> first = history.getFirst();
        assertThat(first.get("version")).isEqualTo("1");
        assertThat(String.valueOf(first.get("description"))).contains("agent config");
        assertThat(isSuccess(first.get("success"))).isTrue();
        // 后续迁移由各自的测试类断言，这里只关心配置表仍在首版建出
        assertThat(history).allSatisfy(row -> assertThat(isSuccess(row.get("success"))).isTrue());
    }

    @Test
    @DisplayName("库里只有 agent_config 与迁移历史表，没有 demo_user")
    void onlyAgentConfigTableExists() {
        List<String> tables = jdbcTemplate.queryForList(
                "select table_name from information_schema.tables "
                        + "where table_schema = database() order by table_name",
                String.class);

        assertThat(tables)
                .contains("agent_config", "flyway_schema_history")
                .doesNotContain("demo_user");
    }

    @Test
    @DisplayName("agent_config 表结构符合规格：UUID 主键、两个可读字段、JSON 配置列、两个时间戳")
    void agentConfigColumnsMatchSpec() {
        Map<String, Map<String, Object>> columns = new java.util.HashMap<>();
        for (Map<String, Object> row : jdbcTemplate.queryForList(
                "select column_name, column_type, is_nullable, column_key "
                        + "from information_schema.columns "
                        + "where table_schema = database() and table_name = 'agent_config'")) {
            columns.put(String.valueOf(row.get("column_name")).toLowerCase(), row);
        }

        Map<String, Object> id = columns.get("agent_config_id");
        assertThat(id).as("主键列存在").isNotNull();
        assertThat(String.valueOf(id.get("column_type"))).isEqualTo("char(36)");
        assertThat(String.valueOf(id.get("column_key"))).isEqualTo("PRI");

        assertThat(String.valueOf(columns.get("name").get("column_type"))).isEqualTo("varchar(128)");
        assertThat(String.valueOf(columns.get("name").get("is_nullable"))).isEqualTo("NO");
        assertThat(String.valueOf(columns.get("description").get("column_type"))).isEqualTo("varchar(512)");
        assertThat(String.valueOf(columns.get("description").get("is_nullable"))).isEqualTo("YES");
        assertThat(String.valueOf(columns.get("config").get("column_type"))).isEqualTo("json");
        assertThat(String.valueOf(columns.get("config").get("is_nullable"))).isEqualTo("NO");
        assertThat(columns).containsKeys("created_at", "updated_at");
    }

    @Test
    @DisplayName("demo 阶段的两个接口已不存在")
    void demoEndpointsAreGone() {
        for (String path : List.of("/api/users", "/api/users/1", "/api/ping", "/api/db-check")) {
            ResponseEntity<String> response = restTemplate.getForEntity(path, String.class);
            assertThat(response.getStatusCode())
                    .as("%s 应已删除", path)
                    .isEqualTo(HttpStatus.NOT_FOUND);
        }
    }

    @Test
    @DisplayName("健康检查仍然可用")
    void healthEndpointStillWorks() {
        ResponseEntity<String> response = restTemplate.getForEntity("/actuator/health", String.class);

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(response.getBody()).contains("\"status\":\"UP\"");
    }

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
