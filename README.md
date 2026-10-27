# Android Personal Finance Hub：可行性研究项目

本目录包含可行性研究、PoC 方案和 Android 本地账单工程。微信/支付宝支持 CSV/TSV/XLSX，招商银行另适配六列文字流水 PDF；账户 API 和完整账务对账仍未完成。

当前版本 **0.7.0（versionCode 7 / Room 5）**：新增“整理 → 跨来源同笔”，把支付宝/微信钱包记录与招商银行扣款自动匹配为同一笔交易，组合来源显示为「支付宝*招商银行」/「微信*招商银行」并只统计一次。自动匹配只写入来源角色（钱包↔招行）、同币种、金额完全一致、方向一致、支付语义可核对、时间窗内且**双向唯一**的配对；商户显示名可以不同，多个招行候选、一笔招行流水对应多笔钱包记录、以及完全没有招行候选的记录分别单列（候选不唯一 / 未匹配）。退款整理页新增“全部自动匹配退款”：按既有退款规则直接确认确定性候选，同店同额多候选只取**唯一最近**的一笔，最近距离并列、金额不同或额度冲突保留待核对，无候选的退款单独显示。顶部统计卡的收起/展开改为由**交易列表滚动**触发（上滑收起为仅收入/支出，回到列表顶部恢复完整标题与筛选），点击卡片横条只是可访问性补充。统计口径修复：微信账单「已存入零钱」等明确入账状态此前被当成未完成，导致收入显示 0，现在只在方向 IN 且来源是微信/支付宝时计入，方向未知/待复核/未完成仍不计。此前 v0.6 的消费收支口径、退款识别、历史汇率与本机缓存保持不变。**267 个联合测试通过（2 项可选联网/样本测试跳过）**，手机真实格式和网络仍需验收。旧事件、分类、原始方向、指纹和关联不改写，Room schema未变。见 [v0.7 审计报告](docs/v07_labor_result.md)、[v0.7说明](docs/same_transaction_auto_match_v07.md)、[验收证据](docs/verification_v07.md)；[v0.6](docs/verification_v06.md)、[v0.5](docs/verification_v05.md)、[v0.3](docs/verification_v03.md) 和 [v0.2](docs/verification_v02.md) 保留为历史记录。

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
