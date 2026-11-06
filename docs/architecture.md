# 推荐架构（研究阶段）

## 设计原则

1. 适配器只取得数据并产出证据，不直接改消费统计。
2. 原始文件和原始行不可变；更正、退款、撤销以新事件表达。
3. 金额、数量、汇率和价格使用 `BigDecimal` 语义（数据库保存 decimal string 或固定精度整数），禁止 `Double` 参与账务计算。
4. 每个平台单独报告能力和质量；不要用一个全局同步游标掩盖部分成功。
5. 任何需要用户认证的流程都进入可恢复的 `NeedsUserAction`，不把按钮点击时间当作数据时点。

## 分层

```text
Compose UI / ViewModel
        │
SyncCenter + UserActionQueue + WorkManager
        │
SourceAdapter (IBKR / Statement / Bank / Guosen / Quote)
        │
SourceDocument → RawRecord → NormalizedEvent
        │                         │
        └──────────────→ Reconciliation → Journal/Posting
                                      │
                          Balances / Positions / P&L / Reports
```

### `SourceAdapter`

```kotlin
enum class SyncMode { BACKGROUND_API, FOREGROUND_API, FILE_IMPORT, ASSISTED_EXPORT, SNAPSHOT_ONLY }
enum class Quality { AUTHORITATIVE_RECONCILED, AUTHORITATIVE_UNRECONCILED, SNAPSHOT_ONLY, ESTIMATED }

data class ProviderCapabilities(
    val dataKinds: Set<DataKind>,
    val modes: Set<SyncMode>,
    val supportsDateRanges: Boolean,
    val supportsStableTransactionId: Boolean,
    val supportsCompletenessProof: Boolean,
    val maxHistoryDays: Int? = null,
)

sealed interface SyncOutcome {
    data class Completed(val runId: String, val verifiedUntil: Instant?) : SyncOutcome
    data class NeedsUserAction(val actionId: String, val kind: UserActionKind) : SyncOutcome
    data class Partial(val runId: String, val reason: String) : SyncOutcome
    data class Failed(val code: String, val retryable: Boolean) : SyncOutcome
}

interface SourceAdapter {
    val providerKey: String
    val capabilities: ProviderCapabilities
    suspend fun sync(accountId: String, range: ClosedRange<Instant>): SyncOutcome
}
```

实际工程还需加入 `runId`、取消信号、checkpoint、解析器版本、错误详情和 `resume(actionResult)`。Adapter 不得直接调用 UI 或最终报表 DAO。

## 模块职责

| 模块 | 责任 | 不负责 |
|---|---|---|
| `core/sync` | 队列、互斥、重试、checkpoint、用户动作 | 业务分类、资产收益计算 |
| `core/importer` | 编码/表头探测、ZIP/Excel/PDF 输入、格式警告 | 交易去重和复式分录 |
| `core/ledger` | 事件规范化、内部转账、退款、分录平衡 | 获取网络数据 |
| `core/reconcile` | 覆盖区间、余额/持仓/跨平台匹配 | 猜测缺失交易 |
| `core/security` | Keystore vault、备份加密、日志脱敏 | 保存明文密码 |
| `adapter/ibkr-flex` | 两步 HTTPS、轮询、XML/CSV section 解析 | 交易下单、CPGW 登录 |
| `adapter/statement` | 微信/支付宝/银行文件适配 | 自动申请账单 |
| `adapter/guosen` | 初期只支持文件导入/快照 | 逆向私有协议、Hook |
| `adapter/cmb` | 招商银行官方授权（待验证）+ 官方明细文件导入 | 密码登录、私有协议、把 AppSecret/私钥塞进 APK |
| `feature/sync-center` | 截止时间、质量标签、待操作引导 | 修改数据源事实 |

## 同步 UX

首页显示每个账户：

```text
IBKR       ✓ 官方报表覆盖 2026-01-01..2026-10-25，已核对
微信支付   ! 需要导出 2026-10 账单       [开始导出]
支付宝     ! 文件已导入，退款待核对       [去核对]
国信       ? 尚无已验证 API/导出         [查看 PoC]
```

