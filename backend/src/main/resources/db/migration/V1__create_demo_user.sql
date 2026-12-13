-- 示例用户表
CREATE TABLE IF NOT EXISTS demo_user
(
    id         BIGINT AUTO_INCREMENT PRIMARY KEY COMMENT '主键',
    username   VARCHAR(64)  NOT NULL COMMENT '用户名',
    email      VARCHAR(128) NULL COMMENT '邮箱',
    created_at DATETIME     NOT NULL DEFAULT CURRENT_TIMESTAMP COMMENT '创建时间',
    updated_at DATETIME     NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP COMMENT '更新时间',
    UNIQUE KEY uk_demo_user_username (username)
) ENGINE = InnoDB
  DEFAULT CHARSET = utf8mb4
  COLLATE = utf8mb4_general_ci COMMENT ='示例用户表';
