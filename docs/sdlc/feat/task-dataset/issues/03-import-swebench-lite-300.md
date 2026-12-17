# 03: SWE-bench Lite 300 例幂等导入

**要构建什么：** 一条命令把 SWE-bench Lite 的全部 300 条实例导入数据集两张表：数据集为 `swebenchlite` / `SWE-bench Lite` / 数据版本 `b0dde1093fe417d83b7184254edf8199c1f0dff5` / 样本数量 300，每条实例主键为 `swebenchlite:<instance_id>`，原始样本 JSON 恒为 16 字段（标准答案补丁在导入前就剔除）。脚本可重复执行，结果一致。

**阻塞于：** 01: 数据集与数据集实例落库及只读查询

**状态：** ready-for-agent

- [ ] 导入脚本从本机 Hugging Face 缓存快照读取 SWE-bench Lite 的 test split，不联网下载
- [ ] 导入前剔除标准答案补丁，只写 16 字段原始样本；字段形状与两份载荷校验器的白名单一致
- [ ] 写入数据集行（`swebenchlite`、`SWE-bench Lite`、`b0dde1093fe417d83b7184254edf8199c1f0dff5`、300）与 300 条实例行（主键 `swebenchlite:<instance_id>`）
- [ ] 重复执行两遍后结果仍是 1 条数据集行、300 条实例行、样本数量 300，无重复无残缺
- [ ] 导入脚本在开发环境可直接运行（不需要额外安装依赖），写库通过本机已装数据库客户端完成
- [ ] 导入后管理端数据集列表与实例分页接口能看到这份数据集的四字段与 300 条实例
