# Android Personal Finance Hub：可行性研究项目

本目录包含可行性研究、PoC 方案和 Android 本地账单工程。微信/支付宝支持 CSV/TSV/XLSX，招商银行另适配六列文字流水 PDF。

当前版本 **0.15.1（versionCode 74 / Room 13）**：在 0.15.0 的基础上修正**重新导入后的隐藏稳定性**——「隐藏此交易 / 恢复显示」仍独立于交易有效性、本人互转与统计口径，隐藏状态落在 `event_display_flags` 表，但身份从单一 `eventId` 扩成 `eventId` + `nativeKey = providerId|nativeId`：删掉来源文档再重新导入会换新的 `eventId`（0.15.0 的真实缺陷），单号在账单里是稳定的业务身份，所以可见性判定「两个身份认一个」，恢复显示会同时清掉两种身份命中的标记。隐藏只影响账单列表、**不改任何金额**（汇总/统计/退款净额/历史重算的 SQL 根本不带隐藏过滤）；交易详情页可隐藏并可一键撤销，账单页显示规则区「列表可见性」入口提供显示全部 / 排除已隐藏 / 只看已隐藏与「隐藏不计入个人收支的交易」开关（按 `AccountingContributionResolver` 的口径判定，不按商户名匹配）；升级默认不隐藏任何记录，Room 11→12 只新增表与索引、12→13 只加 `nativeKey` 列并按现有事件回填。Android JVM **599 tests, 0 failures/errors, 6 skipped**，真实账单离线回放 44 个用例全通过（黄金用例 36 通过 / 2 待人工核对 / 0 未通过）；真机 UI 与手机现有账本仍需设备验收。详见 [`docs/v015-list-visibility.md`](docs/v015-list-visibility.md)、[`docs/s7-strict-verification.md`](docs/s7-strict-verification.md)、[`docs/offline-replay-verification.md`](docs/offline-replay-verification.md)、[`docs/offline-replay-baseline.md`](docs/offline-replay-baseline.md) 与 [`docs/implementation-status-2026-11-02.md`](docs/implementation-status-2026-11-02.md)。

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
