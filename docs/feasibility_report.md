# Android Personal Finance Hub 技术可行性报告

**研究日期：2026-10-26（Asia/Shanghai）**  
**范围：纯 Android 运行、本地存储、无 PC/NAS/自建服务器；先研究和 PoC，暂不开发完整 App。**

**本轮边界：没有使用真实 IBKR/微信/支付宝/国信/银行账户，也没有连接真机；因此所有需要账户、当前 App 版本或合作方准入的结论都保留为 `NEEDS_DEVICE_TEST` 或 `UNKNOWN`。**

## 结论先行

项目可以落地，但目标需要按数据源拆分。推荐把 MVP 定义为：**IBKR Flex 自动报告同步 + 微信/支付宝官方账单文件导入 + 招商银行优先做官方 Open API/授权 PoC、失败则回退官方明细文件 + 本地复式账务与覆盖区间审计**。不能把所有平台包装成“一键全自动”。

- `VERIFIED / CAPABLE`：IBKR Flex 的手机 HTTPS 拉取链路。官方文档规定先调用 `SendRequest`，再用返回的 `ReferenceCode` 调 `GetStatement`；`SendRequest` 限速为 1 请求/秒、每分钟最多 10 次，Token 有效期可配置为 6 小时至 1 年。
- `VERIFIED / ASSISTED_ONLY`：微信个人账单下载入口、支付宝官方账单查看路径以及 Android 的 SAF 文件导入能力；支付宝当前版本的导出入口和文件形态仍需真机复核。账单申请、身份验证、邮件附件和解压密码仍需用户完成。
- `UNSUPPORTED`：把 IBKR Client Portal Gateway、iQuant/QMT/桌面量化客户端作为手机后台依赖。IBKR 明确不支持自动化 Gateway 登录，并要求每日重新认证；国信 iQuant 的官方资料描述为 Python 策略交易平台/本地运行平台，没有 Android 账户数据接口证明。
- `UNKNOWN / NEEDS_DEVICE_TEST`：国信金太阳是否能在当前版本导出完整历史成交/交割/资金流水；具体银行的历史保留期、PDF/Excel 字段；银联开放银行个人账户 API 是否对本项目这种单用户 APK 直接开放。

任何“完整历史”都必须绑定一个可审计证据：文件哈希、原始区间、分页/记录总数（若提供）、余额或持仓校验结果。没有证据时使用 `AUTHORITATIVE_UNRECONCILED`、`SNAPSHOT_ONLY` 或 `NEEDS_AUTH`，不显示“已完整同步”。

## 1. 纯 Android 约束的验证

### 1.1 网络、文件和后台任务

Android 官方 SAF 支持 `ACTION_OPEN_DOCUMENT`、`ACTION_OPEN_DOCUMENT_TREE` 和持久化 URI 权限；应用可以在用户选定的文件或目录上读取，不需要申请全盘存储权限。这个能力适合账单导入、分享菜单和本地备份。

WorkManager 的 `PeriodicWorkRequest` 最小周期为 15 分钟，并且会受到 Doze、电量和约束条件影响；它是尽力调度，不是准点任务。因此后台只运行已经证明不需要前台交互的 API 适配器，微信/支付宝/银行导出则生成 `NEEDS_USER_ACTION`。

通知监听、无障碍和短信均不是权威交易接口。通知监听需要用户在系统设置中批准；无障碍读取受页面可见性、`FLAG_SECURE`、ROM 后台限制和支付 App 变化影响。Google Play 对 SMS 权限有严格的默认短信/电话/助手限制；即便是侧载，也不能把短信作为完整账单的证据。

### 1.2 本地安全边界

源文件、原始行和数据库均留在 App 私有目录；Token、邮箱 OAuth 刷新令牌等用 Android Keystore 包装。日志禁止出现完整 Token、账单原文和身份证/银行卡字段。导出备份必须由用户主动创建，使用版本化加密包；卸载后的恢复依赖用户自己保存备份。

## 2. 平台结论

### IBKR Flex：首个自动同步 PoC

**结论：`CAPABLE`，但“最新官方报表”不等于实时流或无限历史。**

官方链路是：用户在 Client Portal 配置 Activity/Trade Confirmation Flex Query 和账户范围，生成 Token；手机调用：

