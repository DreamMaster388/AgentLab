package com.agentlab;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.context.annotation.Import;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 03 管理端列表：分页形状、夹紧、只出元数据、关键字、倒序。
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Import(TestcontainersConfiguration.class)
class AdminAgentConfigListIntegrationTest {

    @Autowired
    private TestRestTemplate restTemplate;

    @Test
    @DisplayName("列表返回分页结构与总数的形状")
    void listReturnsPagingEnvelope() {
        create("列表形状", "描述", Map.of());

        Map<String, Object> page = dataOf(get("/api/admin/agent-configs"));

        assertThat(page).containsOnlyKeys("page", "size", "total", "items");
        assertThat(page.get("page")).isEqualTo(1);
        assertThat(page.get("size")).isEqualTo(20);
        assertThat(((Number) page.get("total")).longValue()).isGreaterThanOrEqualTo(1);
        assertThat(page.get("items")).isInstanceOf(List.class);
    }

    @Test
    @DisplayName("每页条数缺省 20，页号缺省 1")
    void pagingDefaults() {
        Map<String, Object> page = dataOf(get("/api/admin/agent-configs"));

        assertThat(page.get("page")).isEqualTo(1);
        assertThat(page.get("size")).isEqualTo(20);
    }

    @Test
    @DisplayName("超出范围的参数被夹紧而不报错：size 超上限夹到 100，page 小于 1 夹到 1")
    void outOfRangeParamsAreClamped() {
        ResponseEntity<Map> tooLarge = get("/api/admin/agent-configs?page=0&size=9999");

        assertThat(tooLarge.getStatusCode()).isEqualTo(HttpStatus.OK);
        Map<String, Object> page = dataOf(tooLarge);
        assertThat(page.get("page")).isEqualTo(1);
        assertThat(page.get("size")).isEqualTo(100);

        ResponseEntity<Map> negative = get("/api/admin/agent-configs?page=-5&size=-1");
        assertThat(negative.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(dataOf(negative).get("page")).isEqualTo(1);
        assertThat(((Number) dataOf(negative).get("size")).intValue()).isPositive();
    }

    @Test
    @DisplayName("列表项只含元数据，不含配置内容")
    void itemsExcludeConfig() {
        create("只出元数据", "不该看到 config", Map.of("tools", "Read"));

        List<Map<String, Object>> items = itemsOf(get("/api/admin/agent-configs?size=100"));
        Map<String, Object> mine = items.stream()
                .filter(i -> "只出元数据".equals(i.get("name")))
                .findFirst()
                .orElseThrow();

        assertThat(mine).containsOnlyKeys("agent_config_id", "name", "description", "created_at", "updated_at");
        assertThat(mine).doesNotContainKey("config");
    }

    @Test
    @DisplayName("关键字能命中名称、描述、编号三者中的任意一个")
    void keywordMatchesNameDescriptionAndId() {
        String nameMarker = "kw-name-x1";
        String descMarker = "kw-desc-y2";
        Map<String, Object> target = create(nameMarker, "普通描述", Map.of());
        String id = String.valueOf(target.get("agent_config_id"));
        create("无关键字", "这里含 " + descMarker, Map.of());

        assertThat(namesOf(search(nameMarker))).contains(nameMarker);
        assertThat(namesOf(search(descMarker))).contains("无关键字");

        List<Map<String, Object>> byId = itemsOf(get("/api/admin/agent-configs?keyword=" + id));
        assertThat(byId).hasSize(1);
        assertThat(byId.getFirst().get("agent_config_id")).isEqualTo(id);
    }

    @Test
    @DisplayName("结果按创建时间倒序，最新在前")
    void resultsAreOrderedByCreatedAtDesc() {
        create("倒序-早", null, Map.of());
        create("倒序-中", null, Map.of());
        create("倒序-晚", null, Map.of());

        List<String> order = namesOf(get("/api/admin/agent-configs?keyword=倒序"));

        assertThat(order).containsExactly("倒序-晚", "倒序-中", "倒序-早");
    }

    @Test
    @DisplayName("空表时返回空列表与总数 0，而不是错误")
    void emptyTableReturnsEmptyList() {
        // 用一个不可能命中的关键字，等价于验证空结果形状
        Map<String, Object> page = dataOf(get("/api/admin/agent-configs?keyword=不可能命中-" + System.nanoTime()));

        assertThat(page.get("total")).isEqualTo(0);
        assertThat((List<?>) page.get("items")).isEmpty();
    }

    @Test
    @DisplayName("分页真实生效：size=2 时当页只有 2 条，总数仍是全量")
    void pagingActuallySlices() {
        String marker = "分页-" + System.nanoTime();
        for (int i = 0; i < 5; i++) {
            create(marker + "-" + i, null, Map.of());
        }

        Map<String, Object> first = dataOf(get("/api/admin/agent-configs?keyword=" + marker + "&page=1&size=2"));

        assertThat(first.get("total")).isEqualTo(5);
        assertThat((List<?>) first.get("items")).hasSize(2);
    }

    // ---------- helpers ----------

    private Map<String, Object> create(String name, String description, Map<String, Object> config) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("name", name);
        if (description != null) {
            body.put("description", description);
        }
        body.put("config", config);
        ResponseEntity<Map> response = restTemplate.postForEntity("/api/admin/agent-configs", body, Map.class);
        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.CREATED);
        assertThat(response.getBody()).containsEntry("code", 0);
        return (Map<String, Object>) response.getBody().get("data");
    }

    private ResponseEntity<Map> get(String path) {
        return restTemplate.getForEntity(path, Map.class);
    }

    private List<Map<String, Object>> itemsOf(ResponseEntity<Map> response) {
        return (List<Map<String, Object>>) dataOf(response).get("items");
    }

    private List<String> namesOf(ResponseEntity<Map> response) {
        List<String> names = new ArrayList<>();
        for (Map<String, Object> item : itemsOf(response)) {
            names.add(String.valueOf(item.get("name")));
        }
        return names;
    }

    private ResponseEntity<Map> search(String keyword) {
        return get("/api/admin/agent-configs?size=100&keyword=" + keyword);
    }

    private static Map<String, Object> dataOf(ResponseEntity<Map> response) {
        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
        Map<String, Object> body = response.getBody();
        assertThat(body).containsEntry("code", 0);
        return (Map<String, Object>) body.get("data");
    }
}
