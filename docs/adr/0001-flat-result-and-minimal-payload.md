# 0001 单层结果与最小载荷

- 状态：已接受（2026-12-13）；complete 请求体的「单层结果」部分已被 ADR 0009 取代（顶层现为 `{worker_id, status, result}`），载荷部分继续有效

worker 交回结果时，complete 请求体**就是结果本身**：执行器产出的字段直接提升到请求体顶层，不再包一层 `result` 子对象。`status` 因此只剩一处来源。契约里同时把任务载荷收窄到 SWE-bench 实例的最小运行集（`instance_id`、`image`、`problem_statement`、`eval_script`、`test_patch`、`test_files`、`FAIL_TO_PASS`、`PASS_TO_PASS`），不下发 gold `patch`。

原结构是 `{worker_id, status, result: {...}}`，而 worker 的 `container_runner` 在 `result` 内部也产出一个 `status`，同一事实存两份，任何一侧漂移都会产生静默不一致；上线后再改结构意味着平台与所有在跑的 worker 同时升级，成本只会更高。载荷侧的问题是完整记录里含 `patch`，即标准答案，下发即把评测变成开卷。反过来，单层结构让平台少一层解包、结果字段与数据库列一一对应，最小载荷则让 `image` 这类无法从 `instance_id` 推导的字段显式可见——worker 确实不构建容器，只 `docker run` 记录里给的那个镜像名。

代价是 complete 的 JSON 不再是「元数据 + 数据」的通用形状，未来若要下发判分管线特有的附加字段，得直接扩顶层结构；这与「一层就够」的收益相比是可接受的。撤销成本高（协议已对外、worker 客户端要改）、没有本记录会看不懂为什么不用嵌套，因此留档。
