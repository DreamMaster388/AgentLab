package com.agentlab;

import org.springframework.jdbc.core.JdbcTemplate;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;

/**
 * 测试夹具：{@code task} 行的唯一造行入口（列清单只在这里出现一处）。
 *
 * <p>通用入口是 {@link #builder(JdbcTemplate)}：每个列都有默认值，{@link Builder#column}
 * 可以逐列覆盖（含显式置空），{@link #raw} 是给夹具表达不了的插入用的兜底。
 * 状态预设（{@link #pending} / {@link #claimed} / {@link #succeeded} / {@link #failed} /
 * {@link #exhausted} / {@link #judge}）只补该状态必须配套的列：显式设过的列一律优先，
 * 派生只补没设过的列。
 *
 * <p>造行前会幂等备好共享的 {@code dataset} / {@code dataset_instance} / 共享配置与实验行；
 * 没有给配置时另建一份新配置，因此多次调用互不干扰。显式传入的上游编号原样使用，
 * 夹具不会为它新建行——负向用例正是靠这一点写出一条指向不存在上游的任务行。
 */
final class TestTasks {

    /** 已领取 / 已终态任务用的默认 worker 归属。 */
    static final String DEFAULT_WORKER_ID = "w-fixture";

    private static final String DEFAULT_INSTANCE_ID = TestDatasets.INSTANCE_ID;
    private static final String DEFAULT_PAYLOAD_INSTANCE_ID = "test__seed-1";

    private TestTasks() {
    }

    /** 通用入口：字段默认值齐全，按需覆盖。 */
    static Builder builder(JdbcTemplate jdbcTemplate) {
        return new Builder(jdbcTemplate);
    }

    /** 一条待领取的生成任务（载荷取共享实例的同形样本）。 */
    static String pending(JdbcTemplate jdbcTemplate) {
        return builder(jdbcTemplate).status("pending").insert();
    }

    /** 同上，但载荷里的 {@code instance_id} 用参数给定（任务列的 {@code instance_id} 仍是共享实例）。 */
    static String pending(JdbcTemplate jdbcTemplate, String payloadInstanceId) {
        return builder(jdbcTemplate).status("pending").samplePayload(payloadInstanceId).insert();
    }

    /** 一条已领取的生成任务，租约偏移 {@code leaseOffsetSeconds} 秒（负值表示已过期）。 */
    static String claimed(JdbcTemplate jdbcTemplate, String workerId, int leaseOffsetSeconds) {
        return builder(jdbcTemplate)
                .status("claimed").worker(workerId).leaseOffsetSeconds(leaseOffsetSeconds).insert();
    }

    /** 同上，并指定尝试次数。 */
    static String claimed(JdbcTemplate jdbcTemplate, String workerId, int leaseOffsetSeconds, int attempt) {
        return builder(jdbcTemplate)
                .status("claimed").worker(workerId).leaseOffsetSeconds(leaseOffsetSeconds)
                .attempt(attempt).insert();
    }

    /** 一条已成功的生成任务（保留归属三列与尝试次数）。 */
    static String succeeded(JdbcTemplate jdbcTemplate, String workerId, int leaseOffsetSeconds, int attempt) {
        return builder(jdbcTemplate)
                .status("succeeded").worker(workerId).leaseOffsetSeconds(leaseOffsetSeconds)
                .attempt(attempt).insert();
    }

    /** 一条已失败的生成任务（保留归属三列与尝试次数）。 */
    static String failed(JdbcTemplate jdbcTemplate, String workerId, int leaseOffsetSeconds, int attempt) {
        return builder(jdbcTemplate)
                .status("failed").worker(workerId).leaseOffsetSeconds(leaseOffsetSeconds)
                .attempt(attempt).insert();
    }

    /** 一条尝试耗尽的生成任务（{@code attempt = 3}，保留归属三列）。 */
    static String exhausted(JdbcTemplate jdbcTemplate, String workerId, int leaseOffsetSeconds) {
        return builder(jdbcTemplate)
                .status("exhausted").worker(workerId).leaseOffsetSeconds(leaseOffsetSeconds).insert();
    }

    /**
     * 一条判分任务：{@code agent_config_id} 为空、{@code attempt = 0}、待领取，
     * 并继承来源生成任务的 {@code experiment_id} / {@code dataset_id} / {@code instance_id}
     * / {@code repetition}（从源行回读）。
     */
    static String judge(JdbcTemplate jdbcTemplate, String sourceTaskId) {
        Map<String, Object> source = jdbcTemplate.queryForMap(
                "select experiment_id, dataset_id, instance_id, repetition from task where task_id = ?",
                sourceTaskId);
        return builder(jdbcTemplate)
                .status("pending")
                .executor("swebench_judge")
                .sourceTask(sourceTaskId)
                .column("agent_config_id", null)
                .experiment(String.valueOf(source.get("experiment_id")))
                .dataset(String.valueOf(source.get("dataset_id")))
                .instance(String.valueOf(source.get("instance_id")))
                .repetition(((Number) source.get("repetition")).intValue())
                .payload("{\"instance_id\":\"" + source.get("instance_id") + "\",\"model_patch\":\"\"}")
                .insert();
    }

    /** 兜底入口：整条 SQL 由调用方给出，夹具不解析也不拼表名。 */
    static int raw(JdbcTemplate jdbcTemplate, String sql, Object... args) {
        return jdbcTemplate.update(sql, args);
    }

