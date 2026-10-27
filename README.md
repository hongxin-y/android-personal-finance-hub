# Android Personal Finance Hub：可行性研究项目

本目录包含可行性研究、PoC 方案和 Android 本地账单工程。微信/支付宝支持 CSV/TSV/XLSX，招商银行另适配六列文字流水 PDF；账户 API 和完整账务对账仍未完成。

当前版本 **0.8.0（versionCode 8 / Room 5）**：新增**独立统计页**（底部导航「统计」，保留账单/整理/导入/记录），可按时间段（全部 / 最近 7 天 / 最近 30 天 / 本月 / 上月 / 自定义起止日期）、来源平台、收支方向、商户、分类筛选，并提供「排除本人互转」开关与消费收支/资金流水两种口径；有效条件显示为可删除 chips 并给出当前样本范围。图表全部用 Compose 自绘（不引入图表依赖）：**按天 GitHub 风格热力图**（颜色分级 = 当日计入笔数，含月份标签与图例）和**按分类/商户的汇总条形图**；金额一律 BigDecimal，**不同币种分开展示、绝不直接相加**，需要合计时由用户点击「统一币种（历史汇率）」后才按交易日参考价折算。**朝朝宝转入/转出**在个人收支口径下改为「本人账户互转」（落本人互转排除桶，而不是资金划转桶），资金流水口径仍按原方向计入；自动语义只在读取时投影，**不写 `event_transfers`、不改原始事件**，用户可用 `NOT_SELF` 否认或清除决定撤销。分类和本人互转弹窗支持「应用到该商户全部记录」，按交易对方名称精确匹配，分类与本人互转分别批量保存；
交易列表新增**按商户过滤**（点商户名 / 详情按钮 / 统计页商户行即可只看该商户，可与来源、分类、月份、搜索叠加，清除即恢复），该条件与列表条数、汇总**使用同一段 SQL**。顶部统计卡与交易列表之间的**分界线可拖动**（向上拖收起、向下拖展开，带 contentDescription 与 testTag，点击仅作无障碍补充），不再需要滚到最顶再点按钮。**311 个联合测试通过（2 项可选联网/样本测试跳过）**，手机真实格式、真实账单与网络仍需验收。旧事件、分类、原始方向、指纹和关联不改写，Room schema 未变。见 [v0.8 执行与验收](docs/v08_labor_result.md)、[v0.8 统计与筛选说明](docs/v08_statistics_filters.md)；[v0.7](docs/v07_labor_result.md)、[v0.6](docs/verification_v06.md)、[v0.5](docs/verification_v05.md)、[v0.3](docs/verification_v03.md) 和 [v0.2](docs/verification_v02.md) 保留为历史记录。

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
- `docs/environment_installation.md`：环境安装、下载校验和手机准备记录。
- `docs/labor_review.md`：Labor Agent 代码复核和构建证据。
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
