# 文档索引

仓库文档按使用场景分为三组：

## 使用与功能

- [`../README.md`](../README.md)：项目简介、截图、快速启动和公开范围。
- [`alipay-export-assistant.md`](alipay-export-assistant.md)：支付宝账单申请辅助入口和限制。
- [`email-account-sync.md`](email-account-sync.md)：邮箱绑定、验证和账单附件自动导入。
- [`offline_import_v02.md`](offline_import_v02.md)：文件导入、预览、去重和失败处理。

## 技术设计

- [`architecture.md`](architecture.md)：Android 模块边界和本地优先架构。
- [`data_model.md`](data_model.md)：账单、交易、来源证据和分类模型。
- [`sync_protocol.md`](sync_protocol.md)：同步状态、覆盖区间和幂等规则。
- [`matching_rules.md`](matching_rules.md)：退款、跨来源交易和资金性质规则。
- [`same_transaction_auto_match_v07.md`](same_transaction_auto_match_v07.md)：跨来源同笔匹配规则。
- [`refund_auto_match_v07.md`](refund_auto_match_v07.md)：退款自动匹配规则。

## 研究资料

- [`feasibility_report.md`](feasibility_report.md)：平台能力和可行性结论。
- [`feasibility_matrix.md`](feasibility_matrix.md)：数据源能力、完整性和自动化边界。
- [`integration_research.md`](integration_research.md)：官方入口和第三方能力调研。
- [`../poc/README.md`](../poc/README.md)：合成样例和本地测试数据约定。

个人账单、设备验收、原始任务书、实验记录和构建日志不属于公开文档，统一保存在本机项目产物库；迁移规则见 [`ARTIFACTS.md`](ARTIFACTS.md)。
