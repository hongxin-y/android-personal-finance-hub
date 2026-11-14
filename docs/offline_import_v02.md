# 离线账单导入 v0.2 实现说明

- 版本：`versionCode 2` / `versionName 0.2.0`
- 范围：Android 本地离线导入（支付宝 / 招商银行官方导出文件），两阶段「预览 → 确认」流程
- 验证级别说明：本文出现的 `VERIFIED_LOCAL` 表示「本机自动化测试或本机构建通过」；
  `NEEDS_DEVICE_TEST` 表示需要真机/真实账单才能确认；`UNSUPPORTED` 表示当前明确不支持。
- **没有任何真机、真实银行/支付账单或官方账户 API 验证**。所有样本都是合成数据。

## 1. 两阶段导入

```text
用户选择文件(SAF)
      │  SafStatementReader：DISPLAY_NAME + 有界读取(≤16 MiB)
      ▼
prepare(provider, StatementInput)
      │  1) 原始字节落盘 filesDir/source_documents/<sha256>.<ext>
      │  2) 写一条 import_attempts 审计（PREPARED/FAILED）
      │  3) 解析 + 计算重复/待复核候选（只读）
      │  4) 返回预览：文件名、编码、分隔符、表头行、计数、警告、前 20 条样本
      ▼  （此时不新增 source_documents / raw_records / normalized_events）
用户点「确认」                             用户点「取消」
      │                                        │
      ▼                                        ▼
confirm(attemptId)                       cancel(attemptId)
  - 重读原始文件并校验大小上限             - 尝试记录置 CANCELLED
  - 校验 SHA-256 与预览一致                - 原始文件与审计保留
  - 有效事件为 0 → FAILED，不写任何数据     - 不写任何事件
  - 单个 Room 事务：源文档 + 全部原始行
    + 规范化事件 + 审计置 COMPLETED
  - 失败 → 事务回滚 + 审计置 FAILED
```

关键不变量（仓库层有本机测试覆盖；SAF 选择器与 ViewModel 分支仍需手机验收）：

1. `prepare` 不写源文档、原始行、事件；`cancel` 也不写。
2. `confirm` 要么整体成功，要么整体回滚；失败只会留下 `FAILED` 审计与原始文件。
3. 同一 attempt 二次确认返回 `AlreadyCommitted`，不会二次写入。
4. 预览后原始文件被替换/截断（SHA-256 不一致）→ `FAILED`，0 事件。
5. 有效事件 0 条不可确认。
6. SAF 读取失败 / 文件超过 16 MiB 也会落一条 `FAILED` 审计（不是只有瞬时提示）。

## 2. 身份与去重规则

| 场景 | 处理 |
|---|---|
| 有原生订单号且语义元组完全一致 | 视为已存在，跳过（幂等） |
| 同一订单号但类型/方向/金额/币种/时间/状态不同 | **保留为新事件**，新事件与账本中已有的同号事件都标记 `NEEDS_REVIEW` |
| 无订单号 | 指纹 `R2|provider|account|sha256|物理行号`，保持文件内多重性；同一文件重导幂等 |
| 无订单号且与其他文件方向/金额/时间相同 | 保留两行，双方都标记 `NEEDS_REVIEW`，绝不自动合并 |
| 订单号是 `-`/`--`/`/`/`N/A`/`无` 等占位符 | 按「无订单号」处理并给出警告，不参与自动去重 |

