# Ledger UI redesign · 2026-12

本记录对应 `flow-ui-architect` BUILD 流程。范围是全局 Compose 视觉与导航壳层，保留现有账单、导入、整理、统计、记录、设置的数据与操作行为。

## Step ledger

| Step | Artifact and decision | Status |
| --- | --- | --- |
| 0 | USER：要求基于功能重做 app UI，不参考现有视觉；REPO：Android Compose + Material 3，功能入口集中在 `MainViewModel`；EVIDENCE：`FinanceTab`、各 Screen、现有 UI 测试；ASSUMPTION：使用手机竖屏为主，平板/宽屏沿用同一信息层级。 | DONE |
| 1 | Function inventory and relationship graph below. Canonical owners remain `TransactionsScreen` for ledger inspection, `ImportTab` for file intake, `HistoryTab` for attempts, `OrganizeScreen` for matching, `StatisticsScreen` for analysis, `SettingsScreen` for maintenance and appearance. | DONE |
| 2 | Dominant intent is Operate + Understand. Success is locating the current cash-flow scope, inspecting a transaction, importing a bill with clear outcome, or resolving an attention item without losing filters or return context. | DONE |
| 3 | Red Routes: import → preview → confirm → history; ledger → inspect → edit/category or visibility → return; organize → candidate → confirm/manual match → next item; statistics → drill down → ledger with preserved scope; settings → maintenance/diagnosis → recovery. | DONE |
| 4 | Page blueprint keeps six top-level destinations and turns each into a task surface. No new business page was added. Shared shell owns title rhythm, bottom navigation, status badges and spacing. | DONE |
| 5 | Visual Context Profile, candidate comparison, Visual Grammar Contract and image chain recorded below. V0 concept, V1 structure, V2 realism generated and reviewed. `reference_status: APPROVED`, `approved_version: V2`, `approval_by: agent_after_review`. | DONE |
| 6 | Mobile skeleton is compact top context → summary evidence → filters → primary list → inline status → bottom navigation. Summary collapses on scroll, list owns vertical scroll, sheets own local scroll, state restores per tab. | DONE |
| 7 | Chosen pattern is a mobile asymmetric workbench with a hairline ledger list. Primary action is context-specific import or resolve. Secondary maintenance actions remain in their canonical pages. | DONE |
| 8 | P/K/D/C/W/E/M: preserve filters, sort, selection, scroll, drafts and return tab. Inline row actions reduce context switches. Confirmations remain for destructive import deletion and rule replacement. | DONE |
| 9 | Scheme A keeps the exact source tokens. Deep ink and navy supply contrast. Shared type tiers are 32/24/16/14/12sp. The ledger display amount uses tabular figures. Status is carried by text alongside shape or color. | DONE |
| 10 | Engineering blueprint below. The app shell owns insets, and the ledger caps its expanded header to preserve list space. Native sheets scroll independently. Ledger titles show up to two lines and expose the full value through transaction details. | DONE |
| 11 | 已比对 V2 与 Compose 实机渲染。验收发现并修正了字体轴、全量统计日期、明细首屏空间和热力图区格命中。主要交互和测试边界见下文。 | DONE |
| 12 | 设计记录、生成参考图、原生截图和 Debug APK 均有独立路径。 | DONE |

## Function and relationship model

| ID | Function | Entry / output | Key relationships |
| --- | --- | --- | --- |
| F1 | Inspect ledger | filters, search, visibility rules → scoped transactions and summary | shared-state with F2/F4/F5; contextual-shortcut from F6 |
| F2 | Inspect and edit transaction | row → details, category, split, transfer, explanation | requires F1; recovery by sheet close/undo; sequence to F3 |
| F3 | Import bill | provider/file/folder → preview, commit result, warning/error | alternative file/folder paths; sequence to F4; destructive-impact on delete |
| F4 | Review import history | attempt → detail, retry/delete scope | requires F3; recovery via explicit delete preview |
| F5 | Reconcile and organize | candidate → confirm, unlink, manual match | parallel same-transaction/refund queues; recovery by unlink |
| F6 | Analyze statistics | range/group/filter → chart and drill-down | contextual-shortcut to F1 with preserved filters |
| F7 | Maintain app | theme, diagnostics, email, rules → saved settings or repair result | low-frequency owner in settings; recovery via undo/reset |

