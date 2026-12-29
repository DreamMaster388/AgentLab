-- 实验轮：新增 experiment 表，task 归属实验与重复轮次。
--
-- 旧任务行没有实验归属，而新加的两列不允许为空：开发阶段不为过期持久化内容作兼容，
-- 先清空旧任务（先删结果，外键 RESTRICT 要求如此；判分任务引用生成任务，再先删判分）。
DELETE FROM task_result;
DELETE FROM task WHERE source_task_id IS NOT NULL;
DELETE FROM task;

-- 实验表：一条记录 = 一组「同配置、同数据集、取前 N 条实例、每条重复 R 轮」的任务。
CREATE TABLE IF NOT EXISTS experiment
(
    experiment_id   CHAR(36)     NOT NULL COMMENT '实验编号，平台生成的 UUID',
    name            VARCHAR(128) NOT NULL COMMENT '实验名称，允许重名',
    description     TEXT         NULL COMMENT '实验描述，可缺省',
    agent_config_id CHAR(36)     NOT NULL COMMENT '引用的配置编号，被引用时该配置不可删除',
    dataset_id      VARCHAR(64)  NOT NULL COMMENT '引用的数据集编号',
    instance_count  INT          NOT NULL COMMENT '取数据集内前 N 条实例',
    repetitions     INT          NOT NULL COMMENT '每条实例的重复轮数',
    status          VARCHAR(32)  NOT NULL DEFAULT 'running' COMMENT '实验状态：running / completed',
    -- 微秒精度：列表按创建时间倒序分页，秒级精度不足以给同秒内创建的实验排先后
    created_at      DATETIME(6)  NOT NULL DEFAULT CURRENT_TIMESTAMP(6) COMMENT '创建时间',
    completed_at    DATETIME(6)  NULL COMMENT '完成时间，未完成时为空',
    PRIMARY KEY (experiment_id),
    KEY idx_experiment_created_at (created_at),
    CONSTRAINT fk_experiment_agent_config FOREIGN KEY (agent_config_id)
        REFERENCES agent_config (agent_config_id) ON DELETE RESTRICT,
    CONSTRAINT fk_experiment_dataset FOREIGN KEY (dataset_id)
        REFERENCES dataset (id) ON DELETE RESTRICT,
    CONSTRAINT chk_experiment_status CHECK (status IN ('running', 'completed'))
) ENGINE = InnoDB
  DEFAULT CHARSET = utf8mb4
  COLLATE = utf8mb4_general_ci COMMENT ='实验表';

-- 任务只能由实验展开产生：两列都不允许为空，外键兜底「实验不悬空」。
-- 刻意不加 repetition >= 1 之类的 CHECK，也不加同实验同实例同轮次的唯一约束：
-- 展开只在创建事务里跑一次。
ALTER TABLE task
    ADD COLUMN experiment_id CHAR(36) NOT NULL COMMENT '所属实验编号' AFTER instance_id,
    ADD COLUMN repetition    INT      NOT NULL COMMENT '重复轮次，从 1 开始' AFTER experiment_id,
    ADD CONSTRAINT fk_task_experiment FOREIGN KEY (experiment_id)
        REFERENCES experiment (experiment_id) ON DELETE RESTRICT,
    -- 完成态扫描按实验找仍非终态的任务，走这个索引
    ADD INDEX idx_task_experiment (experiment_id);
