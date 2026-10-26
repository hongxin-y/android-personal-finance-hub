# 本地数据模型

所有表都带 `created_at`、`updated_at`、`schema_version` 或等效审计字段。时间使用 UTC Instant，展示按用户时区；金额使用 decimal string 和 currency，不使用二进制浮点。

## 核心表

| 表 | 关键字段 | 约束和说明 |
|---|---|---|
| `providers` | `provider_id`, `key`, `capabilities_json`, `adapter_version` | 能力声明版本化；不把“已实现”当作能力 |
| `provider_authorizations` | `authorization_id`, `provider_id`, `account_id`, `method`, `scopes`, `issued_at`, `expires_at`, `revoked_at`, `external_subject_masked`, `evidence_id` | 记录官方授权/撤销和范围；不保存网银密码；短期 token 只存安全存储引用 |
| `accounts` | `account_id`, `provider_id`, `asset_type`, `currency`, `masked_ref`, `status` | 账户与平台分离；敏感标识只留脱敏值 |
| `source_documents` | `document_id`, `provider_id`, `account_id`, `sha256`, `format`, `uri`, `original_range`, `imported_at`, `quality`, `parser_version` | 文件级幂等；保存原始证据位置和哈希 |
| `raw_records` | `raw_id`, `document_id`, `row_index`, `native_record_id`, `schema_version`, `raw_payload_json` | 原始行不可变；保留未知字段和原始文本 |
| `normalized_events` | `event_id`, `provider_id`, `account_id`, `native_id`, `event_type`, `direction`, `amount_decimal`, `currency`, `occurred_at`, `posted_at`, `status`, `quality`, `raw_id` | 一个原生 ID 可能对应多条子事件；禁止只按 ID 全局唯一 |
| `event_versions` | `event_id`, `version`, `supersedes_version`, `change_type`, `raw_id`, `changed_at` | 退款、撤销、交易更正不硬删除 |
| `event_links` | `source_event_id`, `target_event_id`, `relation`, `score`, `confirmed_by` | 支付↔银行扣款、银行卡↔钱包充值、退款↔原消费 |
| `journals` | `journal_id`, `effective_at`, `source_run_id`, `posting_status` | 复式账务批次 |
| `postings` | `posting_id`, `journal_id`, `ledger_account_id`, `commodity`, `quantity_decimal`, `amount_decimal`, `currency` | 借贷平衡；内部转账不计消费 |
| `position_snapshots` | `account_id`, `instrument_id`, `quantity`, `cost_basis`, `market_value`, `currency`, `asof_at`, `source_id` | 官方持仓快照，不从价格反推交易 |
| `account_snapshots` | `account_id`, `asof_at`, `cash_balance`, `total_equity`, `debt`, `currency`, `source_id` | 余额/净资产基线 |
| `instruments` | `instrument_id`, `provider_contract_id`, `symbol`, `isin`, `exchange`, `asset_class`, `currency` | 证券/基金/现金标的主数据 |
| `prices`/`fx_rates` | `instrument_or_pair`, `price_or_rate`, `asof_at`, `source`, `quality` | 估值数据与交易证据分开 |
| `sync_runs` | `run_id`, `provider_id`, `account_id`, `mode`, `requested_range`, `status`, `started_at`, `ended_at`, `last_error`, `checkpoint_json` | 一次同步全过程审计 |
| `coverage_intervals` | `account_id`, `data_kind`, `start_at`, `end_at`, `quality`, `evidence_id`, `verified_at`, `gap_reason` | 已覆盖与未覆盖的区间集合，不用单 cursor |
| `reconciliation_checks` | `check_id`, `run_id`, `rule`, `expected`, `actual`, `delta`, `severity`, `status` | 记录检查本身和结果 |
| `exceptions` | `exception_id`, `account_id`, `rule`, `severity`, `event_ids`, `resolution` | 待人工复核事项 |
| `category_rules`/`overrides` | `pattern`, `category`, `priority`, `operator`, `source` | 规则可解释，用户覆盖优先 |

## 幂等键

1. 有稳定原生 ID：`provider_id + account_id + native_id + event_subtype + version`；同一订单的多笔成交必须保留。
2. 无原生 ID：生成候选指纹 `provider + account + event_type + amount + currency + occurred_at + counterparty + reference`，只作为匹配候选；相同金额同一分钟不得自动合并。
3. 文件：`sha256` 识别同一原始文件；重叠日期文件允许重复进入 Raw，但规范化事件只保留一个逻辑事件并保留多个证据链接。

