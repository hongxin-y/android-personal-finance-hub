# Android Personal Finance Hub：可行性研究项目

本目录包含可行性研究、PoC 方案和 Android 本地账单工程。微信/支付宝支持 CSV/TSV/XLSX，招商银行另适配六列文字流水 PDF。

当前版本的支付宝导入页提供「打开支付宝并开具账单」辅助入口：优先跳转支付宝账单页，失败时打开支付宝首页；返回本 App 时保留「开具交易流水证明」步骤提示。设置页支持绑定多个账单邮箱，验证后可在设备上监控支付宝/微信账单附件并自动导入。详见 [`docs/alipay-export-assistant.md`](docs/alipay-export-assistant.md) 和 [`docs/email-account-sync.md`](docs/email-account-sync.md)。

当前版本 **0.16.24（versionCode 99 / Room 14）**：邮箱设置支持编辑已绑定邮箱，重新填写授权码和服务器后会重新验证，已有账单和交易保留；自动监控卡片显示明确的开启/暂停状态，并支持点击整块区域切换；验证码和同步错误会在邮箱卡片顶部明确显示。首次配置提示会等待本地邮箱数据加载，并且已有邮箱账户（包括待验证账户）不会重复弹出。账单导出入口先展示操作说明，再由弹窗按钮打开支付宝、微信、招商银行或掌上生活；微信双开/分身使用微信首页作为稳定入口，避免 `weixin://dl/paymentrecord` 在分身环境弹选择器后丢失参数，请按提示进入“我 → 服务 → 钱包 → 账单”。163/126/yeah.net 的 IMAP 连接会发送 RFC 2971 客户端身份，兼容网易服务器的 “Unsafe Login” 检查。微信导出仍需在账单页面内点击“账单下载”并完成身份验证。普通招商银行入口优先通过公开 `cmbmobilebank://` 请求打开招商银行首页后明确引导到“首页 → 流水打印”，信用卡账单入口单独打开掌上生活并优先尝试 `cmblife://cfp/BillRepayment?needLogin=1&bindCard=1000` 账单/还款入口。招行“流水打印”是内部页面，没有向普通第三方公开稳定的直达路由；若手机因 USB 调试触发支付安全策略而停用招行，App 会明确提示先关闭 USB 调试。邮箱凭证输入框的信息图标说明 Gmail、QQ、163、Outlook 获取应用专用密码或客户端授权码的方式；邮箱设置支持多账户卡片和验证码验证。重复附件按 SHA-256 去重并复用现有导入审计。Room 13→14 只新增邮箱元数据和附件审计表，不改已有账单。邮箱协议限制和 OAuth 后续方案见 [`docs/email-account-sync.md`](docs/email-account-sync.md)。

历史版本 **0.16.1（versionCode 76 / Room 13）**：修复「隐藏不计入个人收支的交易」在命中多条记录时静默失效的问题——`NonContributingRule.csv` 曾用空分隔符拼出 `|id1id2|`，而列表与计数共用的判定是 `instr(:csv, '|' || e.eventId || '|') = 0`，只有恰好一条时首尾的 `|` 才刚好包住它，两条以上一个都匹配不到（真实账单里这条规则通常命中上百条，所以几乎必然失效）。改成 `|id1|id2|` 后，招商银行 2026-06-08「支付宝信贷业务待还款账户」¥200.20 这类本金记录可以正常隐藏与恢复，列表条数始终等于界面声明的「显示 N 笔」，统计金额、有效性、本人互转、分类、退款与跨源关联一律不动，切换开关即时生效、不需要退出页面。同版本延续 v0.16.0 的导航与规则可视化改造：交易整理页顶部改为三个同级入口——**跨源匹配**（原「跨商户匹配」更名）、**退款匹配**、**规则配置**；规则配置里再分自动分类规则、对账/退款匹配规则与本次新增的只读「资金性质与统计规则」。退款匹配页里重复的规则入口已移除，原有「自动匹配退款 / 重建退款关联 / 一键识别无效交易」全部保留；三个 Tab 各自记住滚动位置，窄屏（320dp）下等宽单行不重叠。内置的资金性质规则不再散落在代码里：新增 `CapitalRuleCatalog` 作为引擎与界面的**唯一数据来源**（7 条本金规则按优先级 + 4 条保护条件 + 1 条「产品名 + 动作词」组合规则），`CapitalTransferRules` 只从目录读词表，因此界面展示的关键词就是实际匹配的关键词。交易详情新增可展开的「规则命中诊断」，复用正式统计的 `evidenceSnapshotOf` + `AccountingContributionResolver` 给出命中规则/关键词/字段/来源、资金是否真的发生、个人支出与现金流的贡献与不计入原因，以及有效性、本人互转、退款抵扣、跨来源去重、列表可见性；取不到的项显示「未计算」而不是猜。本次不改统计口径、不改规则优先级与短路、不写任何决定、不触发历史重算，也没有 Room Schema 变更。Android JVM **621 tests, 0 failures/errors, 6 skipped**（69 个测试类），真实账单离线回放 44 个用例全通过（黄金用例 36 通过 / 2 待人工核对 / 0 未通过）；真机 UI 仍需设备验收。详见 [`docs/v016-organize-navigation-and-rule-catalog.md`](docs/v016-organize-navigation-and-rule-catalog.md)、[`docs/v015-list-visibility.md`](docs/v015-list-visibility.md)、[`docs/s7-strict-verification.md`](docs/s7-strict-verification.md)、[`docs/offline-replay-verification.md`](docs/offline-replay-verification.md)、[`docs/offline-replay-baseline.md`](docs/offline-replay-baseline.md) 与 [`docs/implementation-status-2026-11-02.md`](docs/implementation-status-2026-11-02.md)。

