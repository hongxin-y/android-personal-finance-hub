# Android Personal Finance Hub：可行性研究项目

本目录包含可行性研究、PoC 方案和 Android 本地账单工程。微信/支付宝支持 CSV/TSV/XLSX，招商银行另适配六列文字流水 PDF。

本地账单原件、截图、设备日志、构建输出和缓存不进入 Git，已按仓库约定迁移到本机项目产物库；映射与恢复方式见 [`docs/ARTIFACTS.md`](docs/ARTIFACTS.md)。

源码按 Apache-2.0 发布；字体和依赖的第三方许可随 `app/src/main/assets/licenses/` 保留。安全与隐私边界见 [`SECURITY.md`](SECURITY.md)，不要把真实账单、邮箱凭据或设备日志提交到公开仓库。

## 个人项目说明

这是个人维护的 Android 记账项目，重点是本地账单导入、交易整理和统计，不是银行或支付平台的官方客户端。支付宝、微信、招商银行及邮箱监听功能依赖第三方 App、服务器策略和真实设备环境，不能保证在所有版本、分身环境或账号状态下可用，也不应当作完整的自动同步服务。

发布到 GitHub 的内容只包含源码、合成样例和公开文档。请不要提交真实账单、邮箱密码或应用专用密码、银行卡信息、数据库、设备截图、日志和 APK；本地验证材料存放在项目产物库中。

当前版本的支付宝导入页提供「打开支付宝并开具账单」辅助入口：优先跳转支付宝账单页，失败时打开支付宝首页；返回本 App 时保留「开具交易流水证明」步骤提示。设置页支持绑定多个账单邮箱，验证后可在设备上监控支付宝/微信账单附件并自动导入。详见 [`docs/alipay-export-assistant.md`](docs/alipay-export-assistant.md) 和 [`docs/email-account-sync.md`](docs/email-account-sync.md)。

当前版本 **0.16.25（versionCode 100 / Room 14）**：邮箱设置支持编辑已绑定邮箱，重新填写授权码和服务器后会重新验证，已有账单和交易保留；自动监控卡片显示明确的开启/暂停状态，并支持点击整块区域切换；验证码和同步错误会在邮箱卡片顶部明确显示。首次配置提示会等待本地邮箱数据加载，并且已有邮箱账户（包括待验证账户）不会重复弹出。账单导出入口先展示操作说明，再由弹窗按钮打开支付宝、微信、招商银行或掌上生活；微信双开/分身使用微信首页作为稳定入口，避免 `weixin://dl/paymentrecord` 在分身环境弹选择器后丢失参数，请按提示进入“我 → 服务 → 钱包 → 账单”。163/126/yeah.net 的 IMAP 连接会发送 RFC 2971 客户端身份，兼容网易服务器的 “Unsafe Login” 检查。微信导出仍需在账单页面内点击“账单下载”并完成身份验证。普通招商银行入口优先通过公开 `cmbmobilebank://` 请求打开招商银行首页后明确引导到“首页 → 流水打印”，信用卡账单入口单独打开掌上生活并优先尝试 `cmblife://cfp/BillRepayment?needLogin=1&bindCard=1000` 账单/还款入口。招行“流水打印”是内部页面，没有向普通第三方公开稳定的直达路由；若手机因 USB 调试触发支付安全策略而停用招行，App 会明确提示先关闭 USB 调试。邮箱凭证输入框的信息图标说明 Gmail、QQ、163、Outlook 获取应用专用密码或客户端授权码的方式；邮箱设置支持多账户卡片和验证码验证。重复附件按 SHA-256 去重并复用现有导入审计。Room 13→14 只新增邮箱元数据和附件审计表，不改已有账单。邮箱协议限制和 OAuth 后续方案见 [`docs/email-account-sync.md`](docs/email-account-sync.md)。

历史版本功能说明保留产品行为与数据口径；具体真机、构建和真实账单验收记录已迁移到项目产物库，不进入 Git。

v0.9 及更早版本的热力图、筛选、汇率和交易整理验收细节属于历史试验记录，已迁移到本机项目产物库的 `docs/`。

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
- `docs/offline_import_v02.md`：v0.2 两阶段导入、身份/去重规则、解析边界、测试与真机待办。
- `docs/same_transaction_auto_match_v07.md`：整理页跨来源同笔自动匹配的规则、范围与限制。
- `docs/refund_auto_match_v07.md`：退款整理页“自动匹配全部”的确定性规则与已匹配/未匹配口径。
- `scripts/Enter-AndroidEnvironment.ps1`：为现有 PowerShell 会话加载 JDK/SDK 环境。
- `app/`：初版 Android Kotlin/Compose/Room 文件导入骨架。
- `poc/README.md`：脱敏/合成样本准备说明。
- `docs/acceptance_tests.md`：PoC 后才能进入开发的验收清单。
- `docs/ARTIFACTS.md`：私有账单、试验记录和构建产物的迁移规则。
- `research/open_source_audit.md`：任务书中开源项目的许可和可复用模块审计。
- `evidence/official_sources.md`：本次检索过的官方文档和原始链接。

报告中的结论使用以下标记：

- `VERIFIED`：由官方文档或可重复的源码证据支持。
- `NEEDS_DEVICE_TEST`：接口/格式存在，但需要真实账户或真实 Android 设备才能确认。
- `UNSUPPORTED`：当前不满足纯 Android、个人用户或完整历史要求。
- `UNKNOWN`：公开资料不足，不把它写成可用能力。

研究日期：2026-10-26（Asia/Shanghai）。