Typed edges: F3 → F4 `sequence`; F1 → F2 `sequence`; F5 `parallel`; F6 → F1 `contextual-shortcut`; F7 → F1 `contextual-shortcut`; F2/F3/F4/F5/F7 `recovery`; F3/F4 `destructive-impact` for deletion.

## Visual direction decision

| Candidate | Fit | Rejected reason |
| --- | --- | --- |
| Scheme A · Grey Moonlight + S1 narrow rail/asymmetric workbench + G1 Swiss hairline | Best fit for high-frequency, high-trust, low-noise finance inspection. Exact tokens `#e2e2e9`, `#bad3ef`, `#c5c3cc`, `#aeb1c9`. | Selected |
| Scheme B · Pastel Vainny + soft tonal blocks | Friendly and expressive, but pink/cream emphasis competes with financial status and exception reading during long sessions. | Rejected for material comprehension risk |
| Scheme C · White and Soft Blue + editorial reading | Calm and bright, but its paper-like hierarchy under-emphasizes repeated operational triage and exception states. | Rejected for task-fit risk |

视觉契约采用 Noto Sans SC、32/24/16/14/12sp 共享字号、账本金额等宽数字、Compose 细分割线和 6/12/16dp 容器圆角。主操作用 `#21436b`，正文用 `#1b202c`。四个偏好色分别用于选择、分区、分割和辅助表面。失败状态由文字和独立的红色语义表达。深色模式使用低亮度石板画布、浅蓝主操作和明亮正文。

参考图存放在项目产物库的 `.oil-ui/finance-ui-redesign/moonlight/references/`。

| 版本 | 生成输入 | 审查与取舍 |
| --- | --- | --- |
| V0 | 从零生成。以 Grey Moonlight、细线账页、净额与明细为视觉主轴，用中文商户和收支样例。 | 金额和行分割清楚。图中误增首页、账户和更多入口，常规行状态也太重。保留净额主轴和细分隔线。 |
| V1 | 以 V0 为参考，调整导航、首屏密度和异常反馈。 | 校正为账单、统计、整理、导入、记录和设置。常规行减去重复状态。导入错误和重试回到导入任务及历史。 |
| V2 | 以 V1 为参考，检查超长中文商户、超大金额、未分类、筛选空态、部分加载与窄屏。 | 保留冷灰结构、分组边界和金额柱。图中的空态和满列表用来对照两种场景。实现按实际数据各自呈现。设计稿的样例名称和日均支出字段属于构图示例。 |

参考图门禁由代理审查通过，批准版本 V2。删除纯装饰后层级仍成立。替换示例商户后，摘要、时间、来源和金额仍能指导操作。同一币种可得净额，原币多币种逐行显示，缺少汇率时标出部分折算。图片中的状态、数字和字号由原生运行时另行验证。

## Page blueprint and spatial contract

| Page | Focal point | Always visible | Contextual / local | Responsive transform |
| --- | --- | --- | --- | --- |
| 账单 | current scope + net flow + transaction list | title, scope, summary, common filters, list | display rules, FX, row sheets | summary compresses, filters move to sheet, list remains single scroll |
| 统计 | compare period/category/source | title, range, totals, main chart | merchant aliases, FX, drill-down | charts stack, labels wrap, drill-down preserves filters |
| 整理 | attention queue | queue counts, current mode, next action | rule config, manual match sheets | candidate cards become single-column queue |
| 导入 | start or resume intake | provider entry, file/folder actions, active preview | guide dialogs, bulk session | actions stack, preview uses full width |
| 记录 | import outcome history | status summary, attempts list | expansion and deletion preview | list stays single scroll, details expand inline |
| 设置 | maintenance and preferences | appearance, email, diagnostics entry points | workbench and rule editors | sections stack and keep focus on active setting |

