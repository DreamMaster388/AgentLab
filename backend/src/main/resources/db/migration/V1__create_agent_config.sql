-- agent 配置表：一条记录 = 一份下发给 worker 的 agent 配置
CREATE TABLE IF NOT EXISTS agent_config
(
    agent_config_id CHAR(36)     NOT NULL COMMENT '配置编号，平台生成的 UUID',
    name            VARCHAR(128) NOT NULL COMMENT '可读名称，仅展示用，不唯一',
    description     VARCHAR(512) NULL COMMENT '可读描述，可缺省',
    config          JSON         NOT NULL COMMENT '配置内容，整份透传',
    -- 毫秒精度：秒级精度无法为同一秒内创建的配置定序
    created_at      DATETIME(3)  NOT NULL DEFAULT CURRENT_TIMESTAMP(3) COMMENT '创建时间',
    updated_at      DATETIME(3)  NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3) COMMENT '更新时间',
    PRIMARY KEY (agent_config_id)
) ENGINE = InnoDB
  DEFAULT CHARSET = utf8mb4
  COLLATE = utf8mb4_general_ci COMMENT ='agent 配置表';
