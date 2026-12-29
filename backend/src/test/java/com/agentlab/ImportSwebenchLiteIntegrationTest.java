package com.agentlab;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.testcontainers.containers.MySQLContainer;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 03 SWE-bench Lite 300 例幂等导入：脚本在本机 MySQL 上跑两遍，结果仍是 1 条数据集 +
 * 300 条实例行、instance_count = 300、data 全 16 字段无 patch，管理端接口能看到。
 *
 * <p>脚本跑在 agent_env 解释器上（用其 datasets 读本机 HF 缓存的 arrow）。机器上没有
 * agent_env 时跳过，避免把开发机的环境路径写死进 CI。
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Import(TestcontainersConfiguration.class)
class ImportSwebenchLiteIntegrationTest {

    private static final ObjectMapper JSON = new ObjectMapper();

    private static final List<String> DATA_KEYS = List.of(
            "instance_id", "image", "problem_statement", "eval_script",
            "test_patch", "FAIL_TO_PASS", "PASS_TO_PASS",
            "repo", "version", "log_parser", "eval_type",
            "base_commit", "environment_setup_commit", "created_at", "difficulty", "hints_text");

    @Autowired
    private TestRestTemplate restTemplate;

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @Autowired
    private MySQLContainer<?> mysql;

    @AfterEach
    void cleanImportedRows() {
        jdbcTemplate.update("delete from dataset_instance where dataset_id = 'swebenchlite'");
        jdbcTemplate.update("delete from dataset where id = 'swebenchlite'");
    }

    @Test
    @DisplayName("导入脚本跑两遍：1 条数据集 + 300 条实例、count=300、data 16 字段无 patch")
    void importIsIdempotentAndComplete() throws Exception {
        Path python = findAgentEnvPython();
        Assumptions.assumeTrue(python != null, "本机找不到 agent_env 解释器，跳过导入脚本用例");

        Path repoRoot = repoRoot();
        Path arrow = findArrow();
        Assumptions.assumeTrue(arrow != null, "本机找不到 SWE-bench Lite 缓存 arrow，跳过");

        String mysqlCmd = mysqlCommand();
        runImport(python, repoRoot, arrow, mysqlCmd);
        runImport(python, repoRoot, arrow, mysqlCmd);

        Map<String, Object> dataset = jdbcTemplate.queryForMap(
                "select id, name, revision, instance_count from dataset where id = 'swebenchlite'");
        assertThat(dataset.get("name")).isEqualTo("SWE-bench Lite");
        assertThat(dataset.get("revision")).isEqualTo("b0dde1093fe417d83b7184254edf8199c1f0dff5");
        assertThat(((Number) dataset.get("instance_count")).intValue()).isEqualTo(300);

        Integer instances = jdbcTemplate.queryForObject(
                "select count(*) from dataset_instance where dataset_id = 'swebenchlite'", Integer.class);
        assertThat(instances).isEqualTo(300);

        String dataJson = jdbcTemplate.queryForObject(
                "select data from dataset_instance where id = 'swebenchlite:astropy__astropy-12907'",
                String.class);
        @SuppressWarnings("unchecked")
        Map<String, Object> data = JSON.readValue(dataJson, Map.class);
        assertThat(data).containsOnlyKeys(DATA_KEYS);
        assertThat(data).doesNotContainKey("patch");
        assertThat(data.get("instance_id")).isEqualTo("astropy__astropy-12907");
        assertThat(data.get("repo")).isEqualTo("astropy/astropy");
        assertThat(data.get("version")).isEqualTo("4.3");
        assertThat(data.get("log_parser")).isEqualTo("parse_log_astropy");
        assertThat(data.get("eval_type")).isEqualTo("pass_and_fail");

        // 管理端只读接口能看到这份数据集与它的 300 条实例
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> datasets = (List<Map<String, Object>>) dataOfOk("/api/admin/datasets");
        assertThat(datasets.stream().map(d -> d.get("id")).toList()).contains("swebenchlite");

        @SuppressWarnings("unchecked")
        Map<String, Object> page = (Map<String, Object>) dataOfOk(
                "/api/admin/datasets/swebenchlite/instances?page=1&size=20");
        assertThat(((Number) page.get("total")).intValue()).isEqualTo(300);
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> items = (List<Map<String, Object>>) page.get("items");
        assertThat(items).hasSize(20);
        assertThat(items).isSortedAccordingTo(
                (a, b) -> String.valueOf(a.get("instance_id")).compareTo(String.valueOf(b.get("instance_id"))));
    }

    // ---------- helpers ----------

    private void runImport(Path python, Path repoRoot, Path arrow, String mysqlCmd)
            throws IOException, InterruptedException {
        ProcessBuilder builder = new ProcessBuilder(
                python.toString(), "scripts/import_swebench_lite.py",
                "--arrow", arrow.toString(), "--mysql", mysqlCmd);
        builder.directory(repoRoot.toFile());
        builder.redirectErrorStream(true);
        Process process = builder.start();
        String output = new String(process.getInputStream().readAllBytes());
        int exit = process.waitFor();
        assertThat(exit).as("导入脚本输出:\n%s", output).isZero();
    }

    private static Path findAgentEnvPython() {
        String configured = System.getenv("AGENTLAB_IMPORT_PYTHON");
        for (String candidate : new String[]{
                configured,
                System.getProperty("user.home") + "/anaconda3/envs/agent_env/bin/python",
                "/opt/conda/envs/agent_env/bin/python"}) {
            if (candidate != null && Files.isExecutable(Path.of(candidate))) {
                return Path.of(candidate);
            }
        }
        return null;
    }

    private static Path findArrow() {
        String revision = "b0dde1093fe417d83b7184254edf8199c1f0dff5";
        for (String candidate : new String[]{
                System.getProperty("user.home")
                        + "/.cache/huggingface/datasets/SWE-bench___swe-bench_lite/default/0.0.0/"
                        + revision + "/swe-bench_lite-test.arrow",
                "/mnt/data/lyd/hf/datasets/SWE-bench___swe-bench_lite/default/0.0.0/"
                        + revision + "/swe-bench_lite-test.arrow"}) {
            Path path = Path.of(candidate);
            // 缓存存在但当前用户真读不到（受限挂载）时按「本机没有可用缓存」跳过：
            // 只看 Files.isReadable 不够，实际 open 才拿得到真实结论
            if (Files.isRegularFile(path) && canOpen(path)) {
                return path;
            }
        }
        return null;
    }

    private static boolean canOpen(Path path) {
        try (var ignored = Files.newInputStream(path)) {
            return true;
        } catch (Exception ex) {
            return false;
        }
    }

    private String mysqlCommand() {
        return "mysql -h127.0.0.1 -P" + mysql.getMappedPort(3306)
                + " -u" + mysql.getUsername() + " -p" + mysql.getPassword()
                + " " + mysql.getDatabaseName();
    }

    private static Path repoRoot() {
        Path dir = Path.of(System.getProperty("user.dir")).toAbsolutePath();
        for (Path candidate = dir; candidate != null; candidate = candidate.getParent()) {
            if (Files.isRegularFile(candidate.resolve("contracts/validate.py"))) {
                return candidate;
            }
        }
        throw new IllegalStateException("找不到仓库根目录");
    }

    private Object dataOfOk(String path) {
        var response = restTemplate.getForEntity(path, Map.class);
        assertThat(response.getStatusCode().value()).isEqualTo(200);
        assertThat(response.getBody()).containsEntry("code", 0);
        return response.getBody().get("data");
    }
}
