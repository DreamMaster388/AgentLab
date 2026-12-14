package com.agentlab;

import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.context.annotation.Bean;
import org.testcontainers.containers.MySQLContainer;
import org.testcontainers.utility.DockerImageName;

/**
 * 测试用基础设施：通过 Testcontainers 启动一次性 MySQL。
 *
 * <p>{@link ServiceConnection} 会把容器的连接信息注入数据源，
 * 因此 application.yaml 中的 url/username/password 在测试里会被自动覆盖，
 * 容器生命周期由 spring-boot-testcontainers 负责（上下文启动时建、关闭时销毁）。
 *
 * <p>注意：多个测试类若使用不同的 {@code webEnvironment}，Spring 会创建不同上下文，
 * 从而各自启动一个容器。各测试类应保持相同的上下文配置（统一用 RANDOM_PORT），
 * 以复用同一容器。
 */
@TestConfiguration(proxyBeanMethods = false)
public class TestcontainersConfiguration {

    private static final DockerImageName MYSQL_IMAGE = DockerImageName.parse("mysql:8.0");

    /** 库名与生产一致，保证 Flyway 迁移脚本在同样的 schema 下被验证。 */
    @Bean
    @ServiceConnection(name = "mysql")
    MySQLContainer<?> mysqlContainer() {
        return new MySQLContainer<>(MYSQL_IMAGE)
                .withDatabaseName("agentlab")
                .withUsername("agentlab")
                .withPassword("agentlab")
                // 数据目录放内存盘：磁盘小文件 fsync 慢时（每次 40-100ms），
                // MySQL 初始化数据目录会从秒级劣化到分钟级；测试容器重启即丢数据无妨
                .withTmpFs(java.util.Map.of("/var/lib/mysql", "rw"))
                // 首次启动需初始化数据目录，慢盘/冷镜像下可能超过默认 120s
                .withStartupTimeoutSeconds(240)
                .withConnectTimeoutSeconds(30)
                .withCommand(
                        "--character-set-server=utf8mb4",
                        "--collation-server=utf8mb4_general_ci",
                        "--default-time-zone=+08:00",
                        // 测试容器不需要崩溃恢复能力：关掉日志刷盘、双写缓冲与 binlog
                        "--innodb-flush-log-at-trx-commit=0",
                        "--innodb-doublewrite=0",
                        "--skip-log-bin"
                );
    }
}