```text
GET https://ndcdyn.interactivebrokers.com/AccountManagement/FlexWebService/SendRequest?t={token}&q={queryId}&v=3
GET https://ndcdyn.interactivebrokers.com/AccountManagement/FlexWebService/GetStatement?t={token}&q={referenceCode}&v=3
```

报表可以是 XML 或 CSV，取决于 Query 模板。模板应至少覆盖 Trades、OpenPositions、CashTransactions、Deposits/Withdrawals、Dividends、Interest、Fees、CorporateActions、NAV/Equity Summary 和转换汇率；真正字段以当前账户导出的 schema 为准。一个订单可能有多条成交，一条原始 ID 不能粗暴地当作一笔交易。

增量采用滚动重拉而不是“最后一笔之后开始”：默认重拉近 30–90 天，按成交结算、退款和公司行动时延调节；每月重拉上一个完整月；每季度回放现金和持仓。首次回补按月或季度分段，逐段保存覆盖区间。

安全和限制：Token 有效期可为 6 小时至 1 年；`SendRequest` 为 1 req/s、10 req/min；报表生成期间会返回稍后重试类错误。Token 只存 Keystore 包装后的密文。不要使用 Client Portal Gateway，因为 IBKR 文档明确不支持自动登录且要求每日浏览器重新认证；它还依赖本地 Gateway 进程，违反 Android-only。

源码参考：`clifton/ib-flex` 是 MIT 许可的 Rust 强类型解析器，覆盖大量 Flex sections、使用 `rust_decimal`，可用于 schema 和测试 fixture 对照；`robcohen/ibflex2` 是 MIT 许可 Python 解析器/客户端，使用 `defusedxml`，含退避和错误码处理，但不应作为 APK 运行依赖。MVP 建议 Kotlin `XmlPullParser` + 十进制字符串，保留原始 XML。

### 微信支付个人账单：权威文件、人工申请

**结论：`ASSISTED_ONLY`。**

财付通隐私政策明确说明，用户可在“我-服务-钱包-账单-常见问题-下载账单”下载交易记录。这证明了个人账单的官方获取路径，但没有证明存在供普通个人应用调用的长期、可分页、可增量 API。微信商户交易/资金账单 API 的主体是商户号，不能拿来代替个人用户接口。

MVP 流程：用户在微信发起“用于个人对账”的导出，完成身份/支付验证；账单通过邮箱或下载获得；用户在手机上解压（密码由微信消息/页面给出）并通过 SAF 或分享菜单导入。解析器保存 ZIP/CSV/XLSX 的 SHA-256、原始字节、编码和表头偏移。每月或每季度申请一个重叠时间窗，按平台交易号/商户单号去重，退款和关闭状态通过事件版本更新。

需要真机验证的项：当前版本的最大导出区间、文件格式和表头、早期年份字段、是否包含转账/红包/零钱通等类别、邮件到达时延、ZIP 密码传递方式。直到这些项在真实账号上记录完毕，只能说“对已导出区间权威”，不能说“微信历史完整”。

通知监听或无障碍只能生成 `ESTIMATED`/`NEEDS_REVIEW` 草稿。相同金额、同商户、相隔几十秒的两笔支付必须都保留。

### 支付宝消费、基金和余额宝

**消费账单：`ASSISTED_ONLY`；基金/余额宝自动 API：`NO_RELIABLE_PATH`。**

支付宝官方帮助支持在 App 内查询账单；支付宝开放平台公开的接入流程是创建自用型/第三方应用并按产品开通权限，公开资料的主体是商家、服务商和应用，不是任意个人读取自己的完整历史。商家账单下载接口不能被当成个人账单 API。

稳定实现是：用户在账单中申请“个人对账/交易流水”文件，完成支付认证，接收邮件 ZIP/CSV，手机本地解压并导入。解析器要兼容 UTF-8/GB18030/GBK、说明行、表头变化、交易订单号、商家订单号、收/支、状态、部分/全额退款和“不计收支”。重复导入使用订单号优先、复合指纹候选匹配，不用时间+金额单独合并。

基金和余额宝必须分开建模：持仓快照、申购、赎回、分红、净值和费用分别记录。不能从一个日终总额反推出完整历史，也不能把支付宝支付账单里的理财划转当消费。是否能导出带份额、净值和交易 ID 的官方文件需在真实账户中核验。

### 国信金太阳与 iQuant

**结论：直连个人 API 为 `NO_RELIABLE_PATH`；官方导出为 `NEEDS_DEVICE_TEST`；iQuant/QMT 作为 Android 方案 `UNSUPPORTED`。**

