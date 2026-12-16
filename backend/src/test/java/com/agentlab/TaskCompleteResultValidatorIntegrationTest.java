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
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 05 按执行器分派的结果校验器：{@code swebench_generate} 的子类只要求
 * {@code result.instance_id} 是非空字符串且等于任务载荷里的那个，其余字段一律放行；
 * 校验不过 400 且整个事务回滚；执行器没有对应校验器时 500；已完成的同 worker 重复提交
 * 仍 200 短路、不跑子类。
 *
 * <p>期望值来自规格：状态码、库里状态与行数，不由被测代码推导。
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Import(TestcontainersConfiguration.class)
class TaskCompleteResultValidatorIntegrationTest {

    @Autowired
    private TestRestTemplate restTemplate;

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @Test
    @DisplayName("结果体只有 instance_id 一个键也接受：其余字段一律不校验")
    void minimalResultWithMatchingInstanceIdIsAccepted() {
        String taskId = claimedTask("worker-min", "min__case-1", "swebench_generate");

        ResponseEntity<Map> response = complete(taskId,
                body("worker-min", "ok", Map.of("instance_id", "min__case-1")));

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(statusOf(taskId)).isEqualTo("succeeded");
        assertThat(countResults(taskId)).isEqualTo(1);
    }

    @Test
    @DisplayName("结果体带任意未知字段都放行：校验器不比对未知键")
    void unknownFieldsAreAllowed() {
        String taskId = claimedTask("worker-unknown", "unk__case-1", "swebench_generate");
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("instance_id", "unk__case-1");
        result.put("steps", "not-a-number");
        result.put("error", 42);
        result.put("whatever", Map.of("nested", List.of(1, 2)));

        ResponseEntity<Map> response = complete(taskId, body("worker-unknown", "ok", result));

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(countResults(taskId)).isEqualTo(1);
    }

    @Test
    @DisplayName("结果体不合规一律 400：缺 instance_id、非字符串、空串、与载荷不符，且任务与结果表都不动")
    void invalidResultsReturn400AndChangeNothing() {
        String taskId = claimedTask("worker-val", "val__case-1", "swebench_generate");
        Map<String, Object> before = jdbcTemplate.queryForMap(
                "select status, worker_id, claimed_at, lease_expires_at, updated_at from task where task_id = ?",
                taskId);

        List<Map<String, Object>> invalidResults = List.of(
                Map.of("model_patch", "patch"),
                Map.of("instance_id", 123),
                Map.of("instance_id", ""),
                Map.of("instance_id", "   "),
                Map.of("instance_id", "val__case-99"),
                Map.of(),
                Map.of("instance_id", List.of("val__case-1")));

        for (Map<String, Object> result : invalidResults) {
            ResponseEntity<Map> response = complete(taskId, body("worker-val", "ok", result));

            assertThat(response.getStatusCode()).as("结果体 %s", result).isEqualTo(HttpStatus.BAD_REQUEST);
            assertThat(response.getBody()).containsOnlyKeys("detail");
            assertThat(String.valueOf(response.getBody().get("detail"))).isNotBlank();
        }

        assertThat(jdbcTemplate.queryForMap(
                "select status, worker_id, claimed_at, lease_expires_at, updated_at from task where task_id = ?",
                taskId)).isEqualTo(before);
        assertThat(countResults(taskId)).isZero();
    }

    @Test
    @DisplayName("status = error 的提交同样过结果校验器：缺 instance_id 也 400")
    void errorStatusAlsoGoesThroughResultValidator() {
        String taskId = claimedTask("worker-err", "err__case-1", "swebench_generate");

        ResponseEntity<Map> response = complete(taskId, body("worker-err", "error", Map.of("error", "boom")));

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(statusOf(taskId)).isEqualTo("claimed");
        assertThat(countResults(taskId)).isZero();
    }

    @Test
    @DisplayName("执行器没有对应校验器时返回 500，任务状态不变、不落结果行")
    void missingValidatorReturns500() {
        String taskId = claimedTask("worker-judge", "judge__case-1", "swebench_judge");

        ResponseEntity<Map> response = complete(taskId,
                body("worker-judge", "ok", Map.of("instance_id", "judge__case-1")));

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.INTERNAL_SERVER_ERROR);
        assertThat(response.getBody()).containsOnlyKeys("detail");
        assertThat(statusOf(taskId)).isEqualTo("claimed");
        assertThat(countResults(taskId)).isZero();
    }

    @Test
    @DisplayName("已完成任务的同 worker 重复提交短路在子类校验之前：结果体不合规仍 200 且不改库")
    void duplicateShortCircuitsBeforeResultValidator() {
        String taskId = claimedTask("worker-short", "short__case-1", "swebench_generate");
        assertThat(complete(taskId, body("worker-short", "ok", Map.of("instance_id", "short__case-1")))
                .getStatusCode()).isEqualTo(HttpStatus.OK);
        Map<String, Object> resultBefore = jdbcTemplate.queryForMap(
                "select * from task_result where task_id = ?", taskId);

        ResponseEntity<Map> response = complete(taskId, body("worker-short", "ok", Map.of("model_patch", "x")));

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(response.getBody()).containsOnlyKeys("accepted");
        assertThat(jdbcTemplate.queryForMap("select * from task_result where task_id = ?", taskId))
                .isEqualTo(resultBefore);
        assertThat(countResults(taskId)).isEqualTo(1);
    }

    // ---------- helpers ----------

    private ResponseEntity<Map> complete(String taskId, Map<String, Object> body) {
        return restTemplate.postForEntity("/api/tasks/" + taskId + "/complete", body, Map.class);
    }

    private static Map<String, Object> body(String workerId, String status, Map<String, Object> result) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("worker_id", workerId);
        body.put("attempt", 1);
        body.put("status", status);
        body.put("result", result);
        return body;
    }

    private String claimedTask(String workerId, String instanceId, String executor) {
        String configId = UUID.randomUUID().toString();
        jdbcTemplate.update(
                "insert into agent_config (agent_config_id, name, description, config) values (?, ?, null, '{}')",
                configId, "结果校验-" + configId.substring(0, 8));

        String taskId = UUID.randomUUID().toString();
        jdbcTemplate.update(
                "insert into task (task_id, agent_config_id, executor, payload, status, attempt, "
                        + "worker_id, claimed_at, lease_expires_at) "
                        + "values (?, ?, ?, ?, 'claimed', 1, ?, now(3), date_add(now(3), interval 60 second))",
                taskId, configId, executor, "{\"instance_id\":\"" + instanceId + "\"}", workerId);
        return taskId;
    }

    private String statusOf(String taskId) {
        return jdbcTemplate.queryForObject("select status from task where task_id = ?", String.class, taskId);
    }

    private int countResults(String taskId) {
        return jdbcTemplate.queryForObject(
                "select count(*) from task_result where task_id = ?", Integer.class, taskId);
    }
}
