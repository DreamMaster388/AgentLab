package com.agentlab;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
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

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 01 首次提交结果：请求体顶层只有 {@code worker_id} / {@code status} / {@code result}；
 * 结果体原样落进结果表、平台不解释也不裁剪其中的键；{@code ok} 落 {@code succeeded}、
 * {@code error} 落 {@code failed}；协议层不合规 400；任务不存在 404。
 *
 * <p>期望值来自规格字面量：响应只有 {@code accepted: true}、状态取值、结果体读回与提交逐字段
 * 相等（含空串 {@code error} 不被改写成 null），不由被测代码推导。
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Import(TestcontainersConfiguration.class)
class TaskCompleteIntegrationTest {

    private static final ObjectMapper JSON = new ObjectMapper();

    @Autowired
    private TestRestTemplate restTemplate;

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @Test
    @DisplayName("正常成功提交：200 且响应只有 accepted，任务变 succeeded，结果体原样落库")
    void okSubmissionStoresResultVerbatim() {
        String taskId = claimedTask("worker-own", "ok__case-1");
        Map<String, Object> result = swebenchResult("ok__case-1", "diff --git a/x b/x\n+fix\n", "");

        ResponseEntity<Map> response = complete(taskId, okBody("worker-own", "ok", result));

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(response.getBody()).containsOnlyKeys("accepted");
        assertThat(response.getBody().get("accepted")).isEqualTo(true);

        assertThat(statusOf(taskId)).isEqualTo("succeeded");

        Map<String, Object> row = resultRowOf(taskId);
        assertThat(row.keySet()).containsOnly("task_id", "result", "completed_at");
        assertThat(row.get("completed_at")).isNotNull();
        assertThat(jsonOf(row)).as("结果体原样落库，空串 error 不被改写成 null")
                .isEqualTo(JSON.valueToTree(result));
    }

    @Test
    @DisplayName("结果体里的任意键都被原样保留：平台不裁剪、不校验未知字段")
    void arbitraryResultKeysArePreserved() {
        String taskId = claimedTask("worker-extra", "extra__case-1");
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("instance_id", "extra__case-1");
        result.put("model_patch", "patch");
        result.put("nested", Map.of("k", List.of(1, 2, 3), "flag", true));
        result.put("unknown_metric", 12.5);
        result.put("empty_list", List.of());

        ResponseEntity<Map> response = complete(taskId, okBody("worker-extra", "ok", result));

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(jsonOf(resultRowOf(taskId))).isEqualTo(JSON.valueToTree(result));
    }

    @Test
    @DisplayName("completed_at 取数据库时钟：与提交时刻的数据库当前时间相符")
    void completedAtUsesDatabaseClock() {
        String taskId = claimedTask("worker-clock", "clock__case-1");

        complete(taskId, okBody("worker-clock", "ok", swebenchResult("clock__case-1", "", "")));

        Double driftSeconds = jdbcTemplate.queryForObject(
                "select abs(timestampdiff(microsecond, completed_at, now(3))) / 1000000 "
                        + "from task_result where task_id = ?",
                Double.class, taskId);
        assertThat(driftSeconds).as("completed_at 与数据库当前时间之差").isLessThan(5.0);
    }

    @Test
    @DisplayName("正常失败提交：200，任务变 failed，结果体里的错误文本与空补丁可查")
    void errorSubmissionStoresFailure() {
        String taskId = claimedTask("worker-fail", "fail__case-1");
        Map<String, Object> result = swebenchResult("fail__case-1", "", "RuntimeError: image unavailable");
        result.put("steps", 0);
        result.put("tokens", 0);

        ResponseEntity<Map> response = complete(taskId, okBody("worker-fail", "error", result));

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(response.getBody()).containsOnlyKeys("accepted");

        assertThat(statusOf(taskId)).isEqualTo("failed");
        JsonNode stored = jsonOf(resultRowOf(taskId));
        assertThat(stored.get("error").textValue()).isEqualTo("RuntimeError: image unavailable");
        assertThat(stored.get("model_patch").textValue()).isEqualTo("");
        assertThat(stored.get("steps").intValue()).isZero();
        assertThat(stored.get("tokens").longValue()).isZero();
    }

