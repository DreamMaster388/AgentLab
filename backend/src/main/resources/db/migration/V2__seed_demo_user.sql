-- 初始化示例数据（幂等，避免与历史数据冲突）
INSERT INTO demo_user (username, email)
SELECT 'admin', 'admin@agentlab.local'
WHERE NOT EXISTS (SELECT 1 FROM demo_user WHERE username = 'admin');

INSERT INTO demo_user (username, email)
SELECT 'guest', 'guest@agentlab.local'
WHERE NOT EXISTS (SELECT 1 FROM demo_user WHERE username = 'guest');
