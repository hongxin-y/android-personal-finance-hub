package com.relos.personalfinance

import android.net.Uri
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
import androidx.compose.ui.unit.dp
import com.relos.personalfinance.data.DefaultLedgerRules
import com.relos.personalfinance.data.EmailAccountEntity
import com.relos.personalfinance.data.EmailAttachmentImportEntity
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
    onInstallUpdate: () -> Unit,
    themeMode: ThemeMode = ThemeMode.SYSTEM,
    onThemeMode: (ThemeMode) -> Unit = {},
    onOpenMaintenance: () -> Unit = {},
    onOpenDiagnostics: () -> Unit = {},
    invalidCount: Int = 0,
    onOpenInvalidTransactions: () -> Unit = {},
    merchantCategoryLearning: Boolean = true,
    merchantCategoryRuleCount: Int = 0,
    onMerchantCategoryLearning: (Boolean) -> Unit = {},
    emailAccounts: List<EmailAccountEntity> = emptyList(),
    pendingEmailAttachments: List<EmailAttachmentImportEntity> = emptyList(),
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
    onUnlockPendingEmail: (EmailAttachmentImportEntity) -> Unit = {},
    onDismissPendingEmail: (String) -> Unit = {},
    backupState: MainViewModel.BackupUiState = MainViewModel.BackupUiState(),
    onRefreshNasMeta: () -> Unit = {},
    onSaveNasUrl: (String) -> Unit = {},
    onBackupToNas: (String) -> Unit = {},
    onRestoreFromNas: (String) -> Unit = {},
    onExportLocalBackup: (Uri, String) -> Unit = { _, _ -> },
    onRestoreLocalBackup: (Uri, String) -> Unit = { _, _ -> },
    onExportCsv: (Uri) -> Unit = {},
    onConsumeRestoreRestart: () -> Unit = {},
) {
    Column(
        Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(LedgerPagePadding),
        verticalArrangement = Arrangement.spacedBy(LedgerSectionGap),
    ) {
        LedgerHeader("设置")

        SettingsCard {
            Text("外观", style = MaterialTheme.typography.titleMedium)
            // 审计 U-03：主题可在 App 内选择，不再只能跟随系统。
            LedgerSegments {
                ThemeMode.entries.forEach { mode ->
                    LedgerSegment(
                        label = mode.label,
                        selected = themeMode == mode,
                        onClick = { onThemeMode(mode) },
                        modifier = Modifier.testTag("theme-mode-${mode.name}"),
                    )
                }
            }
        }

        AppUpdateCard(onInstallUpdate)

        EmailAccountsCard(
            accounts = emailAccounts,
            pendingAttachments = pendingEmailAttachments,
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
            onUnlockAttachment = onUnlockPendingEmail,
            onDismissAttachment = onDismissPendingEmail,
        )

        SettingsCard {
            Text("默认记账规则", style = MaterialTheme.typography.titleMedium)
            DefaultLedgerRules.summaryLines.forEachIndexed { index, line ->
                val heading = when (index) {
                    0 -> "日常消费与还款"
                    3 -> "账户转账与收益"
                    5 -> "交易关闭与退款"
                    else -> null
                }
                if (heading != null) {
                    Text(
                        heading,
                        Modifier.padding(top = if (index == 0) 0.dp else 6.dp),
                        style = MaterialTheme.typography.titleSmall,
                        color = MaterialTheme.colorScheme.primary,
                    )
                }
                Text(line.substringAfter(". "), style = MaterialTheme.typography.bodySmall,
                    modifier = Modifier.testTag("settings-rule-line"))
            }
            Text(
                "默认值可在「整理 → 规则配置 → 收支与互转规则」中修改、停用或恢复。",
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
                        "只有选择「同商户全部交易」才会记住；只改一笔不会。",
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
                "关闭、取消或失败且未匹配退款的记录不计入收支；可在清单逐笔恢复。",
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

        BackupAndExportCard(
            backupState = backupState,
            onRefreshNasMeta = onRefreshNasMeta,
            onSaveNasUrl = onSaveNasUrl,
            onBackupToNas = onBackupToNas,
            onRestoreFromNas = onRestoreFromNas,
            onExportLocalBackup = onExportLocalBackup,
            onRestoreLocalBackup = onRestoreLocalBackup,
            onExportCsv = onExportCsv,
            onConsumeRestoreRestart = onConsumeRestoreRestart,
        )

        SettingsCard {
            Text("数据维护与诊断", style = MaterialTheme.typography.titleMedium)
            // 二期 L8：设置主页只留清晰的两项入口，把 5 项只读诊断工具整体收拢至二级页。
            Text(
                "补全说明、修复招行信用卡年份与历史重算，或进入只读诊断查看按月概况、退款自检和原始溯源。",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            PButtonSecondary(
                onClick = onOpenMaintenance,
                modifier = Modifier.fillMaxWidth().testTag("open-maintenance"),
            ) {
                Text("数据修复与重检")
            }
            PButtonSecondary(
                onClick = onOpenDiagnostics,
                modifier = Modifier.fillMaxWidth().testTag("open-ledger-diagnostics"),
            ) {
                Text("账本诊断与自检")
            }
        }

        SettingsCard {
            Text("支持与说明", style = MaterialTheme.typography.titleMedium)
            Text(
                "支持 CSV / TSV / XLSX 和招行六列文字流水 PDF；不支持扫描图片、其他 PDF 版式、旧版 XLS 或加密 ZIP。",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Text(
                "目前通过文件导入，账户 API 尚未接入；不同平台和版本的账单格式需要分别核对。",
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

/**
 * 二期 L8 + S1：集中承载 5 项只读账本诊断工具（按月概况、账务 v2 模型状态、退款自检、
 * 查单笔记录、只读源记录溯源导出），避免把 300 行技术工具平铺在设置主页，
 * 同时移除与此处完全重复的独立只读「账务工作台」页。
 */
@Composable
internal fun LedgerDiagnosticsScreen(
    overview: LedgerOverview? = null,
    onLoadOverview: () -> Unit = {},
    audit: RefundDataAudit? = null,
    auditing: Boolean = false,
    auditError: String? = null,
    onAudit: () -> Unit = {},
    diagnosis: List<RefundRowDiagnosis> = emptyList(),
    onDiagnose: (String) -> Unit = {},
    ledgerDiagnostics: LedgerDiagnosticsSnapshot? = null,
    onLoadLedgerDiagnostics: () -> Unit = {},
    onExportSourceProvenance: () -> Unit,
    provenanceExport: ProvenanceExport? = null,
    onClose: () -> Unit,
) {
    var diagnosisQuery by rememberSaveable { mutableStateOf("") }
    var modelNotesOpen by rememberSaveable { mutableStateOf(false) }
    Column(
        Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(LedgerPagePadding),
        verticalArrangement = Arrangement.spacedBy(LedgerSectionGap),
    ) {
        LedgerHeader("账本诊断与自检") {
            TextButton(onClick = onClose) { Text("返回设置") }
        }
        Text(
            "以下均为只读检查与排查工具，不会修改、删除或自动覆盖任何账单数据。",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )

        SettingsCard {
            Text("账本概况", style = MaterialTheme.typography.titleMedium)
            Text(
                "按月查看实际入库笔数；显示「没有记录」表示该月没有导入成功。只读。",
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
            PButtonSecondary(
                onClick = onLoadOverview,
                modifier = Modifier.fillMaxWidth().testTag("refund-overview-run"),
            ) {
                Text(if (overview == null) "统计账本概况" else "重新统计账本概况")
            }
        }

        SettingsCard {
            Text("底层账务状态", style = MaterialTheme.typography.titleMedium)
            Text(
                "只读诊断，不会自动回填、删除或改写旧账。",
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
                Text(if (ledgerDiagnostics == null) "检查底层数据" else "重新检查底层数据")
            }
            TextButton(onClick = { modelNotesOpen = !modelNotesOpen }) {
                Text(if (modelNotesOpen) "收起说明" else "查看说明")
            }
            if (modelNotesOpen) {
                Text(
                    "来源记录始终保留；跨来源匹配、退款分配和内部还款均经过守恒校验与单事务提交。具体交易可从账单详情进入同笔关联、退款关联与金额拆分，整理页保留自动候选与人工确认。",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }

        SettingsCard {
            Text("退款数据自检", style = MaterialTheme.typography.titleMedium)
            Text(
                "同一订单号会跳过，不会修正已有字段；自检只读，不改数据。",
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
        }

        SettingsCard {
            Text("查单笔记录", style = MaterialTheme.typography.titleMedium)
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
        }

        SettingsCard {
            Text("问题排查导出", style = MaterialTheme.typography.titleMedium)
            Text(
                "导出当前月（无筛选时取最近 200 条）的源文件、哈希、原始行、解析器、指纹、关联和计入金额。",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Text(
                "卡号和订单号只保留后四位，哈希只保留前 12 位；文件只保存到本机。",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            PButtonSecondary(
                onClick = onExportSourceProvenance,
                modifier = Modifier.fillMaxWidth().testTag("diagnostics-export-provenance"),
            ) {
                Text("导出脱敏诊断文件")
            }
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
                            .testTag("diagnostics-provenance-content"),
                    )
                }
            }
        }
        Spacer(Modifier.height(12.dp))
    }
}

@Composable
internal fun SettingsCard(content: @Composable androidx.compose.foundation.layout.ColumnScope.() -> Unit) =
    ContentCard(content = content)