    @Test
    @DisplayName("生成任务提交成功或失败都不自动创建判分任务")
    void completionDoesNotCreateJudgeTask() {
        for (String status : List.of("ok", "error")) {
            String taskId = claimedTask("worker-nojudge-" + status, "nojudge__case-1");
            Map<String, Object> result = swebenchResult("nojudge__case-1", "patch", "");
            if ("error".equals(status)) {
                result.put("model_patch", "");
            }

            ResponseEntity<Map> response = complete(taskId, okBody("worker-nojudge-" + status, status, result));

            assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
            assertThat(response.getBody()).containsOnlyKeys("accepted");
            assertThat(jdbcTemplate.queryForObject(
                    "select count(*) from task where source_task_id = ?", Integer.class, taskId)).isZero();
        }
    }

    @Test
    @DisplayName("提交成功后任务仍保留归属三列，结果表只有一行")
    void successKeepsOwnershipAndSingleResultRow() {
        String taskId = claimedTask("worker-keep", "keep__case-1");
        Map<String, Object> before = taskRowOf(taskId);

        complete(taskId, okBody("worker-keep", "ok", swebenchResult("keep__case-1", "patch", "")));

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
        complete(taskId, okBody("worker-view", "ok", swebenchResult("view__case-1", "patch", "")));

        ResponseEntity<Map> detail = restTemplate.getForEntity("/api/admin/tasks/" + taskId, Map.class);
        Map<String, Object> data = (Map<String, Object>) detail.getBody().get("data");

        assertThat(data).containsOnlyKeys(
                "task_id", "agent_config_id", "source_task_id", "dataset_id", "instance_id", "experiment_id", "repetition", "executor", "payload", "status", "attempt", "created_at", "updated_at");
        assertThat(data.get("status")).isEqualTo("succeeded");
    }

    @Test
    @DisplayName("协议层不合规返回 400 裸错误体，且不产生任何状态或结果写入")
    void invalidProtocolBodiesReturn400() {
        String taskId = claimedTask("worker-bad", "bad__case-1");
        Map<String, Object> before = taskRowOf(taskId);

        List<Map<String, Object>> invalidBodies = new ArrayList<>();

        Map<String, Object> missingResult = leafBody("worker-bad", "ok");
        missingResult.remove("result");
        invalidBodies.add(missingResult);

        Map<String, Object> missingStatus = leafBody("worker-bad", "ok");
        missingStatus.remove("status");
        invalidBodies.add(missingStatus);

        Map<String, Object> missingWorker = leafBody("worker-bad", "ok");
        missingWorker.remove("worker_id");
        invalidBodies.add(missingWorker);

        Map<String, Object> oldFlatBody = swebenchResult("bad__case-1", "patch", "");
        oldFlatBody.put("worker_id", "worker-bad");
        oldFlatBody.put("status", "ok");
        invalidBodies.add(oldFlatBody);

        Map<String, Object> badStatus = leafBody("worker-bad", "done");
        invalidBodies.add(badStatus);

        Map<String, Object> statusNotString = leafBody("worker-bad", "ok");
        statusNotString.put("status", 1);
        invalidBodies.add(statusNotString);

        Map<String, Object> emptyWorker = leafBody("", "ok");
        invalidBodies.add(emptyWorker);

        Map<String, Object> blankWorker = leafBody("   ", "ok");
        invalidBodies.add(blankWorker);

        Map<String, Object> tooLongWorker = leafBody("x".repeat(129), "ok");
        invalidBodies.add(tooLongWorker);

        Map<String, Object> numericWorker = leafBody("worker-bad", "ok");
        numericWorker.put("worker_id", 4242);
        invalidBodies.add(numericWorker);

        Map<String, Object> resultIsString = leafBody("worker-bad", "ok");
        resultIsString.put("result", "text");
        invalidBodies.add(resultIsString);

        Map<String, Object> resultIsArray = leafBody("worker-bad", "ok");
        resultIsArray.put("result", List.of(1, 2));
        invalidBodies.add(resultIsArray);

        Map<String, Object> resultIsNull = leafBody("worker-bad", "ok");
        resultIsNull.put("result", null);
        invalidBodies.add(resultIsNull);

        for (Map<String, Object> body : invalidBodies) {
            ResponseEntity<Map> response = complete(taskId, body);
            assertThat(response.getStatusCode()).as("请求体 %s", body).isEqualTo(HttpStatus.BAD_REQUEST);
            assertThat(response.getBody()).as("错误体只含 detail").containsOnlyKeys("detail");
            assertThat(String.valueOf(response.getBody().get("detail"))).isNotBlank();
        }

        assertThat(taskRowOf(taskId)).isEqualTo(before);
        assertThat(countResults(taskId)).isZero();
    }