    /** 任务构造器：列值放进一个表里，插入时只对没设过的列补默认值。 */
    static final class Builder {

        private final JdbcTemplate jdbcTemplate;
        private final Map<String, Object> columns = new LinkedHashMap<>();
        private int leaseOffsetSeconds = 60;

        private Builder(JdbcTemplate jdbcTemplate) {
            this.jdbcTemplate = jdbcTemplate;
        }

        /** 逐列覆盖；值为 {@code null} 表示显式置空，值为 {@link Expr} 表示原样写进 SQL。 */
        Builder column(String name, Object value) {
            columns.put(name, value);
            return this;
        }

        Builder config(String configId) {
            return column("agent_config_id", configId);
        }

        Builder experiment(String experimentId) {
            return column("experiment_id", experimentId);
        }

        Builder dataset(String datasetId) {
            return column("dataset_id", datasetId);
        }

        Builder instance(String instanceId) {
            return column("instance_id", instanceId);
        }

        Builder repetition(int repetition) {
            return column("repetition", repetition);
        }

        Builder executor(String executor) {
            return column("executor", executor);
        }

        Builder status(String status) {
            return column("status", status);
        }

        Builder attempt(int attempt) {
            return column("attempt", attempt);
        }

        Builder worker(String workerId) {
            return column("worker_id", workerId);
            }

        Builder leaseOffsetSeconds(int seconds) {
            this.leaseOffsetSeconds = seconds;
            return this;
        }

        Builder sourceTask(String sourceTaskId) {
            return column("source_task_id", sourceTaskId);
        }

        /** 载荷取生成任务的十六字段同形样本，{@code instance_id} 用参数给定。 */
        Builder samplePayload(String payloadInstanceId) {
            return column("payload", TestPayloads.generate(payloadInstanceId));
        }

        /** 载荷取调用方给的原始 JSON 文本。 */
        Builder payload(String payloadJson) {
            return column("payload", payloadJson);
        }

        /** 写入并返回任务编号。 */
        String insert() {
            TestDatasets.ensure(jdbcTemplate);
            Map<String, Object> row = new LinkedHashMap<>(columns);
            putIfAbsent(row, "task_id", UUID.randomUUID().toString());
            putIfAbsent(row, "executor", "swebench_generate");
            putIfAbsent(row, "status", "pending");
            putIfAbsent(row, "dataset_id", TestDatasets.DATASET_ID);
            putIfAbsent(row, "instance_id", DEFAULT_INSTANCE_ID);
            putIfAbsent(row, "experiment_id", TestExperiments.SHARED_EXPERIMENT_ID);
            putIfAbsent(row, "repetition", 1);
            if (!row.containsKey("payload")) {
                row.put("payload", TestPayloads.generate(DEFAULT_PAYLOAD_INSTANCE_ID));
            }
            if (!row.containsKey("agent_config_id")) {
                // 判分任务不读配置：执行器是判分且没给配置时留空，其余造一份新配置
                row.put("agent_config_id",
                        "swebench_judge".equals(row.get("executor")) ? null : TestConfigs.create(jdbcTemplate));
            }
            deriveStateColumns(row);

            StringBuilder columnList = new StringBuilder();
            StringBuilder placeholders = new StringBuilder();
            java.util.List<Object> args = new java.util.ArrayList<>();
            for (Map.Entry<String, Object> entry : row.entrySet()) {
                if (columnList.length() > 0) {
                    columnList.append(", ");
                    placeholders.append(", ");
                }
                columnList.append(entry.getKey());
                Object value = entry.getValue();
                if (value instanceof Expr expr) {
                    placeholders.append(expr.sql());
                } else if ("payload".equals(entry.getKey()) && value != null) {
                    placeholders.append("cast(? as json)");
                    args.add(value);
                } else {
                    placeholders.append('?');
                    args.add(value);
                }
            }
            jdbcTemplate.update("insert into task (" + columnList + ") values (" + placeholders + ")",
                    args.toArray());
            return String.valueOf(row.get("task_id"));
        }

        /** 按状态补齐该状态必须配套的列；已设过的列不动。 */
        private void deriveStateColumns(Map<String, Object> row) {
            String status = String.valueOf(row.get("status"));
            boolean ownsTask = !"pending".equals(status);
            if (ownsTask) {
                putIfAbsent(row, "worker_id", DEFAULT_WORKER_ID);
                putIfAbsent(row, "claimed_at", Expr.of("now(3)"));
                putIfAbsent(row, "lease_expires_at", Expr.of(
                        leaseOffsetSeconds == 60
                                ? "date_add(now(3), interval 60 second)"
                                : "date_add(now(3), interval " + leaseOffsetSeconds + " second)"));
                putIfAbsent(row, "attempt", "exhausted".equals(status) ? 3 : 1);
            } else {
                putIfAbsent(row, "attempt", 0);
                putIfAbsent(row, "worker_id", null);
                putIfAbsent(row, "claimed_at", null);
                putIfAbsent(row, "lease_expires_at", null);
            }
            putIfAbsent(row, "created_at", Expr.of("now(3)"));
            putIfAbsent(row, "updated_at", Expr.of("now(3)"));
        }
    }

    private static void putIfAbsent(Map<String, Object> row, String column, Object value) {
        if (!row.containsKey(column)) {
            row.put(column, value);
        }
    }

    /** 原样写进 SQL 的表达式（如 {@code now(3)}），不占参数位。 */
    record Expr(String sql) {
        static Expr of(String sql) {
            return new Expr(sql);
        }
    }
}
