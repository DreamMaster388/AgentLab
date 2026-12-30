package com.agentlab;

import org.springframework.jdbc.core.JdbcTemplate;

import java.util.UUID;

/**
 * 测试夹具：{@code agent_config} 行的唯一造行入口（列清单只在这里出现）。
 *
 * <p>默认造一份空配置（{@code {"{}"} 形状的 {@code config}），名称带随机后缀，
 * 因此多次调用互不冲突。
 */
final class TestConfigs {

    private TestConfigs() {
    }

    /** 新建一份空配置，返回配置编号。 */
    static String create(JdbcTemplate jdbcTemplate) {
        return create(jdbcTemplate, "测试配置");
    }

    /** 新建一份名称以 {@code namePrefix-} 开头的空配置，返回配置编号。 */
    static String create(JdbcTemplate jdbcTemplate, String namePrefix) {
        String configId = UUID.randomUUID().toString();
        jdbcTemplate.update(
                "insert into agent_config (agent_config_id, name, description, config) values (?, ?, null, '{}')",
                configId, namePrefix + "-" + configId.substring(0, 8));
        return configId;
    }

    /** 幂等写入一条固定编号的配置（已存在则跳过）。 */
    static void createIfAbsent(JdbcTemplate jdbcTemplate, String configId, String name) {
        jdbcTemplate.update(
                "insert ignore into agent_config (agent_config_id, name, description, config) "
                        + "values (?, ?, null, '{}')", configId, name);
    }
}
