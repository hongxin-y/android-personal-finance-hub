# 接入研究与证据记录

## 证据分级

- **A：官方 API/平台文档**，可以证明接口存在和约束，但不自动证明用户账户已获授权。
- **B：官方隐私/产品帮助**，可以证明用户界面或数据权利，但不等于第三方 API。
- **C：开源源码/测试**，可以复用实现或发现边界，不等于金融平台授权。
- **D：社区/第三方教程**，只用于定位真机步骤；不能单独支撑“官方、完整、可自动化”结论。

## IBKR Flex

### 官方证据（A）

| 事实 | 证据 | 对设计的影响 |
|---|---|---|
| Token 在 Client Portal 的 Reporting → Flex Queries 配置，可设置 6 小时至 1 年有效期 | [Enable and Create Access Token](https://www.interactivebrokers.com/docs/web-api/flex-web-service/client-portal-configuration/enable-and-create-access-token) | Token 需要首次人工配置和轮换；本地只保存 Keystore 密文 |
| `SendRequest` 返回 `ReferenceCode`；`GetStatement` 取最终报表 | [Generate a Report](https://www.interactivebrokers.com/docs/web-api/flex-web-service/using-flex-web-service/generate-the-report)、[Get Statement](https://www.interactivebrokers.com/docs/web-api/api-reference/get-statement) | 适配器是两步状态机，不能把一次 HTTP 请求当成同步完成 |
| `SendRequest` 限速 1 req/s、最多 10 req/min | [Generate a Report](https://www.interactivebrokers.com/docs/web-api/flex-web-service/using-flex-web-service/generate-the-report) | 分段回补必须串行、持久化队列和退避 |
| 报表格式由 Query 模板决定，返回 XML/CSV | [Get Statement](https://www.interactivebrokers.com/docs/web-api/api-reference/get-statement) | 原始文件保留，解析器要兼容 schema 版本 |
| Client Portal Gateway 不支持自动化认证，每日需要浏览器重新认证 | [Client Portal Gateway FAQ](https://www.interactivebrokers.com/docs/web-api/authentication/cpgw/client-portal-gateway-faq) | Gateway 不进入纯 Android 方案 |

### 字段和完整性

Flex 报表可以包含 Trades、OpenPositions、CashTransactions、CorporateActions、ConversionRates、EquitySummary、CashReport、TradeConfirms、FxTransactions 等 section；实际能否返回取决于账户、Query 和所选字段。`OrderID` 可以对应多条执行记录，不能使用订单汇总代替执行明细。完整性检查必须记录：请求日期范围、报表生成时间、Query ID、返回格式、SHA-256、解析器版本、section 是否出现、覆盖区间和期末快照。

## 微信个人账单

财付通隐私政策是目前最可靠的官方个人入口证据：

- [财付通隐私政策（2024 修订公告）](https://posts.tenpay.com/posts/e4e3ee6b68b7f57900135d7b41805ce0.html) 明确描述“我-服务-钱包-账单”查询充值、退款、消费、转账等记录，并可从“常见问题-下载账单”下载交易记录。

该政策没有给出给任意个人应用调用的 API、游标或增量契约。微信支付商户账单 API 的语义是商户号、账单日、交易/资金账单，主体与个人钱包不同；因此只把个人导出文件作为 `ASSISTED_ONLY`。

第三方帮助页可用于设计用户引导，但需要真机复核：

- [MONO 导入微信或支付宝账单](https://trymono.app/docs/zh-Hans/import-bills) 描述邮箱附件、加密 ZIP 和微信消息中的解压密码。

如需补充流程参考，应在 PoC 时以当前手机版本实测，不把第三方教程的时间窗口或文件格式写成产品承诺。

PoC 必须自行保存一份脱敏的真实文件样本、表头和导出时间窗口；第三方页面的“最多三个月/一年”不能直接写成产品承诺。

## 支付宝个人账单和开放平台

官方资料能证明的范围：

- [支付宝消费记录帮助](https://cschannel.alipay.com/mobile/helpDetail.htm?help_id=201602030903) 说明 App“我的-账单”查看交易记录，网页端“交易记录”查看所有交易。
- [支付宝开放平台接入流程](https://open.alipay.com/platform/accessProcessPage.htm) 将应用分为自用型商家应用和第三方服务商应用，并要求按产品开通能力。
- [支付宝网页/移动应用](https://open.alipay.com/module/webApp) 描述登录、支付、分享等应用能力，不等于个人账单读取 API。

第三方流程参考：[钱迹支付宝手机账单指南](https://docs.qianjiapp.com/other/import_guide_alipay_app.html) 描述申请个人对账账单、邮件 ZIP、消息中的解压密码；该流程要在真机中复现。编码应优先尝试 UTF-8-SIG、GB18030、GBK；说明行和表头位置不可写死。

**研究结论**：未找到可让普通个人 APK 直接、长期、分页拉取完整消费/基金/余额宝历史的公开官方 API。支付宝商家账单接口不适用个人资产管理场景。基金和余额宝必须单独等待官方文件或真机导出证据。

## 国信金太阳、iQuant

| 资料 | 可以证明什么 | 不能证明什么 |
|---|---|---|
| [国信金太阳官方软件说明](https://gxzb.guosen.com.cn/gs/about_guosen/public_inform_fwgs.html) | 金太阳手机 App 是行情、交易、理财、资讯和客户服务平台 | 没有第三方个人只读 API |
| [金太阳通达信隐私政策](https://www.guosen.com.cn/gs/pages/tdx/privacy.html) | App 会处理持仓、委托、交易流水，并提供账户查询 | 第三方 APK 可以读取这些数据 |
| [国信 iQuant 下载页](https://iquant.guosen.com.cn/gs/iquant/) | Python 策略交易、自动交易、事件驱动、本地运行 | Android runtime、个人账单 API、移动端 SDK |
| [iQuant Python API 手册](https://www3.guosen.com.cn/guosen/newxwfiles/20190902/1567416998056.pdf) | 官方 Python 策略接口及账号绑定概念 | 在手机上直接运行、作为个人数据导出接口 |

因此：iQuant/QMT/PC 交易终端不进入 Android-only；金太阳只做真机前台导出/分享 PoC。若官方客服提供合作 API，必须另行保存授权条款和测试账号证据。

## 银行和银联

- [工商银行账户查询](https://icbc.com.cn/icbc/html/help/jraj/wdzh/wdzh_002_1.htm) 说明个人网银可查询历史明细、对账单和下载；[手机银行查询明细](https://wap.icbc.com.cn/icbc/grdzyx3/511.htm) 说明可查询 5 年内资金收支（以分行规则为准）。
- [建设银行账户明细申请](https://ccb.com/cn/ccbtoday/jhbkhb/20210518_1621309820.html) 说明手机银行可申请指定时间范围的电子交易明细并发到邮箱，文件带电子印章。
- [浦发企业网银手册（示例）](https://cor.spdb.com.cn/trade_finance_and_cash_management/dzyh/gswy/202403/W020240301243106626494.pdf) 说明某网银渠道支持两年内交易明细 Excel/PDF；这不是所有个人账户的统一承诺。
- [中国银联开放平台个人账户信息服务](https://open.unionpay.com/cmweb/openbank/apis/10000861) 列出个人账户查询、交易明细、电子回单和电子对账单 API，生产地址为 `https://openapi.unionpay.com/`。页面是面向合作方的平台，必须先确认注册、签约、银行授权和密钥持有方式。

## 招商银行专项研究

招商银行目前值得单独做 PoC，因为它公开了正式 Open API 平台：

- [Open API 门户](https://openapi.cmbchina.com/)：显示 API 产品、测试联调、实名、企业认证、服务订阅、应用创建和密钥生成流程。
- [关于 Open API](https://openapi.cmbchina.com/about)：说明平台提供 API 发布/分发/管理，且 API 订阅审批后才能创建应用和生成 `appid/appsecret`；页面 FAQ 把生产流程描述为企业认证和服务订阅。
- [开发者服务协议](https://openapi.cmbchina.com/serviceAgreement)：定义 API/SDK、个人或单位开发者、API 订阅、AppID/AppSecret/RSA/国密密钥，并要求妥善保管密钥。
- [官方平台个人信息处理规则](https://openapi.cmbchina.com/protectAgreement)：说明开发者平台需要实名，并在关键操作（如上传公钥）进行人脸核验；规则文本的服务对象以企业为主。
- [招商银行零售 App 隐私政策](https://market.cmbchina.com/MPage/online/190717190011375/privacy.htm)：说明第三方服务在用户明示同意后可获得必要信息，用户可以在招行 App“应用授权”中查看和撤回授权。这支持官方授权 UX 的方向，但没有证明可取得完整历史流水。
- [掌上生活开放平台接入指南](https://open.cmbchina.com/Platform/src/documents/overview/guide.html)：展示合作方申请、`mid/aid`、API/协议、SM2/SM4/SM3 和网关接入方式；它面向掌上生活合作方，不应直接当作个人储蓄账户 API。

### 招商银行与纯 Android 的关键冲突

Open API 平台的“开发者能注册”与“普通个人能获取自己的零售交易明细”是两个不同命题。公开未登录 API 目录没有找到可验证的个人账户交易明细产品；需要真实账号登录后检查目录和补充协议。

同时，银行 API 安全规范明确要求 OAuth token 获取走服务端、私钥不能写进客户端。招商银行服务协议也要求保管 AppSecret/RSA/国密私钥。因此设计判断如下：

| 方案 | 纯 Android 结论 | 处理 |
|---|---|---|
| 官方移动 SDK/OAuth/深链，用户在招行官方页面授权 | 可能可行，但必须有招行产品文档和真机证据；App 不采集网银密码 | 优先 PoC |
| Open API 需要服务端持有 AppSecret/私钥 | 与“无自建服务器”冲突；不能把密钥塞入 APK | 不进入基础架构 |
| 直接在 WebView 登录招行网银并读取页面 | 不是公开 API，易触发风控/验证码/安全窗口，也无法证明全量和稳定性 | 禁止作为默认方案 |
| 用户在招行 App/网银导出 PDF/Excel/电子回单 | 纯 Android 可行，人工参与可接受 | 稳定回退 |

因此招商银行适配器应先实现 `CmbOfficialAuthorizationAdapter`（能力待定）和 `CmbStatementImporter`（文件导入），而不是先写密码登录爬虫。

## Android 可用性与权限

- [Storage Access Framework](https://developer.android.com/training/data-storage/shared/documents-files)：`ACTION_OPEN_DOCUMENT`/`ACTION_OPEN_DOCUMENT_TREE` 和持久化 URI 权限适合官方文件导入。
- [PeriodicWorkRequest](https://developer.android.com/reference/androidx/work/PeriodicWorkRequest)：最低周期 15 分钟，执行受 Doze/约束影响。
- [WorkManager 定义后台工作](https://developer.android.com/develop/background-work/background-tasks/persistent/getting-started/define)：周期工作不是准点执行。
- [NotificationManager.isNotificationListenerAccessGranted](https://developer.android.com/reference/android/app/NotificationManager)：通知监听必须由用户批准。
- [Google Play SMS/Call Log policy](https://support.google.com/googleplay/android-developer/answer/10208820)：短信权限受到默认短信/电话/助手和声明审查限制；通知/短信不能作为完整账单证明。

## 仍需验证的证据缺口

1. IBKR 真实账户：历史最早日期、报表最大范围、字段勾选对完整性的影响、生成延迟和错误码。
2. 微信/支付宝当前版本：导出窗口、表头、编码、是否加密 ZIP、密码交付、退款/转账/理财类别。
3. 国信金太阳：1–3 年成交/交割/资金流水、持仓和电子回单是否可导出；文件是否有稳定 ID。
4. 试点银行：登录/二次认证、历史窗口、Excel/PDF 字段、邮件附件延迟和撤回/纠正表现。
5. 银联开放银行：本项目主体能否申请、是否必须服务端、授权后能否取得个人账户完整历史和增量游标。
