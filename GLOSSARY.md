# 术语表

本仓库（AgentLab 平台）的术语。每个词只保留一种理解；与 `MyCode` worker 仓库术语重叠时，以本表的协议含义为准。

## 任务（task）

平台向 worker 下发的一条单实例工作项。一个任务对应一个 SWE-bench 实例，粒度为单个 `instance_id`；由 `task_id`（平台生成的 UUID）、`agent_config_id`、`executor`、`payload` 与 `lease_seconds` 组成。

`task_id` 与 `instance_id` 不可互相推导：前者是平台侧的任务编号，后者是数据集里的实例编号，只出现在 `payload` 里。

避免使用：job、作业项、批次（指代单实例时）。

## 任务信封（task envelope）

`POST /api/tasks/claim` 命中任务时返回的 200 响应体，结构由 `schemas/task-envelope.schema.json` 定义。信封是自包含的：worker 拿到即可执行，不需要回查平台。

避免使用：任务体、任务消息（会与消息队列的 message 混淆）。

## 能力（capability）

worker 上报给平台的能力声明，结构由 `schemas/capability.schema.json` 定义，即 claim 请求体本身（`worker_id` + `executors` + 可选 `wait_seconds`）。本轮不包含资源维度（CPU/GPU/磁盘），平台只按 `executors` 匹配派发。

避免使用：worker 画像、能力画像。

## 执行器（executor）

worker 内按任务类型分派的执行单元，取值为 `swebench_generate` 或 `swebench_judge`。一个 worker 进程可同时启用多个执行器，并在 claim 时上报；平台只分配 `executor` 落在该 worker `executors` 里的任务。

本轮只实现 `swebench_generate`；`swebench_judge` 已在枚举与载荷字段中预留。

避免使用：任务类型（指代协议字段 `executor` 的取值时）、工具（会与 Agent 的 Tool 混淆）。

## 载荷（payload）

任务信封里承载实例数据的字段。`swebench_generate` 的载荷是 SWE-bench 实例的最小运行集：`instance_id`、`image`、`problem_statement`、`eval_script`、`test_patch`、`test_files`、`FAIL_TO_PASS`、`PASS_TO_PASS`，八个字段必填。

不含 gold `patch` 字段：那是标准答案，下发即泄漏。`test_files` 必填但允许空数组，因为部分数据集记录没有该字段。

避免使用：参数、实例数据（过泛）。

## 执行结果（task result）

worker 执行完毕后交回平台的单实例结果，结构由 `schemas/task-result.schema.json` 定义，即 complete 请求体本身。**请求体即结果（单层）**，`status` 只有这一处来源。

本轮结果只带核心字段：`instance_id`、`model_patch`、`error`、`steps`、`tokens`、`total_cost`、`duration_seconds`。不回显 `task_id` 与 `agent_config_id`——平台按路径里的 `task_id` 反查，避免双份真相。

避免使用：结果信封、上报体。

## 租约（lease）

平台授予某个 worker 独占执行某任务的时限，单位秒，随任务信封的 `lease_seconds` 下发。worker 执行期间通过心跳续租；租约到期后任务标记 expired，迟到的 heartbeat 与 complete 返回 410。

本轮**到期不自动重投**，是否重新入队由平台决定。

避免使用：超时（会与 worker 本地的 `task_timeout` 混淆）、锁定。

## 心跳（heartbeat）

worker 执行期间调用 `POST /api/tasks/{task_id}/heartbeat` 续租。本轮只续租，不携带进度、不携带结果，也不因取消而中断正在跑的任务。

避免使用：进度上报、保活。

## agent 配置（agent config）

按 `agent_config_id` 由平台维护、供 worker 解析的配置。本轮覆盖工具集（`tools`）、安全开关（`path_guard`、`kernel_sandbox`）与上下文治理（`window`、`compression_threshold`、`truncation`、`summary`、`recall`），其它维度按需扩展。

所有字段可缺省，worker 对缺失字段回退本地默认值；只有 `tools` 为空数组视为错误。

避免使用：智能体参数、模型配置（指代整个 agent 行为时）、消融配置。

## 单层结果（flat result）

complete 请求体不嵌套 `result` 子对象，执行器产出的字段直接提升到请求体顶层。选它的理由：现有 worker 里 `status` 会在请求体与 `result` 内各存一份，是重复真相的来源；合并成一层后只有一处。

避免使用：扁平化、压平（指代本结构时）。

## 本轮范围（this round）

只跑通生成链路的交付范围：claim → 执行 → complete。明确不在本轮：产物文件上传、判分自动入队、租约到期重投、协议版本协商、资源维度匹配。

避免使用：MVP、最小可用版本（过泛）。