## 复式分录示例

微信消费 100 元且从绑定银行卡扣款：微信事件和银行事件通过 `event_links` 关联，最终只生成：

```text
Dr Expense:Food          100 CNY
Cr Asset:Bank            100 CNY
```

银行卡充值微信零钱 200 元：

```text
Dr Asset:WeChatWallet    200 CNY
Cr Asset:Bank            200 CNY
```

股票买入是现金转证券，手续费单列；价格变化是估值事件，不是消费。信用卡消费先形成负债，还款只清偿负债，不再次计为消费。

## 质量与显示

- `AUTHORITATIVE_RECONCILED`：官方原始文件/API、覆盖区间闭合、分页/总额/余额或持仓检查通过。
- `AUTHORITATIVE_UNRECONCILED`：官方数据已取得，但仍有差额/未知状态/未完成跨平台匹配。
- `SNAPSHOT_ONLY`：只有当前余额/持仓或人工快照。
- `ESTIMATED`：通知、截图 OCR、手工估算。
- `NEEDS_AUTH`/`UNAVAILABLE`：还没有足够证据。

报表必须携带质量和 as-of 时间。缺少覆盖区间时显示“数据不完整”，不显示“完整同步”。

## v0.2 实际实现的 Room 表结构（版本 2）

研究阶段设计的表并非全部落地。v0.2 APK 实际创建的表如下（见 `app/schemas/com.relos.personalfinance.data.FinanceDatabase/2.json`）；v0.3 新增见后节。

| 表 | 说明 |
|---|---|
| `providers` / `accounts` | 平台与账户；PoC 每个平台只有一个默认导入账户 `default-<provider>` |
| `source_documents` | 源文档；v2 起唯一键为 `(providerId, accountId, sha256)`，旧 `documentId` 保持不变 |
| `raw_records` | 表头之后**所有**非空原始行，含重复/无效/页脚行；新增 `parseStatus` 和 `parserVersion`，旧逻辑行和新物理行分别保存 |
| `normalized_events` | 规范化候选事件；v2 新增 `documentId`、`sourceRowNumber`、`importAttemptId` |
| `import_attempts` | v2 新增：导入审计（状态、计数、编码/分隔符、失败原因、SHA-256、原始文件路径、警告） |
| `sync_runs` | 每次确认导入写一条 RUNNING → COMPLETED 记录 |
| `coverage_intervals` / `provider_authorizations` | 预留，尚未写入业务数据 |

未实现（仍在设计中）：`event_versions`、`event_links`、`journals`、`postings`、`position_snapshots`、
`account_snapshots`、`instruments`、`prices`/`fx_rates`、`reconciliation_checks`、`exceptions`、`category_rules`。

### 幂等键（v0.2 实际规则）

1. 有原生订单号：`N2|provider|account|nativeId|type|direction|规范化金额|币种|时间|状态`。
   同一订单号的不同金额/状态/时间会得到不同指纹，作为独立 `NEEDS_REVIEW` 候选保留。
2. 无原生订单号：`R2|provider|account|sha256|物理行号`。旧 `R` 指纹不改写，通过同文档语义多重集兼容；新旧原始行按 `(documentId, rowIndex, parserVersion)` 隔离。
3. 文件：`(providerId, accountId, sha256)` 唯一，同一文件在同一平台账户只落一份源文档。

## v0.3 展示元数据与用户分类（Room v3）

- `normalized_events` 增加 `merchant/product/note/paymentMethod/transactionType/sourceCategory`，以及 `suggestedCategory/categoryOrigin/metadataVersion`。金额和身份键不变。
- `event_categories(eventId, categoryId, updatedAtEpochMs)` 独立保存用户覆盖；生效分类为 `COALESCE(用户覆盖, 建议分类)`。清除覆盖恢复建议，不是删除交易。
- `EventWithProvenance` 投影增加元数据、生效分类及来源。筛选/计数先在数据库执行，再应用显示上限。
- `MIGRATION_2_3` 加列/表且保留 v2 schema；旧文件的展示信息由校验哈希后的本机补齐流程写入，不能修改身份、金额或原始来源。
- schema 见 `app/schemas/com.relos.personalfinance.data.FinanceDatabase/3.json`；规则与 UI 说明见 [transaction_ui_v03.md](transaction_ui_v03.md)。