语义元组（唯一、稳定、金额先规范化）：`provider/account/nativeId/type/direction/金额(去尾零)/币种/时间/状态`，
拼接时对 `\`、`|`、`U+001F` 转义，避免歧义。

`normalized_events.eventFingerprint` 唯一索引继续兜底：新指纹前缀为 `N2|`（含完整元组）；
无订单号使用 `R2`，与 v0.1 的 `R` 逻辑行号隔离；旧事件通过同文档语义多重集匹配，旧指纹不改写。

## 3. 数据模型变化（Room v1 → v2，非破坏性）

新增 `import_attempts`（导入审计）：`attemptId, providerId, accountId, fileName, format, sha256, localPath,
status, createdAtEpochMs, updatedAtEpochMs, encoding, delimiterLabel, headerRowIndex, rawRowCount,
parsedCount, invalidCount, duplicateInFileCount, duplicateExistingCount, crossFileCandidateCount,
committedEventCount, warningsText, errorMessage, documentId`，索引 `createdAtEpochMs`、`(providerId, accountId)`。

`source_documents`：唯一索引从 `sha256` 改为 `(providerId, accountId, sha256)`（同一文件可在不同平台/账户各存一份）。

`normalized_events`：新增 `documentId`、`sourceRowNumber`、`importAttemptId` 与 `(providerId, accountId, nativeId)` 索引。

`raw_records`：新增 `parseStatus`（`PARSED`/`INVALID`/`DUPLICATE`/`FOOTER`）与 `parserVersion`。
迁移保留的旧行版本为 1，新原始行为 2；唯一键为 `(documentId, rowIndex, parserVersion)`，
新 `rawId` 也带解析版本，避免新版物理行号占用旧版逻辑行证据。交易详情区分“旧版记录序号”和文件物理行号。

迁移 `MIGRATION_1_2`（`data/FinanceDatabase.kt`）只做加法：

- 建 `import_attempts` 表与索引；
- 替换 `source_documents` 的 sha256 唯一索引；
- `normalized_events` 加列与索引，并用既有 `raw_records.rawId` 把 `documentId/sourceRowNumber` 补回到旧事件；
- `raw_records` 加 `parseStatus TEXT NOT NULL DEFAULT 'PARSED'` 和 `parserVersion INTEGER NOT NULL DEFAULT 1`，
  替换唯一索引，使新旧行号可并存；Kotlin 新记录默认版本为 2。

不重写任何既有行、既有 `documentId`、既有 `eventFingerprint`；没有 `fallbackToDestructiveMigration`。
Schema 现已导出到 `app/schemas/com.relos.personalfinance.data.FinanceDatabase/2.json`。

### v1 行号的历史局限（重要）

v0.1 的 `StatementParser.parseDelimited` 用 `text.lineSequence().filter { it.isNotBlank() }`，
因此旧的 `sourceRowNumber` 是**去掉空行后的序号**；v0.2 改为真实物理行号（XLSX 用 `row/@r`）。
所以同一份含空行的文件升级后重导时，旧逻辑行号 2 可能对应新物理行号 3。
若两版共用身份空间，物理行 3 还可能错误命中旧版另一笔逻辑行 3。最终验收已用回归测试复现该问题，
通过 `R2` 指纹和原始行版本隔离修复。

兼容办法：对**旧事件**（迁移后 `importAttemptId` 仍为 NULL、`nativeId` 为空、同一 `documentId`）
按语义元组做**多重集**匹配，逐条消费旧事件。数量必须守恒：

- 旧库 2 条同金额、文件 2 条 → 跳过 2 条，不新增；
- 旧库 1 条同金额、文件 2 条 → 跳过 1 条、新增 1 条（不会整类跳过）。

`MigrationTest.legacyUnnumberedRowsWithBlankLinesStayIdempotent` 与
`MigrationTest.legacyMultisetMatchingPreservesRowMultiplicity` 覆盖这两条。
另有不同金额交易错位匹配、新恢复行的指纹及原始行冲突用例，验证新版不会消费错误旧交易或覆盖旧证据。
稀疏 XLSX 的新行号有解析器测试；从真实 v1 XLSX 库迁移重导仍缺专项样本验证。

## 4. 解析器行为（保守优先）

- CSV/TSV 用真正的记录扫描（`DelimitedScanner`）：引号内逗号、`""` 转义、CRLF/LF/CR、引号内换行都正确；
  行号始终指向记录起始物理行；**EOF 时仍未闭合的引号直接报错**，不会把后续记录吞成一行。
- 编码：UTF-8（含 BOM，严格解码）→ GB18030 → UTF-16，都失败则明确报错。
- 金额：`BigDecimal`，整串必须匹配「普通数字」或「千分位数字」（仅容忍 `¥/￥` 前缀、空格、结尾「元」），
  畸形金额（`约12元`、`12.5.6`）不会硬抽数字；落库至少 2 位小数，不丢原始精度。
- 借方/贷方两列：一列非空但金额畸形时整行判为无效，**不会**当成 0 与另一列相减。
- 日期：`LocalDate` 校验（`2026-02-31` 会被拒绝），不合法时保留原文并标记 `NEEDS_REVIEW`。
- 方向无法判断 → `NEEDS_REVIEW` + 警告。
- 币种：有币种列时只接受可识别取值（CNY/USD/HKD/EUR/JPY/GBP/SGD/CAD/AUD 及常见别名，其他 3 位代码原样保留）；
  无法识别时保留原始币种并标记 `NEEDS_REVIEW`，**不会**默认成人民币；无币种列时按 CNY 处理（PoC 假设）。
- 页脚/说明行（单列且含 `-----`、`共`、`导出时间`、`本账单`、`仅供参考` 等）保留为原始行，不生成事件。
- 所有表头之后的非空行都写入 `raw_records`（含重复行、无效行、页脚行），并显式统计跳过数量。
- 上限：单文件 16 MiB、单文件 10 万条记录、XLSX 解压总量 64 MiB / 单条目 32 MiB / 64 个条目 / 20 万行 / 256 列，
  超限给出明确中文错误。文本解析目前会把记录保留在内存中，峰值内存和低内存手机表现尚未实测；
  这些上限不构成内存占用保证，流式解析列为后续改进项。
- PDF / 旧版 `.xls` / ZIP（含加密 ZIP）仍为「保存原始文件 + 明确不支持提示 + `FAILED` 审计」。

## 5. UI

三个中文页签：

- **导入**：平台选择 → 选择文件 → 预览卡片（文件名、编码、分隔符、表头行、原始行/可解析/无效/文件内重复/
  账本已存在/待复核计数、警告、前 20 条样本）→ 确认 / 取消；预览期间锁定平台切换与重复点击。
- **交易明细**：按时间倒序显示候选事件（平台、时间、方向、金额+币种、状态、待复核标记），点开展示
  事件类型、订单号、质量标记、源文档 ID、文件 SHA-256、原始行号。列表上限 200 条并在界面上写明。
- **导入历史**：所有导入尝试（待确认/已完成/失败/已取消）、时间、文件名、各项计数、失败原因、SHA-256、
  原始文件路径与警告；列表上限 100 条并写明。启动后从数据库 Flow 恢复，进程重启仍在。

帮助区明确写出：支付宝/招商银行文件导入已用合成样本本地测试、真实账单与真机待验证；官方账户 API 未接入未验证；
不保存密码；不做合计/余额对账；PoC 每个平台只有一个默认导入账户。

## 6. 调试演示模式（仅 Debug）

- `DemoRepository` 使用独立数据库 `demo_finance_hub.db` 与独立目录 `filesDir/demo_source_documents/`，
  与真实账本 `finance_hub.db` 完全隔离；入口只在 `BuildConfig.DEBUG` 显示，并在运行时再次校验。
- 素材：`app/src/debug/assets/demo/` 下 4 个合成 CSV（只在 Debug 变体打包，Release 不含演示素材）（支付宝 2 个含重叠订单/退款变体/无效金额/无效日期/页脚，
  招商银行 2 个含无流水号候选/外币/畸形金额/空币种）+ 1 个不支持的 PDF。
- 所有商户与订单号都带「（虚构）」或 `DEMO-` 前缀；演示事件不会进入真实账本（`DemoModeTest` 断言主库为 0）。
- 三个页面共用固定的虚构数据标识；演示模式禁止导入个人文件，待确认的个人预览也不能切入演示。
  数据快照携带模式，切换过程中屏蔽另一模式的缓存；这部分完成编译和代码复核，尚无 Compose 交互测试。

## 7. 本机测试（真实 SQLite，Robolectric API 34）

命令：`.\gradlew.bat testDebugUnitTest assembleDebug lintDebug --no-daemon --console=plain`

| 测试类 | 用例数 | 覆盖 |
|---|---|---|
| `StatementParserTest` | 25 | 原有 13 条 + 多行/CRLF 行号、未闭合引号、畸形金额、同订单退款与状态变体、页脚、无效日期、未知方向、外币/未知币种、占位符订单号、借方畸形、超大文件、XLSX 稀疏行号与列上限 |
| `ImportRepositoryTest` | 20 | 预览不写库、取消不写库、确认幂等、二次确认不双写、重叠导出幂等、平台隔离、退款/状态变体、旧事件同步标记复核、跨文件无订单号候选（12.50 vs 12.5）、PDF 失败审计、0 有效事件不可确认、原件被改/截断/删除、事务回滚、超大输入、读取失败审计、原始行溯源、库重建后数据与失败审计仍在 |
| `MigrationTest` | 6 | 手写 v1 库迁移保留旧行/哈希/指纹、来源补回、新唯一键、重导幂等、同号变体标复核、多重集数量守恒、不同金额行错位不误匹配、新旧原始行证据隔离 |
| `DemoModeTest` | 1 | 演示库隔离（主库 0 条）、失败审计、重复进入不重复导入 |

合计 **52** 个 JVM 用例全部通过，最终检查与 APK 哈希见产物库中的 `docs/verification_v02.md`。

## 8. 明确未验证 / 不支持

- `NEEDS_DEVICE_TEST`：任何真机安装、启动、SAF 选择器、Compose 交互、屏幕阅读与旋转恢复；
- `NEEDS_DEVICE_TEST`：支付宝/招商银行**真实导出文件**的表头变体、真实 GB18030 导出、真实 XLSX 版式、PDF 版式；
- `NEEDS_DEVICE_TEST`：招商银行/支付宝官方账户 API、授权、分页与撤销（当前未接入，UI 明确写出）；
- `UNSUPPORTED`：PDF、旧版 `.xls`、ZIP/加密 ZIP 解析，复式记账、余额对账、跨平台消费匹配、多账户/多币种汇总；
- `UNSUPPORTED`：任何合计、收益或「完整历史」承诺；导入结果一律是候选事件。

## 9. 真机阶段清单（后续）

1. 用官方渠道导出 1 份支付宝 CSV、1 份招商银行 CSV/XLSX（真实数据，勿提交到仓库）。
2. 真机安装 `app-debug.apk`，验证 SAF 选择器能取到 `DISPLAY_NAME`、重启后 URI 仍可读。
3. 验证预览计数与真实文件行数一致；无效行/页脚行提示符合实际格式。
4. 确认导入后核对交易明细的来源文件/行号是否可追溯到原文件对应行。
5. 取消一次导入，确认「导入历史」保留 `已取消` 且账本无新增。
6. 导入同一文件两次，确认事件数不变；再导入有重叠日期的第二份文件，确认重叠订单不重复。
7. 用真实退款/关闭交易检查 `待复核` 标记与两行都保留。
8. 检查旋转/后台杀进程后，预览与历史能否正确恢复（预览态允许丢失，审计必须保留）。
