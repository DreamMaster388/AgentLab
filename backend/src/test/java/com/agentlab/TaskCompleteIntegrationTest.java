package com.agentlab;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.context.annotation.Import;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;

import java.math.BigDecimal;
import java.math.BigInteger;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 01 首次提交结果：正常成功 / 正常失败各自落成 {@code succeeded} / {@code failed} 并把
 * 补丁与指标写进独立结果表；{@code ok} 的空串 {@code error} 在库里是 {@code NULL}；
 * 请求体不合规 400；任务不存在 404。
 *
 * <p>期望值来自契约与规格字面量：响应只有 {@code accepted: true}、状态取值、
 * 落库字段与请求逐字段对应，不由被测代码推导。
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Import(TestcontainersConfiguration.class)
class TaskCompleteIntegrationTest {

    @Autowired
    private TestRestTemplate restTemplate;

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @Test
    @DisplayName("正常成功提交：200 且响应只有 accepted，任务变 succeeded，结果行字段与请求一致")
    void okSubmissionStoresResult() {
        String taskId = claimedTask("worker-own", "ok__case-1");

        Map<String, Object> body = okBody("worker-own", "ok__case-1", "diff --git a/x b/x\n+fix\n");
        ResponseEntity<Map> response = complete(taskId, body);

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(response.getBody()).containsOnlyKeys("accepted");
        assertThat(response.getBody().get("accepted")).isEqualTo(true);

        assertThat(statusOf(taskId)).isEqualTo("succeeded");

        Map<String, Object> result = resultOf(taskId);
        assertThat(result.get("instance_id")).isEqualTo("ok__case-1");
        assertThat(result.get("model_patch")).isEqualTo("diff --git a/x b/x\n+fix\n");
        assertThat(result.get("error")).as("ok 提交的 error 落成 NULL").isNull();
        assertThat(((Number) result.get("steps")).intValue()).isEqualTo(30);
        assertThat(((Number) result.get("tokens")).longValue()).isEqualTo(260981L);
        assertThat((BigDecimal) result.get("total_cost")).isEqualByComparingTo("0.0759");
        assertThat(((Number) result.get("duration_seconds")).doubleValue()).isEqualTo(92.305);
        assertThat(result.get("completed_at")).isNotNull();
    }

    @Test
    @DisplayName("completed_at 取数据库时钟：与提交时刻的数据库当前时间相符")
    void completedAtUsesDatabaseClock() {
        String taskId = claimedTask("worker-clock", "clock__case-1");

        complete(taskId, okBody("worker-clock", "clock__case-1", ""));

        Double driftSeconds = jdbcTemplate.queryForObject(
                "select abs(timestampdiff(microsecond, completed_at, now(3))) / 1000000 "
                        + "from task_result where task_id = ?",
                Double.class, taskId);
        assertThat(driftSeconds).as("completed_at 与数据库当前时间之差").isLessThan(5.0);
    }

    @Test
    @DisplayName("正常失败提交：200，任务变 failed，错误信息与补丁（可为空串）可查")
    void errorSubmissionStoresFailure() {
        String taskId = claimedTask("worker-fail", "fail__case-1");
        Map<String, Object> body = errorBody("worker-fail", "fail__case-1", "RuntimeError: image unavailable");

        ResponseEntity<Map> response = complete(taskId, body);

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(response.getBody()).containsOnlyKeys("accepted");

        assertThat(statusOf(taskId)).isEqualTo("failed");
        Map<String, Object> result = resultOf(taskId);
        assertThat(result.get("error")).isEqualTo("RuntimeError: image unavailable");
        assertThat(result.get("model_patch")).isEqualTo("");
        assertThat(((Number) result.get("steps")).intValue()).isZero();
        assertThat(((Number) result.get("tokens")).longValue()).isZero();
    }

