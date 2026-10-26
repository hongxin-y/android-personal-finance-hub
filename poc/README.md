# PoC 样本目录

把脱敏或合成的账单样本放在本地 `poc/fixtures/`，不要提交真实账单。

建议样本：

- `alipay_sample.csv`：说明行、UTF-8/GB18030、成功消费、退款、同额两笔。
- `cmb_sample.csv`：借方/贷方金额、摘要、对方户名、流水号、余额。
- `cmb_sample.xlsx`：招商银行实际导出格式（脱敏后），用于验证第一个工作表和共享字符串解析。
- `wechat_sample.csv`：后续补充微信当前版本表头。

初版解析器会保存原始文件 SHA-256，并按 `provider + account + nativeId + eventType + direction + amount + time` 生成幂等指纹。
