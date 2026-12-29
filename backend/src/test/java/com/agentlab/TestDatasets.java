package com.agentlab;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.jdbc.core.JdbcTemplate;

import java.util.Map;
import java.util.UUID;

/**
 * 测试夹具：为直接插 task 行的用例准备 {@code dataset}（{@code fk_task_dataset} 要求
 * {@code dataset_id} 存在）与一条 {@code dataset_instance}（判分入队按
 * {@code (dataset_id, instance_id)} 回读它解析判分载荷）。
 *
 * <p>直接插 task 行的用例统一引用 {@link #DATASET_ID} 与 {@link #INSTANCE_ID}；
 * {@link #ensure(JdbcTemplate)} 同时确保这条实例存在、且 {@code data} 是合法的 16 字段样本。
 *
 * <p>任务只能由实验展开产生，因此直接插 task 行的用例还要一个实验行：见
 * {@link TestExperiments#ensure(JdbcTemplate, String)}。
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

    /**
     * 为一份 16 字段样本新建一个独立数据集与一条实例行（实例编号取样本里的
     * {@code instance_id}），返回数据集编号。每次调用用新数据集编号，避免跨用例撞主键。
     */
    static String createDatasetFor(JdbcTemplate jdbcTemplate, Map<String, Object> data) {
        String datasetId = "ds-" + UUID.randomUUID();
        jdbcTemplate.update("insert into dataset (id, name, revision, instance_count) values (?, ?, ?, ?)",
                datasetId, "测试数据集", "rev-test", 1);
        String instanceId = String.valueOf(data.get("instance_id"));
        jdbcTemplate.update(
                "insert into dataset_instance (id, dataset_id, instance_id, data) values (?, ?, ?, cast(? as json))",
                datasetId + ":" + instanceId, datasetId, instanceId, JSON.valueToTree(data).toString());
        TestExperiments.ensureShared(jdbcTemplate);
        return datasetId;
    }

    /** 直接写入一条数据集实例行（供回滚等用例构造合法或非法的原始样本）。 */
    static void insertInstance(JdbcTemplate jdbcTemplate, String datasetId, String instanceId, String dataJson) {
        jdbcTemplate.update("insert into dataset (id, name, revision, instance_count) values (?, ?, ?, ?)",
                datasetId, "测试数据集", "rev-test", 1);
        jdbcTemplate.update(
                "insert into dataset_instance (id, dataset_id, instance_id, data) values (?, ?, ?, cast(? as json))",
                datasetId + ":" + instanceId, datasetId, instanceId, dataJson);
        TestExperiments.ensureShared(jdbcTemplate);
    }
}
