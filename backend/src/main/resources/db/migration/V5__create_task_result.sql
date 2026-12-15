-- 完成轮：执行结果单独落 task_result 表，主键 task_id 兼外键关联 task。
-- 不存 status（成功/失败由 task.status 承载），不存 worker_id（归属只留在 task 行）。
CREATE TABLE IF NOT EXISTS task_result
(
    task_id          CHAR(36)        NOT NULL COMMENT '任务编号，一任务至多一份结果',
    instance_id      MEDIUMTEXT      NOT NULL COMMENT 'SWE-bench 实例编号，提交时与载荷校验一致，不设应用层长度上限',
    model_patch      MEDIUMTEXT      NOT NULL COMMENT '模型生成的补丁（unified diff），允许空串，不设应用层长度上限',
    error            MEDIUMTEXT      NULL COMMENT '执行错误信息；status=ok 时为 NULL，不存空串',
    steps            INT             NOT NULL COMMENT '执行步数',
    tokens           BIGINT          NOT NULL COMMENT 'Token 消耗总量',
    total_cost       DECIMAL(12, 4)  NOT NULL COMMENT '模型调用成本（元）',
    duration_seconds DOUBLE          NOT NULL COMMENT '执行耗时（秒）',
    completed_at     DATETIME(3)     NOT NULL COMMENT '平台接收结果的时间，由数据库时钟生成',
    PRIMARY KEY (task_id),
    -- 结果不能脱离任务存在；任务被物理删除前必须先处理结果
    CONSTRAINT fk_task_result_task FOREIGN KEY (task_id)
        REFERENCES task (task_id) ON DELETE RESTRICT
) ENGINE = InnoDB
  DEFAULT CHARSET = utf8mb4
  COLLATE = utf8mb4_general_ci COMMENT ='任务执行结果表';

-- 完成轮：succeeded / failed 也保留归属三列——幂等与 409 判定只读 task 行。
-- V4 要求非 claimed/expired 的状态三列全空；放宽为四个状态都要求三列非空，pending 仍全空。
ALTER TABLE task
    DROP CONSTRAINT chk_task_claim_ownership;

ALTER TABLE task
    ADD CONSTRAINT chk_task_claim_ownership CHECK (
        (status IN ('claimed', 'expired', 'succeeded', 'failed')
            AND worker_id IS NOT NULL AND claimed_at IS NOT NULL AND lease_expires_at IS NOT NULL)
            OR
        (status = 'pending'
            AND worker_id IS NULL AND claimed_at IS NULL AND lease_expires_at IS NULL)
    );
