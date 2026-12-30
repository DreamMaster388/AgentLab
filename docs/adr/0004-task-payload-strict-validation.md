# 0004 任务载荷入库前严格校验

- 状态：已被 ADR 0014 取代（2026-12-30）

创建任务时，`payload` 必须通过 `swebench_generate` 载荷的严格校验：八个字段必填、类型正确、`instance_id` 匹配 `^[A-Za-z0-9_.-]+__[A-Za-z0-9_.-]+-[0-9]+$`，未知字段（含 gold `patch`）直接拒绝；`test_patch` 允许空串，`test_files` 允许空数组。校验通过后原样写入 `task.payload` 的 JSON 列，不做字段裁剪。这与 ADR 0003 对 agent 配置的「整份透传、不校验」刻意相反。

原因是两者的缺省语义不同。agent 配置的字段缺省表示「未设置」，worker 会回退本地默认值，所以透传是正确语义；任务载荷缺字段则任务根本不可执行，而且载荷里的 gold `patch` 是标准答案，静默入库再下发就等于泄漏。任务一旦入库就会被 claim/complete 消费，坏数据只能靠清洗修，所以在管理端入口就拒绝比让 worker 执行期报错便宜。

代价是后端多了一份与 `contracts/schemas/task-envelope.schema.json` 的 `swebench_payload` 并行的规则，契约加字段时后端要同步改，未来 `swebench_judge` 的载荷也要另写校验；严格拒绝未知字段还意味着契约先行、后端后行。撤销成本在于一旦放宽入库，已有坏数据需要清洗，且「配置透传、载荷严格」这个不一致没有本记录很难理解，因此留档。