| 次级工作面 | 对象和首要操作 | 返回与恢复 |
| --- | --- | --- |
| 交易详情、分类与拆分、资金性质 | 当前交易及其来源，修改前能核对金额与作用范围 | 返回保留筛选和位置。编辑失败留在当前面板。诊断规则从详情打开时保留交易引用。 |
| 统计商户配置、折算与日期明细 | 商户归并或当前分析范围，原币金额和折算覆盖率并列 | 关闭折算回到当前统计。下钻携带日期、分类或商户，再返回原图表位置。 |
| 跨源匹配与退款匹配、规则目录与编辑 | 分别核对两端证据，按候选确认。目录和编辑使用各自的功能入口 | 按模式保存列表位置。原关联可在对应记录上解除。自定义规则编辑沿用草稿放弃确认。 |
| 导出指引、目录选择与导入预览 | 按选中平台取文件。批次中显示待确认、跳过和失败数 | 调回系统文件选择时保留平台，预览和待处理批次回到导入页。提交结果回到记录与账单。 |
| 删除预览、邮箱验证与账本诊断 | 删除先看作用范围和条数。邮箱保留验证状态。诊断页面显示当前账本证据 | 失败保留上下文。预览可取消，撤销和恢复沿用各自业务入口。 |

导航常驻于安全区。收支随列表滚动收合，可通过收合按钮或拖柄恢复。搜索、显示规则与更多筛选按需打开，保留选中状态和原明细位置。核对、分类与拆分面板保留当前交易，失败回到原编辑状态。删除确认保留影响范围和两种删除口径。浮层仅在用户主动打开时遮盖底层，常驻控件占用各自布局空间。

## UI engineering blueprint summary

- 布局由原生 `Scaffold` 管理系统栏和底部导航。账单的列表负责主滚动，展开区在矮窗口中限高并可独立滚动，避免汇总和大字体挤掉明细。其余页面用各自的列表或页面滚动，面板和确认弹窗负责自己的正文滚动。商户列加权让位给金额，长名称用两行摘要，详情显示完整值。
- Spacing: parent columns own sibling gaps. Shared tokens are 4/8/12/16/24dp. Empty conditional slots omit their node.
- Overflow: primary labels wrap or use two-line rows. Secondary metadata truncates with a visible details path. Amounts are end-aligned and use tabular numerals.
- Layers: Material bottom sheets and dialogs own top-layer, scrim, Escape/outside-dismiss and focus return. No arbitrary z-index.
- Async: existing loading/error/partial states remain in their canonical owner. Buttons retain disabled states and progress feedback.
- Accessibility: semantic labels remain, focusable controls keep visible focus, status combines text/icon/shape, navigation labels match business functions.
- Responsive: compact phone is the reference. Wide screens keep the same top-to-bottom priority and may expand content width without adding new tasks. IME and safe-area behavior use Compose insets.

## Pre-code deliberation and falsifiers

- Decision: global theme plus shared shell instead of rewriting every feature screen. Evidence: all screens already use MaterialTheme, `LedgerCard`, shared button primitives and `FinanceTab`. Candidate rewrite of each screen would increase regression surface. Simulations cover first use, repeated ledger scanning, interruption/return and empty/error states. Falsifier: a page whose task requires a distinct surface grammar would fail. Verification is post-build screenshot and interaction audit.
- Decision: preserve six bottom destinations rather than collapse into “更多”. Six functions are actual peers in `FinanceTab`, and history/import have attention states. Falsifier: labels become unreadable at narrow width. Verification uses narrow device screenshot and touch targets.
- Decision: flat border-led surfaces rather than elevated cards. Long sessions and dense lists benefit from low resting noise. Falsifier: grouping becomes ambiguous. Verification uses section headings, semantic tint and dividers where needed.

## 实现审查与验证

