# 0007 过期回收双路径、expired 保留归属、过期优先于归属

- 状态：已接受（2026-12-15）；「`expired` 是终态、不自动重投」已被 ADR 0010 取代（`attempt < 3` 的到期落 `expired` 并立即回到可领取队列，`attempt = 3` 落 `exhausted`），其余条款继续有效

`POST /api/tasks/{task_id}/heartbeat` 与租约到期的语义一次定死四条。

**过期回收有两条路径，同时生效。** 心跳路径上做被动判定：行仍是 `claimed` 但 `lease_expires_at <= NOW(3)` 时，在拒绝的同一条条件 UPDATE 里顺手把该行刷成 `expired`；另有一个每进程一个的补充扫描器，周期硬编码 5 秒（同 `agentlab.claim` 不设配置项的理由），每次执行 `UPDATE task SET status = 'expired' WHERE status = 'claimed' AND lease_expires_at <= NOW(3)`，保留三列归属不写。只做惰性判定会让「已过期」永远停在 `claimed` 状态、管理端与列表看不出真相；只做后台扫描则会把「过期」推迟到下一个周期，形成一段「事实已过期、数据库仍说 claimed」的窗口。两条路径写同一个状态、同一条条件 UPDATE，谁先到都等价，因此不需要分布式锁，多实例重复扫描也是幂等无副作用的。

**`expired` 保留 `worker_id` / `claimed_at` / `lease_expires_at`。** V3 的 `chk_task_claim_ownership` 要求非 `claimed` 状态三列全空，本轮新增迁移放宽为「`expired` 允许三列非空」：`pending` 仍要求全空、`claimed` 仍要求全非空。选保留而不是清空，是因为运维排查过期任务时需要知道「是谁领的、什么时候领的、租约何时到期」——清空后这些信息不可恢复，排查只能翻日志。代价是数据库不再能断言「只有 claimed 的行才有归属」，读到非空归属列时得同时看 `status`；回退到清空策略会丢掉已写入的数据，因此留档。

**判定顺序：过期优先于归属。** 行不存在 404；`status <> 'claimed'` 一律 410（不看 `worker_id`）；仍 `claimed` 但租约已过期一律 410；只有 `claimed`、未过期、`worker_id` 不同才 409。与 MyCode 的 mock 平台（先比 owner 再比状态）相反，选这条是因为 410 的语义是「这个任务已经不属于任何 worker 了，请停止并丢弃结果」——对一个已过期任务回答 409「这是别人的任务」会让一个崩溃后重连的 worker 误以为自己还有机会、继续重试。worker 侧对 409/410/404 都停止续租，因此更直接的收益是语义正确而非行为差异。代价是「不是我领的任务」与「任务已失效」不再按单一维度区分，测试要按状态分别断言。

**`lease_seconds` 仍不落库，续租无上限。** 每次心跳把 `lease_expires_at` 重置为 `NOW(3) + lease_seconds`，`claimed_at` 保持首次领取时刻，`lease_seconds` 始终取当下配置值。这意味着续租之后 `lease_expires_at - claimed_at` 不再等于 `lease_seconds`（V3 与旧 GLOSSARY 里「两列之差可推出租约参数、不存第二份真相」的说法从此只对刚领取的行成立）。选不落库而不是新增 `lease_seconds` 列，是不想让一个「每次心跳都会变」的参数变成需要同步维护的持久化真相；选不重置 `claimed_at` 是为了保留「什么时候被领走」这个不可再生的信息。代价是「某行当前租约多长」只能读配置，不能从行反推，所以 GLOSSARY 与 README 里凡是靠两列之差断言租约时长的描述都要改。不设最长执行时长、不设最大续租次数：租约管的是死活，不是超时，任务级的 `task_timeout` 归 worker。

这四条都影响已对外协议与已落库数据（放宽的 CHECK、410 与 409 的语义边界、被推翻的「两列之差」），回退都要同时改迁移、契约与消费者，因此留档。
