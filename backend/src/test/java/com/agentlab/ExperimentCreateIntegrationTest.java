package com.agentlab;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.context.annotation.Import;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 02 创建实验即展开 N×R 条生成任务：取实例编号升序前 N 条、每条重复 1..R 轮；
 * 实验直接落 running、完成时间为空；字段与范围校验 400、配置或数据集不存在 404、
 * N 超过实际实例行数 400（基准是实际行数，不是 dataset.instance_count）；重名合法。
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Import(TestcontainersConfiguration.class)
class ExperimentCreateIntegrationTest {

    private static final ObjectMapper JSON = new ObjectMapper();

    @Autowired
    private TestRestTemplate restTemplate;

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @Test
    @DisplayName("创建实验成功：201、实验字段齐全、running、完成时间为空")
    void createExperimentReturnsView() {
        String datasetId = datasetWithInstances("exp-basic", 3);
        String configId = createConfig("实验用配置");

        ResponseEntity<Map> response = post(body("基础实验", "描述", configId, datasetId, 2, 1));

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.CREATED);
        Map<String, Object> data = dataOf(response);
        assertThat(data).containsOnlyKeys(
                "experiment_id", "name", "description", "agent_config_id", "dataset_id",
                "instance_count", "repetitions", "status", "created_at", "completed_at");
        assertThat(data.get("name")).isEqualTo("基础实验");
        assertThat(data.get("description")).isEqualTo("描述");
        assertThat(data.get("agent_config_id")).isEqualTo(configId);
        assertThat(data.get("dataset_id")).isEqualTo(datasetId);
        assertThat(data.get("instance_count")).isEqualTo(2);
        assertThat(data.get("repetitions")).isEqualTo(1);
        assertThat(data.get("status")).isEqualTo("running");
        assertThat(data.get("completed_at")).isNull();
        assertThat(data.get("created_at")).isNotNull();
        assertThat(UUID.fromString(String.valueOf(data.get("experiment_id")))).isNotNull();
    }

    @Test
    @DisplayName("展开 N×R 条生成任务，取实例编号升序前 N 条，轮次 1..R，每对恰一条")
    void expandsTasksByInstanceOrderAndRepetition() {
        // 实例编号按字典序排是 case-10 < case-2 < case-9（不是数值序），前 2 条应是 case-10 与 case-2
        String datasetId = datasetWithInstanceNumbers("exp-order", List.of(2, 9, 10));
        String configId = createConfig("展开用配置");

        ResponseEntity<Map> response = post(body("展开", null, configId, datasetId, 2, 3));
        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.CREATED);
        String experimentId = String.valueOf(dataOf(response).get("experiment_id"));

        List<Map<String, Object>> rows = jdbcTemplate.queryForList(
                "select instance_id, repetition, executor, status, attempt, agent_config_id, "
                        + "dataset_id, payload from task where experiment_id = ? "
                        + "order by instance_id, repetition", experimentId);

        assertThat(rows).hasSize(6);
        List<String> instances = rows.stream().map(r -> String.valueOf(r.get("instance_id"))).toList();
        assertThat(instances).containsExactly(
                "exp-order__case-10", "exp-order__case-10", "exp-order__case-10",
                "exp-order__case-2", "exp-order__case-2", "exp-order__case-2");
        List<Integer> repetitions = rows.stream().map(r -> ((Number) r.get("repetition")).intValue()).toList();
        assertThat(repetitions).containsExactly(1, 2, 3, 1, 2, 3);

        assertThat(rows).allSatisfy(row -> {
            assertThat(row.get("executor")).isEqualTo("swebench_generate");
            assertThat(row.get("status")).isEqualTo("pending");
            assertThat(((Number) row.get("attempt")).intValue()).isZero();
            assertThat(row.get("agent_config_id")).isEqualTo(configId);
            assertThat(row.get("dataset_id")).isEqualTo(datasetId);
        });

        // 每条的载荷来自各自实例的原始样本（instance_id 对得上）
        assertThat(rows).allSatisfy(row -> {
            Map<String, Object> payload = parse(String.valueOf(row.get("payload")));
            assertThat(payload.get("instance_id")).isEqualTo(row.get("instance_id"));
        });
    }

    @Test
    @DisplayName("同名实验可重复创建，不报冲突")
    void duplicateNamesAreAllowed() {
        String datasetId = datasetWithInstances("exp-dup", 1);
        String configId = createConfig("重名用配置");

        assertThat(post(body("同一个名字", null, configId, datasetId, 1, 1)).getStatusCode())
                .isEqualTo(HttpStatus.CREATED);
        assertThat(post(body("同一个名字", null, configId, datasetId, 1, 1)).getStatusCode())
                .isEqualTo(HttpStatus.CREATED);

        Integer count = jdbcTemplate.queryForObject(
                "select count(*) from experiment where name = ?", Integer.class, "同一个名字");
        assertThat(count).isEqualTo(2);
    }

    @Test
    @DisplayName("字段缺失或范围非法返回 400 包装体且不落实验")
    void missingOrInvalidFieldsReturn400() {
        String datasetId = datasetWithInstances("exp-bad", 2);
        String configId = createConfig("非法入参用配置");

        List<Map<String, Object>> bodies = List.of(
                body(null, null, configId, datasetId, 1, 1),
                body("   ", null, configId, datasetId, 1, 1),
                body("缺配置", null, null, datasetId, 1, 1),
                body("缺数据集", null, configId, null, 1, 1),
                body("N 为零", null, configId, datasetId, 0, 1),
                body("R 为零", null, configId, datasetId, 1, 0),
                body("N 为负", null, configId, datasetId, -1, 1),
                body("R 缺省", null, configId, datasetId, 1, null),
                body("N 缺省", null, configId, datasetId, null, 1));

        for (Map<String, Object> body : bodies) {
            ResponseEntity<Map> response = post(body);
            assertThat(response.getStatusCode()).as("入参 %s", body).isEqualTo(HttpStatus.BAD_REQUEST);
            assertThat(response.getBody()).containsKey("code");
            assertThat(((Number) response.getBody().get("code")).intValue()).isNotZero();
        }

        assertThat(jdbcTemplate.queryForObject(
                "select count(*) from experiment where agent_config_id = ?", Integer.class, configId)).isZero();
    }

    @Test
    @DisplayName("配置不存在 404「agent 配置不存在」，数据集不存在 404「数据集不存在」")
    void missingReferencesReturn404() {
        String datasetId = datasetWithInstances("exp-ref", 1);
        String configId = createConfig("存在性用配置");

        ResponseEntity<Map> noConfig = post(
                body("缺配置", null, UUID.randomUUID().toString(), datasetId, 1, 1));
        assertThat(noConfig.getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
        assertThat(String.valueOf(noConfig.getBody().get("message"))).isEqualTo("agent 配置不存在");

        ResponseEntity<Map> noDataset = post(
                body("缺数据集", null, configId, "no-such-dataset-xyz", 1, 1));
        assertThat(noDataset.getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
        assertThat(String.valueOf(noDataset.getBody().get("message"))).isEqualTo("数据集不存在");

        assertThat(jdbcTemplate.queryForObject(
                "select count(*) from experiment where agent_config_id = ?", Integer.class, configId)).isZero();
    }

    @Test
    @DisplayName("N 超过实际实例行数返回 400：基准是实际行数，不是 dataset.instance_count")
    void instanceCountOverActualRowsReturns400() {
        String datasetId = datasetWithInstances("exp-over", 2);
        // 把数据集行上的样本数量写得更大，校验仍以实际行数为准
        jdbcTemplate.update("update dataset set instance_count = 99 where id = ?", datasetId);
        String configId = createConfig("上限用配置");

        ResponseEntity<Map> response = post(body("超上限", null, configId, datasetId, 3, 1));

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(jdbcTemplate.queryForObject(
                "select count(*) from experiment where agent_config_id = ?", Integer.class, configId)).isZero();
        assertThat(jdbcTemplate.queryForObject(
                "select count(*) from task where agent_config_id = ?", Integer.class, configId)).isZero();
    }

    @Test
    @DisplayName("载荷校验失败时整条实验与任务都不落库")
    void invalidInstancePayloadRollsBackWholeExperiment() {
        String datasetId = "exp-badpayload-" + Long.toHexString(System.nanoTime());
        jdbcTemplate.update("insert into dataset (id, name, revision, instance_count) values (?, ?, ?, ?)",
                datasetId, "坏样本数据集", "rev-test", 2);
        jdbcTemplate.update(
                "insert into dataset_instance (id, dataset_id, instance_id, data) values (?, ?, ?, cast(? as json))",
                datasetId + ":bad-1", datasetId, "bad-1", TestPayloads.generate("bad__case-1"));
        // 第二条塞进未知字段，生成载荷校验器必拒
        jdbcTemplate.update(
                "insert into dataset_instance (id, dataset_id, instance_id, data) values (?, ?, ?, cast(? as json))",
                datasetId + ":bad-2", datasetId, "bad-2",
                "{\"instance_id\":\"bad__case-2\",\"patch\":\"leak\"}");
        String configId = createConfig("回滚用配置");

        ResponseEntity<Map> response = post(body("回滚", null, configId, datasetId, 2, 2));

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(jdbcTemplate.queryForObject(
                "select count(*) from experiment where agent_config_id = ?", Integer.class, configId)).isZero();
        assertThat(jdbcTemplate.queryForObject(
                "select count(*) from task where agent_config_id = ?", Integer.class, configId)).isZero();
    }

    @Test
    @DisplayName("展开出的任务能被既有领取接口正常领取")
    void expandedTasksAreClaimable() {
        // 领取不定序：先清掉其它用例留下的可领取行，保证领到的是本次展开的
        jdbcTemplate.update("delete from task_result where task_id in "
                + "(select task_id from (select task_id from task where source_task_id is not null) t)");
        jdbcTemplate.update("delete from task where source_task_id is not null");
        jdbcTemplate.update("delete from task where status in ('pending', 'expired')");

        String datasetId = datasetWithInstances("exp-claim", 1);
        String configId = createConfig("领取用配置");

        ResponseEntity<Map> response = post(body("领取", null, configId, datasetId, 1, 1));
        String experimentId = String.valueOf(dataOf(response).get("experiment_id"));

        Map<String, Object> claimBody = new LinkedHashMap<>();
        claimBody.put("worker_id", "exp-worker");
        claimBody.put("executors", List.of("swebench_generate"));
        ResponseEntity<Map> claimed = restTemplate.postForEntity("/api/tasks/claim", claimBody, Map.class);

        assertThat(claimed.getStatusCode()).isEqualTo(HttpStatus.OK);
        String claimedTaskId = String.valueOf(claimed.getBody().get("task_id"));
        String claimedExperiment = jdbcTemplate.queryForObject(
                "select experiment_id from task where task_id = ?", String.class, claimedTaskId);
        assertThat(claimedExperiment).isEqualTo(experimentId);
    }

    // ---------- helpers ----------

    private String datasetWithInstances(String prefix, int count) {
        List<Integer> numbers = new ArrayList<>();
        for (int i = 1; i <= count; i++) {
            numbers.add(i);
        }
        return datasetWithInstanceNumbers(prefix, numbers);
    }

    /** 建数据集与若干条实例：实例编号形如 {@code <prefix>__case-<n>}，data 与编号一致。 */
    private String datasetWithInstanceNumbers(String prefix, List<Integer> numbers) {
        String datasetId = prefix + "-" + Long.toHexString(System.nanoTime());
        jdbcTemplate.update(
                "insert into dataset (id, name, revision, instance_count) values (?, ?, ?, ?)",
                datasetId, "测试数据集 " + prefix, "rev-test", numbers.size());
        for (int n : numbers) {
            String instanceId = prefix + "__case-" + n;
            jdbcTemplate.update(
                    "insert into dataset_instance (id, dataset_id, instance_id, data) values (?, ?, ?, cast(? as json))",
                    datasetId + ":" + instanceId, datasetId, instanceId,
                    TestPayloads.generate(instanceId));
        }
        return datasetId;
    }

    private String createConfig(String name) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("name", name);
        body.put("config", Map.of("tools", List.of("Read")));
        ResponseEntity<Map> response = restTemplate.postForEntity("/api/admin/agent-configs", body, Map.class);
        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.CREATED);
        return String.valueOf(((Map<String, Object>) response.getBody().get("data")).get("agent_config_id"));
    }

    private ResponseEntity<Map> post(Map<String, Object> body) {
        return restTemplate.postForEntity("/api/admin/experiments", body, Map.class);
    }

    private static Map<String, Object> body(String name, String description, String configId,
                                            String datasetId, Integer instanceCount, Integer repetitions) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("name", name);
        if (description != null) {
            body.put("description", description);
        }
        body.put("agent_config_id", configId);
        body.put("dataset_id", datasetId);
        body.put("instance_count", instanceCount);
        body.put("repetitions", repetitions);
        return body;
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> dataOf(ResponseEntity<Map> response) {
        assertThat(response.getBody()).isNotNull();
        return (Map<String, Object>) response.getBody().get("data");
    }

    private static Map<String, Object> parse(String json) {
        try {
            return JSON.readValue(json, Map.class);
        } catch (Exception ex) {
            throw new IllegalStateException(ex);
        }
    }
}
