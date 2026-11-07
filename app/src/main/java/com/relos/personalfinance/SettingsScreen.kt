package com.relos.personalfinance

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.relos.personalfinance.data.DefaultLedgerRules
import com.relos.personalfinance.data.EmailAccountEntity
import com.relos.personalfinance.data.LedgerOverview
import com.relos.personalfinance.data.RefundDataAudit
import com.relos.personalfinance.data.RefundRowDiagnosis
import com.relos.personalfinance.data.ledger.LedgerDiagnosticsSnapshot

/**
 * v0.13.18：设置页。
 *
 * 这里收拢的都是**低频但必须存在**的入口：外观、数据维护与诊断、退款数据自检、
 * 账本概况、查单笔记录、无效交易清单、支持与说明。
 *
 * 搬家的理由（对应的原始问题）：
 * - 「查单笔 / 自检 / 账本概况」原来挤在「整理 → 退款匹配」的列表顶部，每次想找一笔退款
 *   都要先划过几百字的排障说明，主流程（匹配退款）被工具淹了；
 * - 「外观 / 数据维护 / 支持说明」原来挤在「导入」页底部，导入页的主任务是把文件导进来；
 * - 演示模式对真实用户没有意义，已整体删除。
 */
@Composable
internal fun SettingsScreen(
    themeMode: ThemeMode = ThemeMode.SYSTEM,
    onThemeMode: (ThemeMode) -> Unit = {},
    onOpenMaintenance: () -> Unit = {},
    invalidCount: Int = 0,
    onOpenInvalidTransactions: () -> Unit = {},
    overview: LedgerOverview? = null,
    onLoadOverview: () -> Unit = {},
    audit: RefundDataAudit? = null,
    auditing: Boolean = false,
    auditError: String? = null,
    onAudit: () -> Unit = {},
    diagnosis: List<RefundRowDiagnosis> = emptyList(),
    onDiagnose: (String) -> Unit = {},
    merchantCategoryLearning: Boolean = true,
    merchantCategoryRuleCount: Int = 0,
    onMerchantCategoryLearning: (Boolean) -> Unit = {},
    ledgerDiagnostics: LedgerDiagnosticsSnapshot? = null,
    onLoadLedgerDiagnostics: () -> Unit = {},
    onOpenLedgerWorkbench: () -> Unit = {},
    /**
     * 规格 §4.2「只读诊断导出 JSON」。
     *
     * 刻意**没有**默认值：业务回调给 `{}` 会让按钮点了没反应却看不出来，
     * 调用方必须显式接上（`MainActivity` → `MainViewModel.exportSourceProvenanceDiagnostics`）。
     */
    onExportSourceProvenance: () -> Unit,
    /** 规格 §4.2：最近一次只读诊断导出的可查看结果（null = 本次还没导出）。 */
    provenanceExport: ProvenanceExport? = null,
    emailAccounts: List<EmailAccountEntity> = emptyList(),
    emailBusy: Boolean = false,
    emailNotice: String? = null,
    onOpenEmailEditor: () -> Unit = {},
    onResendEmailVerification: (String) -> Unit = {},
    onCheckEmailVerification: (String) -> Unit = {},
    onVerifyEmailCode: (String, String) -> Unit = { _, _ -> },
    onSyncEmailNow: () -> Unit = {},
    onSetEmailEnabled: (String, Boolean) -> Unit = { _, _ -> },
    onEditEmail: (String) -> Unit = {},
    onDeleteEmailAccount: (String) -> Unit = {},
) {
    var diagnosisQuery by rememberSaveable { mutableStateOf("") }
    Column(
        Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(horizontal = 20.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        Spacer(Modifier.height(6.dp))
        Text("设置", style = MaterialTheme.typography.headlineSmall)
        Text(
            "外观、数据诊断与说明。这里的操作都不会删除交易，也不会改动原始账单字段。",
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )

        SettingsCard {
            Text("外观", style = MaterialTheme.typography.titleMedium)
            // 审计 U-03：主题可在 App 内选择，不再只能跟随系统。
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                ThemeMode.entries.forEach { mode ->
                    ProtoChip(
                        selected = themeMode == mode,
                        onClick = { onThemeMode(mode) },
                        label = { Text(mode.label, maxLines = 1, overflow = TextOverflow.Ellipsis) },
                        modifier = Modifier.weight(1f).testTag("theme-mode-${mode.name}"),
                    )
                }
            }
            Text(
                "只影响界面配色，不改动任何账本数据。",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }

        EmailAccountsCard(
            accounts = emailAccounts,
            busy = emailBusy,
            notice = emailNotice,
            onAdd = onOpenEmailEditor,
            onResendVerification = onResendEmailVerification,
            onCheckVerification = onCheckEmailVerification,
            onVerifyCode = onVerifyEmailCode,
            onSyncNow = onSyncEmailNow,
            onSetEnabled = onSetEmailEnabled,
            onEdit = onEditEmail,
            onDelete = onDeleteEmailAccount,
        )

        SettingsCard {
            Text("账本口径", style = MaterialTheme.typography.titleMedium)
            Text(
                "外部系统的消费都算支出；花呗这类额度消费在支付宝里已经记过一次支出，" +
                    "之后的还款不再算支出。",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            DefaultLedgerRules.summaryLines.forEach { line ->
                Text(
                    line,
                    style = MaterialTheme.typography.bodySmall,
                    modifier = Modifier.testTag("settings-rule-line"),
                )
            }
            Text(
                "这些是默认值，不是硬编码 —— 在「自动分类规则」里可以逐条改、关、加，或一键恢复默认。",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
            // v0.13.29：用户要求「按商户记住规则，而且默认开启」。
            // v0.16.2：只有把「应用范围」选成「同商户全部交易」时才记住，单笔修改不写规则。
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text("按商户记住分类", style = MaterialTheme.typography.titleSmall)
                    Text(
                        "在改分类时把「应用范围」选成「同商户全部交易」，这个商户才会被记住，" +
                            "以后导入的新交易自动用这个分类；只改一笔不会记住。",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                Switch(
                    checked = merchantCategoryLearning,
                    onCheckedChange = onMerchantCategoryLearning,
                    modifier = Modifier.testTag("settings-merchant-category-learning"),
                )
            }
            Text(
                if (merchantCategoryLearning) {
                    "已记住 $merchantCategoryRuleCount 个商户的分类。"
                } else {
                    "已关闭：选「同商户全部交易」只改现有记录，不会记住以后。已记住的 $merchantCategoryRuleCount 条仍保留。"
                },
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.testTag("settings-merchant-category-summary"),
            )
        }

        SettingsCard {
            Text("无效交易", style = MaterialTheme.typography.titleMedium)
            Text(
                "状态是「交易关闭 / 取消 / 失败」且没有匹配到退款的记录，会被标为无效交易、不计入收支。" +
                    "判断错了可以进清单逐笔恢复。",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Text(
                if (invalidCount > 0) "当前有 $invalidCount 笔已标为无效。" else "当前没有被标为无效的交易。",
                style = MaterialTheme.typography.bodyMedium,
                modifier = Modifier.testTag("settings-invalid-count"),
            )
            PButtonSecondary(
                onClick = onOpenInvalidTransactions,
                modifier = Modifier.fillMaxWidth().testTag("settings-open-invalid"),
            ) {
                Text("查看全部无效交易")
            }
        }

        SettingsCard {
            Text("数据维护与诊断", style = MaterialTheme.typography.titleMedium)
            // 审计 U-16 / L-04：年份修复、交易说明补全这类技术动作归到次级入口，
            // 结果在面板里保留记录，账单页不再常驻长段横幅。
            Text(
                "补全交易说明、复查招行信用卡年份、修复收支方向；只补全和修复，不删除交易。",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            PButtonSecondary(
                onClick = onOpenMaintenance,
                modifier = Modifier.fillMaxWidth().testTag("open-maintenance"),
            ) {
                Text("打开数据维护与诊断")
            }
            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
            Text("账本概况", style = MaterialTheme.typography.titleSmall)
            Text(
                "先确认这笔交易到底有没有导进来：按月列出库里实际有多少笔，" +
                    "某个月显示「没有记录」就说明那份账单没导入成功。只读。",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            if (overview != null) {
                Text(
                    overview.summary(),
                    style = MaterialTheme.typography.bodyMedium,
                    modifier = Modifier.testTag("refund-overview-summary"),
                )
                overview.byProvider.entries.sortedBy { it.key }.forEach { (provider, count) ->
                    Text(
                        "· $provider  $count 笔",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                overview.monthLines().forEach { line ->
                    Text(
                        line,
                        style = MaterialTheme.typography.bodySmall,
                        color = if (line.contains("没有记录")) {
                            MaterialTheme.colorScheme.error
                        } else {
                            MaterialTheme.colorScheme.onSurfaceVariant
                        },
                        modifier = Modifier.testTag("refund-overview-month"),
                    )
                }
            }
            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
            Text("账务 v2 / 证据分配", style = MaterialTheme.typography.titleSmall)
            Text(
                "账户、覆盖区间、经济事件和 N:M 分配使用独立的可审计表。下面的统计是只读诊断，" +
                    "不会自动回填、删除或改写旧账；确认分配仍需在事务校验通过后提交。",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            ledgerDiagnostics?.let { snapshot ->
                Text(
                    "账户 ${snapshot.accountCount} · 覆盖 ${snapshot.coverageCount} · 经济事件 ${snapshot.economicEventCount}",
                    style = MaterialTheme.typography.bodyMedium,
                    modifier = Modifier.testTag("ledger-v2-counts"),
                )
                Text(
                    "来源分配 ${snapshot.recordAllocationCount} · 退款分配 ${snapshot.refundAllocationCount} · " +
                        "转账腿 ${snapshot.transferLegCount} · 操作 ${snapshot.operationCount}",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            PButtonSecondary(
                onClick = onLoadLedgerDiagnostics,
                modifier = Modifier.fillMaxWidth().testTag("ledger-v2-diagnostics-run"),
            ) {
                Text(if (ledgerDiagnostics == null) "读取账务模型状态" else "重新读取账务模型状态")
            }
            PButtonSecondary(
                onClick = onOpenLedgerWorkbench,
                modifier = Modifier.fillMaxWidth().testTag("open-ledger-workbench"),
            ) {
                Text("打开账务工作台")
            }
            PButtonSecondary(
                onClick = onLoadOverview,
                modifier = Modifier.fillMaxWidth().testTag("refund-overview-run"),
            ) {
                Text(if (overview == null) "统计账本概况" else "重新统计账本概况")
            }
            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
            Text("退款数据自检", style = MaterialTheme.typography.titleSmall)
            Text(
                "重新导入不会修正已有记录的字段（同一订单号的行会被直接跳过），" +
                    "所以刷不出来时要先分清是数据问题还是只是没跑匹配。自检只读，不改任何数据。",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            if (audit != null) {
                Text(
                    audit.summary(),
                    style = MaterialTheme.typography.bodyMedium,
                    color = when {
                        !audit.isHealthy -> MaterialTheme.colorScheme.error
                        audit.hasMatchRisk -> MaterialTheme.colorScheme.onSurface
                        else -> MaterialTheme.colorScheme.primary
                    },
                    modifier = Modifier.testTag("refund-audit-summary"),
                )
                Text(
                    "退款 ${audit.refundRowCount} 笔 · 已关联 ${audit.linkedRefundCount} 笔 · " +
                        "可配未关联 ${audit.matchableButUnlinked} 笔 · 方向未知 ${audit.unknownDirectionCount} 笔 · " +
                        "无订单号 ${audit.rootlessCount} 笔",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.testTag("refund-audit-detail"),
                )
                if (audit.matchableButUnlinked > 0) {
                    Text(
                        "这些退款能对上原消费但还没关联 —— 去「整理 → 退款匹配」点「自动匹配退款并清理无效订单」，不需要重新导入。",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.primary,
                    )
                }
                if (audit.hasMatchRisk) {
                    Text(
                        "其中 ${audit.rootlessUnlinkedCount} 笔既没有订单号、也还没关联。没有订单号时只能靠店名和金额，" +
                            "对不上的话可以在退款匹配页的「未匹配退款」里手动确认。",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                if (audit.unknownDirectionCount > 0) {
                    Text(
                        "「方向未知」的退款不会出现在收入或支出任何一栏里，等于在列表里隐身。" +
                            "如果你确定账单里是「退款成功」，这是旧版本写坏的数据，需要删掉该账单的记录后重新导入。",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error,
                    )
                }
                if (audit.orphanRefundSamples.isNotEmpty()) {
                    Text("可配对但未关联的样例：", style = MaterialTheme.typography.labelMedium)
                    audit.orphanRefundSamples.take(5).forEach { sample ->
                        Text(
                            "· ${sample.occurredAtText} · ${sample.amountDecimal} · ${sample.merchant.ifBlank { "（无商户）" }}",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
            }
            auditError?.let { message ->
                Text(message, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
            }
            PButtonSecondary(
                onClick = onAudit,
                enabled = !auditing,
                modifier = Modifier.fillMaxWidth().testTag("refund-audit-run"),
            ) {
                Text(
                    when {
                        auditing -> "正在自检…"
                        audit == null -> "运行退款数据自检"
                        else -> "重新自检"
                    },
                )
            }
            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
            Text("查单笔记录", style = MaterialTheme.typography.titleSmall)
            Text(
                "输入金额（如 996）、商户名或订单号片段，看它在库里到底被写成了什么。",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            ProtoTextField(
                value = diagnosisQuery,
                onValueChange = { diagnosisQuery = it; onDiagnose(it) },
                modifier = Modifier.fillMaxWidth().testTag("refund-diagnose-field"),
                label = { Text("金额 / 商户 / 订单号") },
                singleLine = true,
            )
            diagnosis.forEach { row ->
                Surface(
                    shape = RoundedCornerShape(12.dp),
                    color = MaterialTheme.colorScheme.surfaceVariant,
                ) {
                    Column(
                        Modifier.fillMaxWidth().padding(12.dp),
                        verticalArrangement = Arrangement.spacedBy(4.dp),
                    ) {
                        Text(
                            "${row.occurredAtText} · ¥${row.amountDecimal} · ${row.direction} · ${row.status}",
                            style = MaterialTheme.typography.bodyMedium,
                            modifier = Modifier.testTag("refund-diagnose-row:${row.eventId}"),
                        )
                        Text(
                            row.merchant.ifBlank { "（无商户）" } + " · " + row.eventType + " · " + row.quality,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        Text(
                            "订单号 ${row.nativeId ?: "（空）"}",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        Text(
                            row.verdict(),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurface,
                        )
                        if (row.sameRootVerdicts.isNotEmpty()) {
                            row.sameRootVerdicts.forEach { line ->
                                Text(
                                    "同订单号：$line",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.primary,
                                    modifier = Modifier.testTag("refund-diagnose-sibling:${row.eventId}"),
                                )
                            }
                        } else if (row.sameRootRows.isEmpty() && row.orderRoot.isNotEmpty()) {
                            Text(
                                "同订单号：库里没有其它行用订单号 ${row.orderRoot} —— " +
                                    "原消费那行要么没订单号、要么订单号被写成了别的值。",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.error,
                            )
                        }
                        if (row.paymentBlockReason != null) {
                            Text(
                                "当原单被挡住：${row.paymentBlockReason}",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.error,
                            )
                        }
                    }
                }
            }
            if (diagnosisQuery.isNotBlank() && diagnosis.isEmpty()) {
                Text(
                    "库里没有金额/商户/订单号包含「$diagnosisQuery」的记录 —— 可能这笔根本没入库。",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.error,
                )
            }
            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
            Text("只读源记录溯源", style = MaterialTheme.typography.titleSmall)
            Text(
                "导出当前月（没有筛选时取最近 200 条）每条记录的原始证据：源文件、文件哈希、原始行号、" +
                    "解析器版本、指纹、双向关联、被拒原因和实际计入的金额。",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Text(
                "卡号和订单号默认只留后四位，文件哈希只留前 12 位；文件只写到本机缓存目录，不上传任何服务器。",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            // 规格 §4.2：只读导出。没有这一步，就无法证明「两条记录是不是同一张 PDF 的同一物理行」。
            PButtonSecondary(
                onClick = onExportSourceProvenance,
                modifier = Modifier.fillMaxWidth().testTag("diagnostics-export-provenance"),
            ) {
                Text("导出只读诊断 JSON")
            }
            // 规格 §4.2：导出结果必须用户能拿到 —— 应用没有 FileProvider，
            // 因此这里直接把路径与内容摊开，并提供「复制内容 / 复制路径」。
            provenanceExport?.let { export ->
                HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                Text(
                    "已导出 ${export.count} 条（脱敏，未上传任何服务器）",
                    style = MaterialTheme.typography.labelMedium,
                    modifier = Modifier.testTag("diagnostics-provenance-count"),
                )
                Text(
                    export.path,
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.testTag("diagnostics-provenance-path"),
                )
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    val clipboard = LocalClipboardManager.current
                    PButtonSecondary(
                        onClick = { clipboard.setText(AnnotatedString(export.payload)) },
                        modifier = Modifier.weight(1f).testTag("diagnostics-provenance-copy"),
                    ) { Text("复制内容") }
                    PButtonSecondary(
                        onClick = { clipboard.setText(AnnotatedString(export.path)) },
                        modifier = Modifier.weight(1f).testTag("diagnostics-provenance-copy-path"),
                    ) { Text("复制路径") }
                }
                var expanded by rememberSaveable { mutableStateOf(false) }
                TextButton(
                    onClick = { expanded = !expanded },
                    modifier = Modifier.testTag("diagnostics-provenance-toggle"),
                ) { Text(if (expanded) "收起内容" else "查看内容") }
                if (expanded) {
                    Text(
                        export.payload,
                        style = MaterialTheme.typography.labelSmall,
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(max = 240.dp)
                            .verticalScroll(rememberScrollState())
                            .testTag("diagnostics-provenance-content"),
                    )
                }
            }
        }

        SettingsCard {
            Text("支持与说明", style = MaterialTheme.typography.titleMedium)
            Text(
                "支持 CSV / TSV / XLSX，以及招行六列文字流水 PDF。扫描图片、其他 PDF 版式和旧版 XLS 暂不支持；加密 ZIP 请先在手机上解压。",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Text(
                "当前通过文件导入，账户 API 尚未接入。微信 XLSX 已有用户导入反馈；不同平台和版本的实际格式仍需逐项核对。",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
            // 审计 §10「构建版本可查」：versionCode + versionName + commit SHA 三者都在，
            // 用户报问题时可以直接照抄这一行，与 APK 产物对得上。
            Text(
                "版本 v${BuildConfig.VERSION_NAME}（${BuildConfig.VERSION_CODE}） · 构建 ${BuildConfig.GIT_SHA}",
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.testTag("settings-build-version"),
            )
        }
        Spacer(Modifier.height(12.dp))
    }
}

@Composable
private fun SettingsCard(content: @Composable androidx.compose.foundation.layout.ColumnScope.() -> Unit) =
    ContentCard(content = content)