以 Android 11 模拟器、10 笔合成交易为验证环境，包含两个自然月、超长商户名、百万级收支和一次合成文件导入。测试过程中的 APK、截图、合成账单和脚本保存在项目产物库。

| 观察 | 修复 | 验证 |
| --- | --- | --- |
| 页面使用了 Noto 可变字体的基础轴，所有正文发细，标题和正文权重接近。 | 为常规、中等、半粗、粗体显式提供字重轴。状态栏文字亮暗随 App 主题。 | 核对浅色和深色运行截图，金额与正文层级清楚。 |
| 展开时，规则与筛选各占空间，交易被推到首屏底部。 | 显示规则和更多筛选并入明细工具行，规则打开独立滚动面板。用实际文字占宽选择净额与拆项并排或上下排列。 | 合成长商户显示两行摘要，原币金额与详情可达。真实交易触摸、搜索空态、清除和显示规则面板走通。 |
| 全量统计使用空的筛选区间，顶部写成“暂无账单日期”，图表仍有记录。 | 统计范围未限定时，取当前样本的最早和最晚日期，加载与空域单独处理。 | 合成账单顶部显示 2026-11-21 至 2026-12-12。 |
| 热力图相邻小格使用平台默认触摸扩展，点选日期可能落入邻格。 | 网格限制格子的命中范围，增加常规尺寸的按日期入口。 | 触摸 2026-12-12 小格，完成明细下钻并返回同一热力图位置。 |
| 记录删除涉及两个范围。 | 让弹窗正文可滚动，底部取消与确认保留独立位置。 | 打开合成导入任务的删除预览，核对保留交易和原始文件选项并取消。 |
| 在 320dp 宽度和 130% 字号下，退款规则的末项被挤成竖排，明细标题断行。 | 规则按组分行，选项可自动换行。明细标题和操作按可用宽度排列。 | 原生截图确认三个退款选项的文字完整，完成按钮可点击。键盘 Tab 可把焦点移进账单工具区。 |

`assembleDebug`、`lintDebug` 和 12 项汇总收合、分界拖动单元测试通过。Lint 报告为 0 个错误、21 项警告。额外尝试的 47 项 Robolectric 用例在进入页面前被 `FinanceApplication` 的 WorkManager 初始化异常阻断。原生模拟器走查覆盖六个主页面、合成账单批量导入、查看交易详情、搜索和清除、显示规则、热力图下钻与返回、删除预览与取消。

校验的浅色正文、辅助文字、选中态和主按钮对比度分别为 14.94、6.79、10.59、10.10 比 1。深色正文、辅助文字和主按钮分别为 13.16、8.60、10.59 比 1。对比度为色值计算，范围为这些实际前景和背景组合。

相关设计参考包括功能与任务建模、页面边界、视觉方向与个人配色、图像迭代、空间可见性、响应式和浮层、排版与视觉舒适度、工程蓝图及可观察验收。条件分支应用了输入披露、信息真实性、批量操作和长任务反馈。技术验证采用原生 Android 的截图与可访问性节点。浏览器平台检查不适用于 Compose 界面。

代码落点为 `FinanceTheme.kt` 和 `ProtoComponents.kt` 的共享视觉组件，`MainActivity.kt` 的导航与导入，`TransactionScreen.kt` 和 `TransferControls.kt` 的账单与口径，`StatisticsScreen.kt` 的统计与下钻，`OrganizeScreen.kt` 的匹配工作区，`MainScreens.kt` 的导入记录，以及 `SettingsScreen.kt`、`EmailAccountScreen.kt` 的外观和邮箱信息分组。

调试包位于产物库的 `app/build/outputs/apk/debug/app-debug.apk`。六个入口和交互过程的截图位于 `.oil-ui/finance-ui-redesign/moonlight/runtime/`。验证范围为 Android 11 模拟器的手机竖屏、两套配色、普通字号与窄屏放大字号。真实设备、完整 TalkBack 流程和真实邮箱接入尚未验证。
