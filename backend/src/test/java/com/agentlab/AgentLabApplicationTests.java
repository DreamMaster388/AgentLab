package com.agentlab;

import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;

/**
 * 上下文加载冒烟测试。
 *
 * <p>与 {@link DemoUserIntegrationTest} 保持相同的上下文配置（RANDOM_PORT），
 * 以便两个测试类复用同一个 Spring 上下文与同一个 MySQL 容器。
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Import(TestcontainersConfiguration.class)
class AgentLabApplicationTests {

    @Test
    void contextLoads() {
    }
}