历史版本功能说明（v0.9）：在 v0.9 统计与整理基础上，GitHub 风格热力图新增独立时间跨度控制，支持跟随统计范围、快捷范围和自定义起止日期；点击任意热力图格子可查看当日笔数、收入、支出、净收入和当前指标。账单明细首行固定搜索入口，收支筛选显示为「全部收支 / 仅收入 + / 仅支出 −」，列表、条数与顶部汇总共享同一段 SQL 条件。只看本人互转时，未勾选排除的自动/手动本人互转按原始方向进入收入/支出，确保顶部金额与筛选明细一致；个人全量收支仍把未筛选的本金循环单列。朝朝宝自动识别在详情弹窗中默认选中“本人互转”，可切换为非本人互转或恢复自动提示。个人收支卡同时显示被单列的资金划转流入/流出，避免把“日常支出 0”误读为所有原始流出为 0。整理页的所有主要分区都可折叠；退款默认优先商户+币种+金额一致，再按时间就近且唯一自动匹配。统计页新增商户配置，可确认相似商户建议或手动多选合并，合并只影响统计分组，不改原始账单。保留 v0.8 的时间段、来源、商户、分类筛选、历史汇率折算和跨币种分开展示约束；
交易列表新增**按商户过滤**（点商户名 / 详情按钮 / 统计页商户行即可只看该商户，可与来源、分类、月份、搜索叠加，清除即恢复），该条件与列表条数、汇总**使用同一段 SQL**。顶部统计卡与交易列表之间的**分界线可拖动**（向上拖收起、向下拖展开，带 contentDescription 与 testTag，点击仅作无障碍补充），不再需要滚到最顶再点按钮。**314 个联合测试通过（2 项可选联网/样本测试跳过）**，手机真实格式、真实账单与网络仍需验收。旧事件、分类、原始方向、指纹和关联不改写，Room schema 未变。见 [v0.9 UI、热力图与整理验收](docs/v09_ui_and_reconciliation.md)、[v0.8 执行与验收](docs/v08_labor_result.md)、[v0.8 统计与筛选说明](docs/v08_statistics_filters.md)；[v0.7](docs/v07_labor_result.md)、[v0.6](docs/verification_v06.md)、[v0.5](docs/verification_v05.md)、[v0.3](docs/verification_v03.md) 和 [v0.2](docs/verification_v02.md) 保留为历史记录。

## 目录

- `docs/source_task_brief.md`：用户提供的原始任务书（副本）。
- `docs/feasibility_report.md`：结论、平台能力、推荐架构和阶段门。
- `docs/feasibility_matrix.md`：按平台拆分的能力、完整性、自动化程度和用户操作矩阵。
- `docs/integration_research.md`：官方接口、开源项目源码审计和证据链接。
- `docs/architecture.md`：纯 Android 的推荐模块边界。
- `docs/data_model.md`：保留原始证据的本地数据模型。
- `docs/sync_protocol.md`：同步状态机、覆盖区间、重拉窗口和对账规则。
- `docs/poc_plan.md`：真实账户/真机 PoC 步骤、输入和通过标准。
- `docs/cmb_poc.md`：招商银行 Open API/官方授权/文件回退专项方案。
- `docs/user_setup_checklist.md`：你需要注册、准备和暂时不要做的事项。
- `docs/implementation_status.md`：当前实现边界和未验证项。
- `docs/offline_import_v02.md`：v0.2 两阶段导入、身份/去重规则、解析边界、测试与真机待办。
- `docs/same_transaction_auto_match_v07.md`：整理页跨来源同笔自动匹配的规则、范围与限制。
- `docs/refund_auto_match_v07.md`：退款整理页“自动匹配全部”的确定性规则与已匹配/未匹配口径。
- `docs/verification_v07.md`：v0.7 本机测试、APK 与 lint 证据。
- `docs/v08_statistics_filters.md`：v0.8 朝朝宝本人互转规则、商户筛选、统计页图表与真机未验证边界。
- `docs/v08_labor_result.md`：v0.8 执行与验收结果（逐项证据、测试与构建事实）。
- `docs/verification_v08.md`：v0.8 最终独立验证、APK 校验值与未验证边界。
- `docs/verification_v09.md`：v0.9 测试、lint、APK 校验值与未验证边界。
- `docs/environment_installation.md`：环境安装、下载校验和手机准备记录。
- `docs/labor_review.md`：Labor Agent 代码复核和构建证据。
- `docs/downloadfile-12.md`：多源对账完整实施规格、真实案例和验收矩阵。
- `docs/ledger_reconciliation_validation_v3.py`：70 项脱敏参考合同测试。
- `docs/implementation-status-2026-11-01.md`：本轮实现清单、测试结果和设备验收边界。
- `scripts/Enter-AndroidEnvironment.ps1`：为现有 PowerShell 会话加载 JDK/SDK 环境。
- `app/`：初版 Android Kotlin/Compose/Room 文件导入骨架。
- `poc/README.md`：脱敏/合成样本准备说明。
- `docs/acceptance_tests.md`：PoC 后才能进入开发的验收清单。
- `research/open_source_audit.md`：任务书中开源项目的许可和可复用模块审计。
- `evidence/official_sources.md`：本次检索过的官方文档和原始链接。

报告中的结论使用以下标记：

- `VERIFIED`：由官方文档或可重复的源码证据支持。
- `NEEDS_DEVICE_TEST`：接口/格式存在，但需要真实账户或真实 Android 设备才能确认。
- `UNSUPPORTED`：当前不满足纯 Android、个人用户或完整历史要求。
- `UNKNOWN`：公开资料不足，不把它写成可用能力。

研究日期：2026-10-26（Asia/Shanghai）。