国信公开资料描述金太阳手机 App 提供行情、交易和账户资产查询；隐私政策还提到持仓、委托记录、交易流水等信息会被处理。但这些是官方 App 内的业务能力，不是给第三方 APK 的授权 API。当前检索没有发现普通个人可申请、只读、长期、带稳定分页/游标的外部接口。

国信 iQuant 官方页面和 Python API 文档把它描述为 Python 策略交易平台，支持自动交易、事件驱动和本地运行；未发现 Android SDK 或手机端账户查询接口。它需要桌面运行环境或特定权限，不能通过“把 Python 放进 APK”绕过这一边界。

PoC 只做前台验证：在真机登录金太阳，检查持仓、历史成交、资金流水、交割单是否存在官方导出/分享/电子回单；记录可选年份、分页终止条件、交易/流水 ID、PDF/Excel 字段、二次验证和失败提示。若只能截图或读取可见文本，结果标为快照/辅助导入，不进入自动同步。

### 银行与银联开放银行

**结论：先做一家银行的官方文件试点；不要假设有统一个人 API。**

公开官方资料显示，工行支持个人历史明细、对账单和电子回单；建行支持在手机银行申请活期账户交易明细并发送到邮箱；浦发公开资料描述可查询两年内明细并下载 Excel/电子回单。它们证明“官方文件路径”存在，但保留期、字段和申请流程因银行/分行不同。

银联开放平台列出个人账户交易明细、电子对账单、电子回单等接口，这是可调查的合作入口；页面同时要求平台注册/登录，不能证明一个自编译单用户 APK 能直接取得生产凭证。必须先确认签约主体、银行授权、证书/签名、是否需要服务端保护密钥、授权撤销和费用。

推荐第一家试点选择用户实际持有且能导出 Excel/PDF 的银行。每个银行适配器只承诺其已测试的文件版本和日期窗口；PDF 解析必须保留原件并做人工抽样。

### 招商银行：允许用户参与，但不能把网银密码收进 App

**当前结论：`NEEDS_DEVICE_TEST`（Open API 产品和授权流程）；`ASSISTED_ONLY`（官方明细文件兜底）。**

这次检索发现招商银行有比一般银行更明确的 Open API 入口：官方门户提供 API/SDK、测试联调、应用创建、服务订阅、密钥管理和上线流程；服务协议把开发者定义为个人或单位，并规定 API 需订阅、审批、配额和 AppID/AppSecret/RSA/国密密钥。门户常见流程同时显示实名、企业认证、服务订阅和应用审核要求，说明“个人可以注册”不等于“个人可以直接调用零售账户流水产品”。

公开未登录的 API 目录没有证明存在普通个人客户的余额/交易明细产品；这必须在真实开发者账号登录后查目录，并向招行确认产品准入。招商银行零售 App 隐私政策说明，第三方服务在用户明示同意后可以获得必要信息，用户可以在“应用授权”中查看和撤回授权；这支持“官方授权页/官方 SDK”方向，但没有证明授权范围包含完整历史流水。

更关键的是安全约束：招行 Open API 协议要求保护 AppSecret、RSA/国密私钥；商业银行 API 安全规范明确 OAuth token 获取应通过服务端，私钥/密钥不能硬编码或放在客户端。因而设计分为两条：

1. **优先路径：官方移动 SDK/OAuth/深链授权**。如果招行提供不需要把 AppSecret/私钥放进 APK 的官方移动接入，用户在招行官方界面登录、短信/生物识别并授权账户范围；App 只接收短期授权结果或受保护 token，显示撤销入口。这可以保持“一个 App 内完成”，但必须取得招行产品文档或真机证明。
2. **安全回退：官方电子明细/回单导出**。用户在招行 App 或网银申请时间区间，使用分享/邮件/SAF 导入；原始 PDF/Excel 留证据、滚动重拉并校验余额。它允许用户参与，且不需要 App 保存网银密码。

如果招行只提供需要服务端保管密钥的 Open API，纯 Android 无服务器目标下不能把该 API 硬塞进 APK；此时保持文件导入，不实现密码代填、WebView 抓取或私有协议。

## 3. 推荐架构

