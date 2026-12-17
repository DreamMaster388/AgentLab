package com.agentlab;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.context.annotation.Import;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * 01 数据集与数据集实例落库：两表列、主键、外键 RESTRICT、可读 slug 主键、
 * 不同数据集可重名实例、数据集编号分页按实例编号升序。
 *
 * <p>真实 MySQL 容器 + 真实 Flyway；表结构直接查 information_schema，不经过实体或 mapper。
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Import(TestcontainersConfiguration.class)
class DatasetSchemaIntegrationTest {

    @Autowired
    private TestRestTemplate restTemplate;

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @Test
    @DisplayName("迁移历史里有建数据集两张表的脚本且执行成功")
    void migrationHistoryContainsDatasetMigration() {
        List<Map<String, Object>> history = jdbcTemplate.queryForList(
                "select version, description, success from flyway_schema_history order by installed_rank");
        Map<String, Object> datasetMigration = history.stream()
                .filter(row -> "9".equals(String.valueOf(row.get("version"))))
                .findFirst()
                .orElseThrow();
        assertThat(String.valueOf(datasetMigration.get("description")).toLowerCase()).contains("dataset");
        assertThat(history).allSatisfy(row -> assertThat(isSuccess(row.get("success"))).isTrue());
    }

    @Test
    @DisplayName("dataset 表列与主键符合规格：可读 slug 主键、名称与版本非空定长、样本数量非负")
    void datasetColumnsMatchSpec() {
        Map<String, Map<String, Object>> columns = columnsOf("dataset");

        assertThat(columns).containsOnlyKeys("id", "name", "revision", "instance_count");
        assertThat(String.valueOf(columns.get("id").get("column_type"))).startsWith("varchar(");
        assertThat(String.valueOf(columns.get("id").get("column_key"))).isEqualTo("PRI");
        assertThat(String.valueOf(columns.get("id").get("is_nullable"))).isEqualTo("NO");
        assertThat(String.valueOf(columns.get("name").get("column_type"))).startsWith("varchar(");
        assertThat(String.valueOf(columns.get("name").get("is_nullable"))).isEqualTo("NO");
        assertThat(String.valueOf(columns.get("revision").get("column_type"))).startsWith("varchar(");
        assertThat(String.valueOf(columns.get("revision").get("is_nullable"))).isEqualTo("NO");
        assertThat(String.valueOf(columns.get("instance_count").get("column_type"))).isEqualTo("int");
        assertThat(String.valueOf(columns.get("instance_count").get("is_nullable"))).isEqualTo("NO");

        List<Map<String, Object>> uniqueIndexes = jdbcTemplate.queryForList(
                "select index_name, group_concat(column_name order by seq_in_index) as cols "
                        + "from information_schema.statistics "
                        + "where table_schema = database() and table_name = 'dataset' and non_unique = 0 "
                        + "group by index_name");
        assertThat(uniqueIndexes).as("唯一约束只来自主键，不加 (name, revision) 唯一约束").hasSize(1);
        assertThat(String.valueOf(uniqueIndexes.get(0).get("cols"))).isEqualTo("id");
    }

    @Test
    @DisplayName("dataset_instance 表列、主键、外键与索引符合规格")
    void datasetInstanceColumnsAndForeignKeyMatchSpec() {
        Map<String, Map<String, Object>> columns = columnsOf("dataset_instance");

        assertThat(columns).containsOnlyKeys("id", "dataset_id", "instance_id", "data");
        assertThat(String.valueOf(columns.get("id").get("column_key"))).isEqualTo("PRI");
        assertThat(String.valueOf(columns.get("dataset_id").get("is_nullable"))).isEqualTo("NO");
        assertThat(String.valueOf(columns.get("instance_id").get("is_nullable"))).isEqualTo("NO");
        assertThat(String.valueOf(columns.get("data").get("column_type"))).isEqualTo("json");
        assertThat(String.valueOf(columns.get("data").get("is_nullable"))).isEqualTo("NO");

        List<Map<String, Object>> fks = jdbcTemplate.queryForList(
                "select rc.constraint_name, rc.delete_rule, kcu.column_name, "
                        + "kcu.referenced_table_name, kcu.referenced_column_name "
                        + "from information_schema.referential_constraints rc "
                        + "join information_schema.key_column_usage kcu "
                        + "  on kcu.constraint_schema = rc.constraint_schema "
                        + " and kcu.constraint_name = rc.constraint_name "
                        + "where rc.constraint_schema = database() and kcu.table_name = 'dataset_instance'");
        assertThat(fks).hasSize(1);
        Map<String, Object> fk = fks.get(0);
        assertThat(fk.get("column_name")).isEqualTo("dataset_id");
        assertThat(fk.get("referenced_table_name")).isEqualTo("dataset");
        assertThat(fk.get("referenced_column_name")).isEqualTo("id");
        assertThat(String.valueOf(fk.get("delete_rule"))).isEqualToIgnoringCase("RESTRICT");

        List<Map<String, Object>> compositeUnique = jdbcTemplate.queryForList(
                "select index_name, group_concat(column_name order by seq_in_index) as cols "
                        + "from information_schema.statistics "
                        + "where table_schema = database() and table_name = 'dataset_instance' "
                        + "and non_unique = 0 group by index_name");
        assertThat(compositeUnique).as("唯一约束只有主键 id，没有额外的 (dataset_id, instance_id) 唯一键")
                .allSatisfy(idx -> assertThat(String.valueOf(idx.get("cols"))).isEqualTo("id"));
    }

