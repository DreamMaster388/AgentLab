-- 任务表：一条记录 = 一个待领取的 SWE-bench 单实例工作项
CREATE TABLE IF NOT EXISTS task
(
    task_id         CHAR(36)     NOT NULL COMMENT '任务编号，平台生成的 UUID',
    agent_config_id CHAR(36)     NOT NULL COMMENT '引用的配置编号，被引用时该配置不可删除',
    executor        VARCHAR(32)  NOT NULL COMMENT '执行器：swebench_generate / swebench_judge',
    payload         JSON         NOT NULL COMMENT '实例载荷，入库前已严格校验',
    status          VARCHAR(32)  NOT NULL DEFAULT 'pending' COMMENT '任务状态',
    -- 毫秒精度：claim 需要按创建时间定序，秒级精度不足以给同秒内创建的任务排先后
    created_at      DATETIME(3)  NOT NULL DEFAULT CURRENT_TIMESTAMP(3) COMMENT '创建时间',
    updated_at      DATETIME(3)  NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3) COMMENT '更新时间',
    PRIMARY KEY (task_id),
    -- claim 的取件路径：按状态与执行器筛选，再按创建时间取最老一条
    KEY idx_task_queue (status, executor, created_at),
    -- 管理端列表：全表按创建时间倒序分页
    KEY idx_task_created_at (created_at),
    -- 物理删除配置会破坏历史任务的可解析性，把这条不变量交给数据库兜底
    CONSTRAINT fk_task_agent_config FOREIGN KEY (agent_config_id)
        REFERENCES agent_config (agent_config_id) ON DELETE RESTRICT,
    CONSTRAINT chk_task_status CHECK (status IN ('pending', 'claimed', 'succeeded', 'failed', 'expired')),
    CONSTRAINT chk_task_executor CHECK (executor IN ('swebench_generate', 'swebench_judge'))
) ENGINE = InnoDB
  DEFAULT CHARSET = utf8mb4
  COLLATE = utf8mb4_general_ci COMMENT ='任务表';