用户点击“立即同步全部”后，API 账户立即运行；需要人工的账户产生操作清单。每项操作要显示输入、完成条件、失败和继续方式，操作完成后从 checkpoint 继续，不从头重算全部历史。

## Android 运行策略

- `PeriodicWorkRequest` 只调度 IBKR 等后台 API，设置网络约束和指数退避。
- 用户点击同步使用 `OneTimeWorkRequest` 或生命周期内协程，允许前台展示进度。
- 文件导入使用 `ACTION_OPEN_DOCUMENT`/分享接收 `content://` URI，复制到 App 私有原始目录并计算 SHA-256。
- 招商银行若提供官方 OAuth/SDK/深链：由 App 发起官方授权界面，接收授权回调；不在自有 UI 中采集网银密码。若产品要求服务端 AppSecret/私钥，明确降级为文件导入。
- 不申请 `MANAGE_EXTERNAL_STORAGE`；不读取其他 App 私有目录。
- v0.16.5 已提供设备端 IMAP/SMTP 邮箱附件导入：应用专用密码由 Android Keystore 加密保存，Room 只存连接元数据和同步审计；WorkManager 只做尽力同步。Gmail/Outlook OAuth 仍作为后续方案，不把 OAuth 客户端密钥或网页登录密码写进 APK。

## 安全

- Keystore 保护 Token vault 的数据密钥；数据库密钥和备份密钥分开。
- 日志只写 provider、runId、错误码和脱敏账户尾号；不写完整 URL/query token、原始账单和身份证号。
- 银行 API 的 `AppSecret`、RSA/国密私钥不硬编码在 APK；即使使用 Keystore，也不能替代银行对“服务端持钥/合作方资质”的要求。只有银行明确支持移动端公钥/设备绑定时，才启用直连授权。
- 文件导入先落盘、校验、解析、校验通过后再在 Room 事务中写 Raw/Normalized；解析失败保留文件和错误，不写最终分录。
- 卸载/换机恢复依赖用户主动导出的加密备份；不依赖云端数据库。

## v0.2 已落地的离线导入实现边界

```text
Compose UI (导入/交易明细/导入历史)
        │  MainViewModel (lifecycle-aware Flow)
        ▼
SafStatementReader ──► StatementInput(fileName, bytes, mime)   ← 可测试接缝，不依赖 SAF
        ▼
ImportRepository.prepare()  ── 原始字节落盘 + 解析 + import_attempts(PREPARED) + 预览（不写账本）
ImportRepository.confirm()  ── 校验 SHA-256/大小上限 → 单事务写 source_documents/raw_records/normalized_events
ImportRepository.cancel()   ── 审计置 CANCELLED，不写事件
        ▼
Room v2 (FinanceDatabase + MIGRATION_1_2, schema 已导出)
```

- `StatementParser` + `DelimitedScanner` + `XlsxTableReader` 只做「原始行 → 候选事件」，不接触数据库；
- `EventIdentity` 是身份/指纹的唯一定义处，解析器与仓库共用，避免两边规则漂移；
- Debug 构建另有 `DemoRepository`：独立 `demo_finance_hub.db` 与独立目录，素材来自 `assets/demo/`；
- 仍未实现的层：`event_versions`、`event_links`、复式分录、对账与跨平台匹配（见 `docs/data_model.md`）。

## v0.3 当前交易界面与分类扩展

在 v0.2 导入流程上增加展示元数据与分类，仍以本地文件为输入，不接账户 API：

```text
StatementParser → 商户/商品/支付方式/备注 + 本地分类建议
ImportRepository.confirm → Room v3 normalized_events
手机已存原件 → SHA-256/交易匹配 → TransactionRepository 补齐旧记录展示信息
用户点分类 → event_categories 覆盖 → DAO JOIN 生效分类
DAO 全库筛选/搜索/匹配计数 → ViewModel 模式快照 → Compose 账单/详情/分类弹窗
```

旧字段、N2/R2 身份、源文档及原始行均保留；用户标签独立于原账单，不能改变收支或解除复核。
API 将来可进入同一数据模型，但尚无相关账户连接实现。验收与预览见 [verification_v03.md](verification_v03.md)。