    @Test
    @DisplayName("提交成功后任务仍保留归属三列，结果表只有一行")
    void successKeepsOwnershipAndSingleResultRow() {
        String taskId = claimedTask("worker-keep", "keep__case-1");
        Map<String, Object> before = taskRowOf(taskId);

        complete(taskId, okBody("worker-keep", "keep__case-1", "patch"));

        Map<String, Object> after = taskRowOf(taskId);
        assertThat(after.get("status")).isEqualTo("succeeded");
        assertThat(after.get("worker_id")).isEqualTo("worker-keep");
        assertThat(after.get("claimed_at")).isEqualTo(before.get("claimed_at"));
        assertThat(after.get("lease_expires_at")).isEqualTo(before.get("lease_expires_at"));
        assertThat(countResults(taskId)).isEqualTo(1);
    }

    @Test
    @DisplayName("管理端任务管理视图字段集不变：不含任何结果内容")
    void adminTaskViewHasNoResultFields() {
        String taskId = claimedTask("worker-view", "view__case-1");
        complete(taskId, okBody("worker-view", "view__case-1", "patch"));

        ResponseEntity<Map> detail = restTemplate.getForEntity("/api/admin/tasks/" + taskId, Map.class);
        Map<String, Object> data = (Map<String, Object>) detail.getBody().get("data");

        assertThat(data).containsOnlyKeys(
                "task_id", "agent_config_id", "executor", "payload", "status", "created_at", "updated_at");
        assertThat(data.get("status")).isEqualTo("succeeded");
    }

    @Test
    @DisplayName("请求体不合规返回 400 裸错误体，且不产生任何状态或结果写入")
    void invalidBodiesReturn400() {
        String taskId = claimedTask("worker-bad", "bad__case-1");
        Map<String, Object> before = taskRowOf(taskId);

        Map<String, Object> missingField = okBody("worker-bad", "bad__case-1", "p");
        missingField.remove("steps");
        Map<String, Object> unknownField = okBody("worker-bad", "bad__case-1", "p");
        unknownField.put("unknown_field", 1);
        Map<String, Object> wrongType = okBody("worker-bad", "bad__case-1", "p");
        wrongType.put("steps", "30");
        Map<String, Object> negativeSteps = okBody("worker-bad", "bad__case-1", "p");
        negativeSteps.put("steps", -1);
        Map<String, Object> badStatus = okBody("worker-bad", "bad__case-1", "p");
        badStatus.put("status", "done");
        Map<String, Object> okWithError = okBody("worker-bad", "bad__case-1", "p");
        okWithError.put("error", "boom");
        Map<String, Object> errorWithoutError = errorBody("worker-bad", "bad__case-1", "");
        Map<String, Object> badInstanceId = okBody("worker-bad", "no-double-underscore", "p");
        Map<String, Object> emptyWorker = okBody("", "bad__case-1", "p");
        Map<String, Object> tooLongWorker = okBody("x".repeat(129), "bad__case-1", "p");
        Map<String, Object> stepsOverflow = okBody("worker-bad", "bad__case-1", "p");
        stepsOverflow.put("steps", 2147483648L);
        Map<String, Object> tokensOverflow = okBody("worker-bad", "bad__case-1", "p");
        tokensOverflow.put("tokens", new BigInteger("9223372036854775808"));
        Map<String, Object> negativeCost = okBody("worker-bad", "bad__case-1", "p");
        negativeCost.put("total_cost", -0.01);
        Map<String, Object> costOverflow = okBody("worker-bad", "bad__case-1", "p");
        costOverflow.put("total_cost", new BigDecimal("100000000"));
        Map<String, Object> negativeDuration = okBody("worker-bad", "bad__case-1", "p");
        negativeDuration.put("duration_seconds", -1);
        Map<String, Object> durationOverflow = okBody("worker-bad", "bad__case-1", "p");
        durationOverflow.put("duration_seconds", new BigDecimal("1e400"));

        for (Map<String, Object> body : List.of(
                missingField, unknownField, wrongType, negativeSteps, badStatus,
                okWithError, errorWithoutError, badInstanceId, emptyWorker,
                tooLongWorker, stepsOverflow, tokensOverflow, negativeCost, costOverflow,
                negativeDuration, durationOverflow)) {
            ResponseEntity<Map> response = complete(taskId, body);
            assertThat(response.getStatusCode()).as("请求体 %s", body).isEqualTo(HttpStatus.BAD_REQUEST);
            assertThat(response.getBody()).as("错误体只含 detail").containsOnlyKeys("detail");
            assertThat(String.valueOf(response.getBody().get("detail"))).isNotBlank();
        }

        assertThat(taskRowOf(taskId)).isEqualTo(before);
        assertThat(countResults(taskId)).isZero();
    }

