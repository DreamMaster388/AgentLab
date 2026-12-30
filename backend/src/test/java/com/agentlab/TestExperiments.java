package com.agentlab;

import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 测试夹具：任务只能由实验展开产生，因此需要造任务的用例都要先建实验。
 *
 * <p>{@link #SHARED_EXPERIMENT_ID} 是直接插 {@code task} 行的用例共用的那一条实验：它自带
 * 一份专用配置（不与被测配置相同，因此不改变任何配置的引用计数）。测试 SQL 里把它写成
 * 字面量即可，不必为每条 insert 追加参数——{@link TestDatasets#ensure(JdbcTemplate)} 会幂等地
 * 备好这行。
 */
final class TestExperiments {

    /** 固定实验编号（UUID 形状），供直接插 task 行的测试 SQL 当字面量引用。 */
    static final String SHARED_EXPERIMENT_ID = "00000000-0000-0000-0000-00000000e001";

    /** 该共享实验引用的专用配置（不参与任何被测断言，也不被删除）。 */
    static final String SHARED_CONFIG_ID = "00000000-0000-0000-0000-00000000c001";

    private TestExperiments() {
    }

    /**
     * 幂等准备共享实验行与其引用的专用配置行。
     *
     * <p>由 {@link TestDatasets#ensure(JdbcTemplate)} 调用：那已经备好了实验需要的
     * {@code dataset} 与 {@code dataset_instance}。
     */
    static void ensureShared(JdbcTemplate jdbcTemplate) {
        TestDatasets.ensureDatasetAndInstance(jdbcTemplate);
        TestConfigs.createIfAbsent(jdbcTemplate, SHARED_CONFIG_ID, "测试夹具专用配置");
        jdbcTemplate.update(
                "insert ignore into experiment (experiment_id, name, agent_config_id, dataset_id, "
                        + "instance_count, repetitions, status) values (?, '测试夹具专用实验', ?, ?, 1, 1, 'running')",
                SHARED_EXPERIMENT_ID, SHARED_CONFIG_ID, TestDatasets.DATASET_ID);
    }

    /**
     * 直接写一行运行中的实验（取 1 条实例、重复 1 轮），返回实验编号。
     *
     * <p>给「不需要经由创建接口」的用例备一个实验归属：列值全部由本方法给定，
     * 调用方只说明它挂在哪个配置与数据集下。
     */
    static String insertExperiment(JdbcTemplate jdbcTemplate, String name, String configId, String datasetId) {
        String experimentId = java.util.UUID.randomUUID().toString();
        jdbcTemplate.update(
                "insert into experiment (experiment_id, name, agent_config_id, dataset_id, "
                        + "instance_count, repetitions, status) values (?, ?, ?, ?, 1, 1, 'running')",
                experimentId, name, configId, datasetId);
        return experimentId;
    }

    /**
     * 通过管理端接口建一条实验（创建即展开任务），返回实验编号。
     *
     * @param instanceCount 取该数据集实例编号升序前 N 条
     * @param repetitions   每条实例的重复轮数
     */
    static String createExperiment(TestRestTemplate restTemplate, String configId, String datasetId,
                                   int instanceCount, int repetitions) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("name", "测试实验");
        body.put("agent_config_id", configId);
        body.put("dataset_id", datasetId);
        body.put("instance_count", instanceCount);
        body.put("repetitions", repetitions);
        ResponseEntity<Map> response = restTemplate.postForEntity("/api/admin/experiments", body, Map.class);
        assertThat(response.getStatusCode()).as("创建实验应 201：%s", response.getBody())
                .isEqualTo(HttpStatus.CREATED);
        @SuppressWarnings("unchecked")
        Map<String, Object> data = (Map<String, Object>) response.getBody().get("data");
        return String.valueOf(data.get("experiment_id"));
    }

    /** 把某个数据集的唯一那条实例展开成一条任务（N=1、R=1），返回任务编号。 */
    static String createSingleTask(TestRestTemplate restTemplate, JdbcTemplate jdbcTemplate,
                                   String configId, String datasetId) {
        String experimentId = createExperiment(restTemplate, configId, datasetId, 1, 1);
        return onlyTaskOf(jdbcTemplate, experimentId);
    }

    /** 某实验展开出的任务编号，按实例编号升序、轮次升序。 */
    static List<String> taskIdsOf(JdbcTemplate jdbcTemplate, String experimentId) {
        return jdbcTemplate.queryForList(
                "select task_id from task where experiment_id = ? order by instance_id, repetition",
                String.class, experimentId);
    }

    /** 某实验展开出的唯一一条任务编号；不是恰好一条就报错。 */
    static String onlyTaskOf(JdbcTemplate jdbcTemplate, String experimentId) {
        List<String> ids = taskIdsOf(jdbcTemplate, experimentId);
        assertThat(ids).as("实验 %s 应恰好展开一条任务", experimentId).hasSize(1);
        return ids.get(0);
    }
}
