# 0009 统一 result 表与按 executor 分派的结果校验器

- 状态：已接受（2026-12-15）；结果校验要求（`instance_id`、接口签名、载荷校验器）已由 ADR 0014 放宽，表结构与分派机制仍有效

complete 的落库形态与校验入口一次改成两条。

**所有执行器的结果共用一张 `task_result` 表，全表只有 `task_id`、`result`、`completed_at` 三列。** `result` 是 MySQL `JSON` 列，存 complete 请求体 `result` 子节点的原文；请求体顶层同时从旧的「九个字段单层」改成 `{worker_id, status, result}`，平台在协议层只要求 `result` 是 JSON 对象，不列举也不解释其中的键。旧表九个强类型列（含 `MEDIUMTEXT` 补丁）与旧的严格协议校验被整体推翻，V6 直接 DROP 后重建同名表，不做兼容。选它是因为「一种实验加一张表、加一批字段」的边际成本落在 schema 上：每新一类实验都要一次迁移、一套 mapper、一套视图，而平台真正需要按列查询的只有任务状态与接收时间；把执行器专属字段整体收进 `result` 之后，新增一类实验只需要加一个结果校验器子类。

**校验按 `task.executor` 分派给子类。** `com.agentlab.validation.ResultValidator` 声明 `String executor()` 与 `void validate(Task task, JsonNode result)`，实现类声明自己负责的 `executor`，Spring 收集成注册表，重复声明启动即失败、某个 `executor` 没有实现按平台缺陷 500。complete 的判定顺序因此重排：公共协议校验 400 → 锁行（快照带出 `executor`）→ 404 / 非 `claimed` 410 / 过期惰性 `expired` 410 / 已完成且同 worker 200 短路（不跑子类）/ 其他 worker 409 → 同事务内调子类，失败 400 且整个事务回滚 → 落终态并插结果行。子类放在归属判定之后，理由与旧 `instance_id` 比对一致：不让非本人请求探出 `payload` 内容。本轮只实现 `swebench_generate`，且只校验 `result.instance_id` 是非空字符串并等于 `task.payload.instance_id`，旧的九字段严格规则与格式正则都不再执行。

代价写清楚：`result` 列读回时会被 MySQL 规范化（键顺序、空白、重复键），平台不承诺字节级原样回显；协议层不再有跨执行器的强类型约束，错形状的结果只能靠对应子类挡，挡不住的就原样入库；「一种实验要不要能按列查询」这个问题被推迟到真需要时再回答，届时加的是列或生成列而不是现在的通用结构。外部协议、落库列与服务判定顺序都变了，worker 客户端与既有测试要同时改，回退成本高且没有本记录会看不懂为什么不按执行器分表，因此留档。

被本记录取代的旧条款：ADR 0001 的「complete 请求体即单层结果」——现在顶层固定为 `{worker_id, status, result}`，`status` 仍是唯一来源，但执行器字段收在 `result` 里；ADR 0008 的「结果表按请求体七字段建列」与「`instance_id` 不符由服务判 409」——现在表只有三列，`instance_id` 归 `swebench_generate` 的结果校验器判 400。0008 其余部分（独立结果表与外键 RESTRICT、`succeeded`/`failed` 保留归属三列并放宽 CHECK、按 `worker_id` 幂等、同名重复提交不比对请求体、锁行事务与死锁重试 3 次耗尽翻译成 503、管理端结果查询 404 语义）继续有效。
