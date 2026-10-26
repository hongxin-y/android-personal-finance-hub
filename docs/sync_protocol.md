# 同步协议与正确性机制

## 状态机

```text
QUEUED → RUNNING → FETCHED → PARSED → RECONCILING → COMPLETED
              │         │          │
              ├→ NEEDS_AUTH / NEEDS_USER_ACTION
              ├→ RETRYABLE_FAILED
              └→ INVALID_SOURCE / UNCERTAIN
```

状态只向前推进；修复/重新导入产生新 `SyncRun` 和新版本，不覆盖原始证据。`verified_cursor` 只能在 Raw、Normalized、Reconciliation 和事务提交全部成功后更新。

## 三种同步路径

### 1. API 后台（IBKR Flex）

1. 根据覆盖缺口拆分日期窗口；首次按月/季度，增量默认最近 30–90 天。
2. 创建 `SyncRun`，状态 `RUNNING`，记录 Query ID（Token 永不写日志）。
3. `SendRequest` 成功后保存 `ReferenceCode`，按退避轮询 `GetStatement`；遵守 1 req/s、10 req/min。
4. 原始 XML/CSV 写入私有目录，计算 SHA-256，插入 `source_documents`。
5. 解析所有已配置 section；未知字段/缺失关键 section 产生警告或 `INVALID_SOURCE`。
6. 规范化交易、现金、公司行动、持仓、NAV；写入 Raw/Normalized 事务。
7. 运行记录级、账户级和覆盖区间检查；通过后写 `COMPLETED`，否则 `AUTHORITATIVE_UNRECONCILED`。

### 2. 文件导入（微信/支付宝/银行）

1. 通过 SAF/分享接收 URI；复制到私有 `source_documents` 目录并计算哈希。
2. 识别 ZIP/CSV/XLSX/PDF 和编码；若是加密 ZIP，转为 `NEEDS_USER_ACTION` 请求密码，密码只在内存中使用。
3. 探测表头而非固定行号；把原始行和列名保存到 Raw。
4. 解析状态、方向、金额、订单号、退款/冲正；未知状态保留但不进入“已核对消费”。
5. 先提交 Raw/Normalized，再在单独事务做候选去重和跨平台匹配。
6. 记录文件覆盖区间。只有来源文件包含连续区间、且抽样/合计检查通过，才可提升质量等级。

### 3. 前台辅助/快照

通知、无障碍、截图 OCR 和金太阳当前页面只写 `ESTIMATED` 或 `SNAPSHOT_ONLY`；必须有用户确认，且不能推进官方覆盖区间。它们的作用是提醒用户导出或帮助补录，不是替代账单。

### 4. 招商银行官方授权（待验证）

若招行提供官方移动 OAuth/SDK/深链：

1. App 只发起官方授权页面，用户在招行页面完成登录、短信/生物识别和账户/数据范围确认。
2. 回调只接收授权结果或短期 token；记录 `provider_authorizations` 的 scope、有效期、撤销状态和授权证据。
3. 首次成功请求必须记录 API 产品版本、账户主体、分页/游标、返回哈希和可取得历史；没有这些证据不能推进 `AUTHORITATIVE_RECONCILED`。
4. 用户在招行 App 撤销授权或 token 过期时，转 `NEEDS_AUTH`，清理本地 token 引用，但保留已经取得的原始证据。

若招行要求服务端持有 AppSecret/RSA/国密私钥，纯 Android 版本不调用该 API，改走 `CmbStatementImporter` 文件路径。不得在 App 自有登录页收集网银密码或通过 WebView 抓页面。

## 重试和断点

- 网络超时、报表生成中、5xx：指数退避；保留 `last_error` 和重试次数。
- Token 失效、权限撤销、身份验证：立即转 `NEEDS_AUTH`，不自动重试。
- 解析错误：保留文件和 parser 版本；修复后从原始文件重新解析，不重新请求平台。
- 用户中途退出：状态 `NEEDS_USER_ACTION`，恢复后从已保存的 URI/密码请求/ReferenceCode 继续。
- 同一账户同一 adapter 互斥；并发点击只复用已有 `runId`。

## 覆盖区间和滚动窗口

不要只存“最后同步到哪一天”。`coverage_intervals` 允许区间有重叠、空洞和不同质量：

```text
IBKR TRADES     2026-01-01..2026-10-25  AUTHORITATIVE_RECONCILED
WeChat TX       2026-09-01..2026-09-30  AUTHORITATIVE_UNRECONCILED
WeChat TX       2026-10-01..2026-10-20  NEEDS_AUTH
```

对增量窗口重新拉取后，旧事件通过原生 ID/候选指纹匹配；新退款/冲正通过 `event_versions` 追加。窗口不能覆盖更早的空洞，除非用户明确发起回补。

## 四层对账

1. **来源层**：文件哈希、格式、日期范围、分页结束、报表状态、总笔数/金额（若有）。
2. **记录层**：原生 ID 重复、状态冲突、退款原单、订单多执行、未知行。
3. **账户层**：期初余额 + postings = 期末余额；证券成交回放 + 公司行动 = 期末持仓。余额相等不能证明每笔都存在。
4. **跨平台层**：支付账单与银行扣款、银行卡↔钱包充值、证券出入金配对；只在确认关联后合并消费统计。

## 失败降级

缺页、日期空档、未知状态比例过高、余额差异或持仓回放不一致时：

- 保留所有已取得原始数据；
- 不推进 `verified_until`；
- UI 显示具体区间和差额；
- 允许用户补文件/确认匹配后重新运行；
- 禁止“余额刚好相等所以完整”的自动结论。
