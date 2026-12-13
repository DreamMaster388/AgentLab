# 0003 config 整份 JSON 透传不校验

- 状态：已接受（2026-12-13）

`agent_config` 表把整份 `config` 存进单个 MySQL `JSON` 列，后端只校验它是 JSON 对象，不逐字段校验。`contracts/schemas/agent-config.schema.json` 里的约束（`tools` 枚举与去重、`window ≥ 1`、`0 < compression_threshold ≤ 1`、`head_chars + tail_chars ≤ threshold`、未知字段拒绝）在后端不生效，写进去什么就存什么，由 worker 侧解析时兜底——worker 对缺失字段回退本地默认值，因此「未设置」是一种合法且有意义的语义。

如果拆成强类型列，字段一旦缺省就必须在库里造一个「未设置」哨兵（NULL 或 0），而 0 与「未设置」在 `window`、`threshold` 这类数值上无法区分；每加一个配置维度还要写一次 Flyway 迁移。JSON 单列则天然保留了「这个键没给」这一状态，新增维度零迁移。

代价是契约里的约束与后端的实际约束不一致，坏配置能入库、要到 worker 执行时才暴露；也失去在库里按字段建索引的能力（目前没有这类查询需求）。因为这是「有一整套 schema 却不执行它」这种看着像漏实现的取舍，且日后想收紧需要清洗存量数据，回退成本不低，故留档。