    @Test
    @DisplayName("主键拼法保证同一数据集实例唯一，不同数据集可重复同一实例编号")
    void primaryKeyPrefixAllowsSameInstanceIdAcrossDatasets() {
        String suffix = Long.toHexString(System.nanoTime());
        jdbcTemplate.update("insert into dataset (id, name, revision, instance_count) values (?, ?, ?, ?)",
                "pk-a-" + suffix, "A", "rev", 1);
        jdbcTemplate.update("insert into dataset (id, name, revision, instance_count) values (?, ?, ?, ?)",
                "pk-b-" + suffix, "B", "rev", 1);

        jdbcTemplate.update("insert into dataset_instance (id, dataset_id, instance_id, data) "
                        + "values (?, ?, ?, cast('{}' as json))",
                "pk-a-" + suffix + ":x__y-1", "pk-a-" + suffix, "x__y-1");
        jdbcTemplate.update("insert into dataset_instance (id, dataset_id, instance_id, data) "
                        + "values (?, ?, ?, cast('{}' as json))",
                "pk-b-" + suffix + ":x__y-1", "pk-b-" + suffix, "x__y-1");

        assertThatThrownBy(() -> jdbcTemplate.update(
                "insert into dataset_instance (id, dataset_id, instance_id, data) "
                        + "values (?, ?, ?, cast('{}' as json))",
                "pk-a-" + suffix + ":x__y-1", "pk-a-" + suffix, "x__y-1"))
                .isInstanceOf(DataIntegrityViolationException.class);
    }

    @Test
    @DisplayName("外键 RESTRICT：数据集被实例引用时不可删；实例的 dataset_id 必须存在")
    void foreignKeyRestrictsDeleteAndRejectsUnknownDataset() {
        String suffix = Long.toHexString(System.nanoTime());
        String datasetId = "fk-" + suffix;
        jdbcTemplate.update("insert into dataset (id, name, revision, instance_count) values (?, ?, ?, ?)",
                datasetId, "FK", "rev", 1);
        jdbcTemplate.update("insert into dataset_instance (id, dataset_id, instance_id, data) "
                        + "values (?, ?, ?, cast('{}' as json))",
                datasetId + ":x__y-1", datasetId, "x__y-1");

        assertThatThrownBy(() -> jdbcTemplate.update("delete from dataset where id = ?", datasetId))
                .isInstanceOf(DataIntegrityViolationException.class);

        assertThatThrownBy(() -> jdbcTemplate.update(
                "insert into dataset_instance (id, dataset_id, instance_id, data) values (?, ?, ?, cast('{}' as json))",
                "ghost-" + suffix + ":x__y-1", "ghost-" + suffix, "x__y-1"))
                .isInstanceOf(DataIntegrityViolationException.class);
    }

    @Test
    @DisplayName("dataset 约束：样本数量不能为负；name / revision 不能为空串")
    void datasetChecksRejectNegativeCountAndBlankText() {
        String suffix = Long.toHexString(System.nanoTime());
        for (Object[] args : List.of(
                new Object[]{"neg-" + suffix, "N", "rev", -1},
                new Object[]{"blankname-" + suffix, "", "rev", 0},
                new Object[]{"blankrev-" + suffix, "N", "", 0})) {
            assertThatThrownBy(() -> jdbcTemplate.update(
                    "insert into dataset (id, name, revision, instance_count) values (?, ?, ?, ?)", args))
                    .as("非法数据集行 %s", List.of(args))
                    .isInstanceOf(org.springframework.dao.DataAccessException.class);
        }
    }

    // ---------- helpers ----------

    private static boolean isSuccess(Object value) {
        if (value instanceof Boolean b) {
            return b;
        }
        return value instanceof Number n && n.intValue() != 0;
    }

    private Map<String, Map<String, Object>> columnsOf(String table) {
        java.util.Map<String, Map<String, Object>> result = new java.util.LinkedHashMap<>();
        for (Map<String, Object> row : jdbcTemplate.queryForList(
                "select column_name, column_type, is_nullable, column_key, column_default "
                        + "from information_schema.columns where table_schema = database() and table_name = ?",
                table)) {
            result.put(String.valueOf(row.get("column_name")), row);
        }
        return result;
    }
}
