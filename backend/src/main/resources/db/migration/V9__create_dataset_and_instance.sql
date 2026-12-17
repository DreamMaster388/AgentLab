-- 数据集轮：平台自己持有「有哪些数据集」（dataset）与「每条 SWE-bench 实例」（dataset_instance）。
--
-- 数据集表：一条记录 = 一个可用的数据集（如 swebenchlite）。
-- 数据集实例表：一条记录 = 某数据集中的一条实例；id 是 <dataset_id>:<instance_id> 拼出来的主键，
-- 因此同一数据集内 instance_id 唯一、不同数据集可重名，不需要额外的复合唯一键。
CREATE TABLE IF NOT EXISTS dataset
(
    id             VARCHAR(64)  NOT NULL COMMENT '数据集编号（可读 slug，如 swebenchlite）',
    name           VARCHAR(128) NOT NULL COMMENT '展示名（如 SWE-bench Lite）',
    revision       VARCHAR(128) NOT NULL COMMENT '数据集版本（来源快照标识）',
    instance_count INT          NOT NULL DEFAULT 0 COMMENT '样本数量，由写入方维护',
    PRIMARY KEY (id),
    CONSTRAINT chk_dataset_instance_count CHECK (instance_count >= 0),
    CONSTRAINT chk_dataset_name CHECK (name <> ''),
    CONSTRAINT chk_dataset_revision CHECK (revision <> '')
) ENGINE = InnoDB
  DEFAULT CHARSET = utf8mb4
  COLLATE = utf8mb4_general_ci COMMENT ='数据集表';

CREATE TABLE IF NOT EXISTS dataset_instance
(
    id          VARCHAR(192) NOT NULL COMMENT '实例主键：<dataset_id>:<instance_id>',
    dataset_id  VARCHAR(64)  NOT NULL COMMENT '所属数据集',
    instance_id VARCHAR(128) NOT NULL COMMENT '数据集内的实例编号（如 astropy__astropy-12907）',
    data        JSON         NOT NULL COMMENT '实例原始样本，不含标准答案补丁',
    PRIMARY KEY (id),
    KEY idx_dataset_instance_dataset (dataset_id, instance_id),
    CONSTRAINT fk_dataset_instance_dataset FOREIGN KEY (dataset_id)
        REFERENCES dataset (id) ON DELETE RESTRICT
) ENGINE = InnoDB
  DEFAULT CHARSET = utf8mb4
  COLLATE = utf8mb4_general_ci COMMENT ='数据集实例表';
