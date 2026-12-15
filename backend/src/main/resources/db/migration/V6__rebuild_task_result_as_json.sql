-- 重构轮：结果表改成三列统一形状，所有执行器的结果共用同一张表。
-- 旧表按 complete 请求体的七字段建列（instance_id / model_patch / error / steps / tokens /
-- total_cost / duration_seconds），每接一类实验都要加表、加列、加视图；现在平台只按列查询
-- 任务状态与接收时间，执行器专属字段整体收进 result 这一列。
-- 开发阶段不留旧形状兼容，直接删表重建；旧表若有行则随旧形状一并丢弃。
DROP TABLE IF EXISTS task_result;

CREATE TABLE task_result
(
    task_id      CHAR(36)    NOT NULL COMMENT '任务编号，一任务至多一份结果',
    result       JSON        NOT NULL COMMENT '结果体原文，平台不解释其中的键',
    completed_at DATETIME(3) NOT NULL COMMENT '平台接收结果的时间，由数据库时钟生成',
    PRIMARY KEY (task_id),
    -- 结果不能脱离任务存在；任务被物理删除前必须先处理结果
    CONSTRAINT fk_task_result_task FOREIGN KEY (task_id)
        REFERENCES task (task_id) ON DELETE RESTRICT
) ENGINE = InnoDB
  DEFAULT CHARSET = utf8mb4
  COLLATE = utf8mb4_general_ci COMMENT ='任务执行结果表';
