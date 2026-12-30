package com.agentlab;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.jdbc.core.JdbcTemplate;

import java.util.Map;
import java.util.UUID;

/**
 * 测试夹具：{@code dataset} 与 {@code dataset_instance} 行的唯一造行入口
 * （两张表的列清单只在这里出现）。
 *
 * <p>{@link #ensure(JdbcTemplate)} 幂等备好默认共享数据集与实例，以及直接插 task 行
 * 所需的共享实验行；需要独立数据集或实例的用例用 {@link #insertDataset} 与
 * {@link #addInstance}，值原样入参、不在夹具里校验——负向用例靠这一点造出非法行。
 */
final class TestDatasets {

    static final String DATASET_ID = "test-ds";
    static final String INSTANCE_ID = "test-inst";

    private static final ObjectMapper JSON = new ObjectMapper();

    private TestDatasets() {
    }

    /** 幂等准备测试数据集行、默认数据集实例行，以及直接插 task 行所需的共享实验行。 */
    static void ensure(JdbcTemplate jdbcTemplate) {
        ensureDatasetAndInstance(jdbcTemplate);
        TestExperiments.ensureShared(jdbcTemplate);
    }

    /** 只备 {@code dataset} 与 {@code dataset_instance}（共享实验行要用到它们）。 */
    static void ensureDatasetAndInstance(JdbcTemplate jdbcTemplate) {
        jdbcTemplate.update(
                "insert ignore into dataset (id, name, revision, instance_count) values (?, ?, ?, 0)",
                DATASET_ID, "测试数据集", "rev-test");
        jdbcTemplate.update(
                "insert ignore into dataset_instance (id, dataset_id, instance_id, data) values (?, ?, ?, cast(? as json))",
                DATASET_ID + ":" + INSTANCE_ID, DATASET_ID, INSTANCE_ID,
                TestPayloads.generate("test__seed-1"));
    }

    /** 写一行数据集行。值原样入参：非法取值会被数据库的 CHECK / 非空约束拒绝。 */
    static void insertDataset(JdbcTemplate jdbcTemplate, String datasetId, String name,
                              String revision, int instanceCount) {
        jdbcTemplate.update(
                "insert into dataset (id, name, revision, instance_count) values (?, ?, ?, ?)",
                datasetId, name, revision, instanceCount);
    }

    /** 写一行数据集实例（主键按 {@code <datasetId>:<instanceId>} 拼）。 */
    static void addInstance(JdbcTemplate jdbcTemplate, String datasetId, String instanceId, String dataJson) {
        jdbcTemplate.update(
                "insert into dataset_instance (id, dataset_id, instance_id, data) values (?, ?, ?, cast(? as json))",
                datasetId + ":" + instanceId, datasetId, instanceId, dataJson);
    }

    /**
     * 为一份 16 字段样本新建一个独立数据集与一条实例行（实例编号取样本里的
     * {@code instance_id}），返回数据集编号。每次调用用新数据集编号，避免跨用例撞主键。
     */
    static String createDatasetFor(JdbcTemplate jdbcTemplate, Map<String, Object> data) {
        String datasetId = "ds-" + UUID.randomUUID();
        String instanceId = String.valueOf(data.get("instance_id"));
        insertDataset(jdbcTemplate, datasetId, "测试数据集", "rev-test", 1);
        addInstance(jdbcTemplate, datasetId, instanceId, JSON.valueToTree(data).toString());
        TestExperiments.ensureShared(jdbcTemplate);
        return datasetId;
    }

    /** 直接写入一条数据集实例行（供回滚等用例构造合法或非法的原始样本）。 */
    static void insertInstance(JdbcTemplate jdbcTemplate, String datasetId, String instanceId, String dataJson) {
        insertDataset(jdbcTemplate, datasetId, "测试数据集", "rev-test", 1);
        addInstance(jdbcTemplate, datasetId, instanceId, dataJson);
        TestExperiments.ensureShared(jdbcTemplate);
    }
}