    @Test
    @DisplayName("请求体不是 JSON 对象时返回 400")
    void nonObjectBodyReturns400() {
        String taskId = claimedTask("worker-array", "arr__case-1");

        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);
        ResponseEntity<Map> response = restTemplate.exchange(
                "/api/tasks/" + taskId + "/complete", HttpMethod.POST,
                new HttpEntity<>("[\"worker-array\"]", headers), Map.class);

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(response.getBody()).containsOnlyKeys("detail");
        assertThat(countResults(taskId)).isZero();
    }

    @Test
    @DisplayName("不存在的任务返回 404，不插入任何结果行")
    void unknownTaskReturns404() {
        String missingId = UUID.randomUUID().toString();

        ResponseEntity<Map> response = complete(missingId, okBody("worker-any", "any__case-1", "p"));

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
        assertThat(response.getBody()).containsOnlyKeys("detail");
        assertThat(response.getBody().get("detail")).isEqualTo("任务不存在");
        assertThat(countResults(missingId)).isZero();

        ResponseEntity<Map> malformed = complete("not-a-uuid", okBody("worker-any", "any__case-1", "p"));
        assertThat(malformed.getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
        assertThat(malformed.getBody()).containsOnlyKeys("detail");
    }

    // ---------- helpers ----------

    private ResponseEntity<Map> complete(String taskId, Map<String, Object> body) {
        return restTemplate.postForEntity("/api/tasks/" + taskId + "/complete", body, Map.class);
    }

    private static Map<String, Object> okBody(String workerId, String instanceId, String modelPatch) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("worker_id", workerId);
        body.put("status", "ok");
        body.put("instance_id", instanceId);
        body.put("model_patch", modelPatch);
        body.put("error", "");
        body.put("steps", 30);
        body.put("tokens", 260981);
        body.put("total_cost", 0.0759);
        body.put("duration_seconds", 92.305);
        return body;
    }

    private static Map<String, Object> errorBody(String workerId, String instanceId, String error) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("worker_id", workerId);
        body.put("status", "error");
        body.put("instance_id", instanceId);
        body.put("model_patch", "");
        body.put("error", error);
        body.put("steps", 0);
        body.put("tokens", 0);
        body.put("total_cost", 0);
        body.put("duration_seconds", 0);
        return body;
    }

    private String statusOf(String taskId) {
        return jdbcTemplate.queryForObject("select status from task where task_id = ?", String.class, taskId);
    }

    private Map<String, Object> taskRowOf(String taskId) {
        return jdbcTemplate.queryForMap(
                "select status, worker_id, claimed_at, lease_expires_at, updated_at from task where task_id = ?",
                taskId);
    }

    private Map<String, Object> resultOf(String taskId) {
        return jdbcTemplate.queryForMap("select * from task_result where task_id = ?", taskId);
    }

    private int countResults(String taskId) {
        return jdbcTemplate.queryForObject(
                "select count(*) from task_result where task_id = ?", Integer.class, taskId);
    }

    /** 直接写一行已领任务（payload 的 instance_id 与参数一致），租约 60 秒。 */
    private String claimedTask(String workerId, String instanceId) {
        String configId = UUID.randomUUID().toString();
        jdbcTemplate.update(
                "insert into agent_config (agent_config_id, name, description, config) values (?, ?, null, '{}')",
                configId, "完成-" + configId.substring(0, 8));

        String taskId = UUID.randomUUID().toString();
        jdbcTemplate.update(
                "insert into task (task_id, agent_config_id, executor, payload, status, "
                        + "worker_id, claimed_at, lease_expires_at) "
                        + "values (?, ?, 'swebench_generate', ?, 'claimed', ?, now(3), "
                        + "date_add(now(3), interval 60 second))",
                taskId, configId, "{\"instance_id\":\"" + instanceId + "\"}", workerId);
        return taskId;
    }
}