采用 Kotlin + Compose + Room/SQLite + WorkManager + OkHttp/Retrofit + Keystore，按 `SourceAdapter → SourceDocument → RawRecord → NormalizedEvent → Posting/Reconciliation` 分层。适配器只能产出原始证据和规范化候选，不能直接修改消费统计；统一入账层负责事件合并、内部转账、退款、企业行动和多币种。

关键模块：

```text
app/                  Compose UI、导航、权限和分享入口
core/model/           Decimal 金额、事件、账户、标的、质量等级
core/database/        Room entities、DAO、migration、事务
core/security/        Keystore vault、备份加密、脱敏日志
core/sync/            SyncCoordinator、队列、断点、重试、用户动作
core/importer/        ZIP/CSV/XLSX/PDF 解析接口和表头探测
core/ledger/          规范化、复式分录、内部转账和退款
core/reconcile/       覆盖区间、余额/持仓/跨平台对账
adapter/ibkr-flex/    两步请求、轮询、XML/CSV 解析
adapter/statement/    微信/支付宝/银行文件适配器
adapter/guosen/       先只实现手动文件/前台 PoC
feature/sync-center/  进度、截止时间、可信度、待操作列表
```

推荐的数据质量标签：`AUTHORITATIVE_RECONCILED`、`AUTHORITATIVE_UNRECONCILED`、`SNAPSHOT_ONLY`、`ESTIMATED`、`NEEDS_AUTH`、`UNAVAILABLE`。UI 需要同时显示“数据截至时间”“覆盖区间”和“异常”，不显示一个无法证明的全局同步百分比。

## 4. 实施阶段和阶段门

1. **Phase 0 资料/设备矩阵**：完成账户类型、官方文件样本、当前 Android 版本和授权步骤的记录；优先验证招商银行 Open API 目录和授权产品。没有样本的字段保持 `UNKNOWN`。
2. **Phase 1 数据管道 PoC**：先做 IBKR Flex、微信/支付宝文件解析、Room 原始证据、幂等导入和覆盖区间。没有漂亮 UI 也可以。
3. **Phase 2 对账 PoC**：用两份支付账单和一家银行样本验证内部转账、跨平台匹配、退款/冲正、余额连续性。
4. **Phase 3 招商银行/国信前台 PoC**：招商银行先验证官方授权 API；若产品不可申请、必须后端或不提供完整流水，就立即切换官方文件导入。只有真实设备确认稳定导出、分页完整和授权合规，才考虑自动适配器。
5. **Phase 4 资产计算**：持仓、现金、企业行动、多币种和 TWR/XIRR；缺少净值快照或外部资金流时显示“不支持计算”，不做估算冒充真实收益。

阶段门：

- IBKR 报表重复拉取三次，事件数、现金和持仓一致；Token 失效可以恢复。
- 同一微信/支付宝账单导入三次，原始文件保留但逻辑事件不增加；15 天重叠账单不会丢失两笔同额交易。
- 一笔支付 + 银行扣款只计一次消费；银行卡充值/还款被识别为内部转账。
- 任一平台文件缺页、未知状态或对账差异都会降级质量标签，不推进 verified cursor。

## 5. 主要风险

1. **平台变更**：账单表头、编码、App 路径和安全策略会变，解析器必须以 fixture 和版本号维护。
2. **数据不完整**：余额相等不能证明每笔交易存在；需要记录可验证的覆盖区间和来源级别。
3. **认证与密钥**：Token、ZIP 密码、银行卡/证券密码不能进入日志或云端；任何自动化 UI 都可能触发风控。
4. **法律/许可证**：Xposed/Hook、私有接口和商业分发存在条款与安全风险；开源库逐项保留许可证，不复制 GPL/非商业项目代码进入闭源产品。
5. **Android 运行限制**：Doze、国产 ROM、自启动、前台服务和 Play 权限政策会影响后台；后台自动化只能是 best effort。

## 6. 最终推荐

批准进入编码的范围只有：**IBKR Flex Android PoC、微信/支付宝正式账单导入、招商银行官方授权/文件双路径 PoC、统一本地账务/对账管道**。国信金太阳、支付宝理财和其他银行在真机证据完成前继续保持导入/快照状态；不采用 PC/NAS、常驻 Gateway、Hook/Root、短信推断、密码代填或私有协议。

详细证据见 [`integration_research.md`](integration_research.md)、[`feasibility_matrix.md`](feasibility_matrix.md) 和 [`poc_plan.md`](poc_plan.md)。