    @Test
    @DisplayName("顶层多余字段被忽略，提交照常成功")
    void extraTopLevelFieldsAreIgnored() {
        String taskId = claimedTask("worker-extra", "extra-top__case-1");
        Map<String, Object> body = okBody("worker-extra", "ok",
                swebenchResult("extra-top__case-1", "patch", ""));
        body.put("instance_id", "extra-top__case-1");

        ResponseEntity<Map> response = complete(taskId, body);

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(statusOf(taskId)).isEqualTo("succeeded");
        assertThat(countResults(taskId)).isEqualTo(1);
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

        ResponseEntity<Map> response = complete(missingId,
                okBody("worker-any", "ok", swebenchResult("any__case-1", "p", "")));

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
        assertThat(response.getBody()).containsOnlyKeys("detail");
        assertThat(response.getBody().get("detail")).isEqualTo("任务不存在");
        assertThat(countResults(missingId)).isZero();

        ResponseEntity<Map> malformed = complete("not-a-uuid",
                okBody("worker-any", "ok", swebenchResult("any__case-1", "p", "")));
        assertThat(malformed.getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
        assertThat(malformed.getBody()).containsOnlyKeys("detail");
    }

    // ---------- helpers ----------

    private ResponseEntity<Map> complete(String taskId, Map<String, Object> body) {
        return restTemplate.postForEntity("/api/tasks/" + taskId + "/complete", body, Map.class);
    }

    /** 只有顶层四键的协议请求体。 */
    private static Map<String, Object> leafBody(String workerId, String status) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("worker_id", workerId);
        body.put("attempt", 1);
        body.put("status", status);
        body.put("result", swebenchResult("bad__case-1", "patch", ""));
        return body;
    }

    private static Map<String, Object> okBody(String workerId, String status, Map<String, Object> result) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("worker_id", workerId);
        body.put("attempt", 1);
        body.put("status", status);
        body.put("result", result);
        return body;
    }

    private static Map<String, Object> swebenchResult(String instanceId, String modelPatch, String error) {
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("instance_id", instanceId);
        result.put("model_patch", modelPatch);
        result.put("error", error);
        result.put("steps", 30);
        result.put("tokens", 260981);
        result.put("total_cost", 0.0759);
        result.put("duration_seconds", 92.305);
        return result;
    }

    private String statusOf(String taskId) {
        return jdbcTemplate.queryForObject("select status from task where task_id = ?", String.class, taskId);
    }

    private Map<String, Object> taskRowOf(String taskId) {
        return jdbcTemplate.queryForMap(
                "select status, worker_id, claimed_at, lease_expires_at, updated_at from task where task_id = ?",
                taskId);
    }

    private Map<String, Object> resultRowOf(String taskId) {
        return jdbcTemplate.queryForMap("select * from task_result where task_id = ?", taskId);
    }

    private static JsonNode jsonOf(Map<String, Object> resultRow) {
        try {
            return JSON.readTree(String.valueOf(resultRow.get("result")));
        } catch (Exception ex) {
            throw new AssertionError("结果列不是合法 JSON", ex);
        }
    }

    private int countResults(String taskId) {
        return jdbcTemplate.queryForObject(
                "select count(*) from task_result where task_id = ?", Integer.class, taskId);
    }

    /** 直接写一行已领任务（payload 的 instance_id 与参数一致），租约 60 秒。 */
    private String claimedTask(String workerId, String instanceId) {
        return TestTasks.builder(jdbcTemplate)
                .status("claimed")
                .worker(workerId)
                .samplePayload(instanceId)
                .insert();
    }
}
