package com.relos.personalfinance

import android.content.Intent
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.NavigationBarItemDefaults
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import com.relos.personalfinance.data.EventWithProvenance
import com.relos.personalfinance.data.EventAmountSplitEntity
import com.relos.personalfinance.data.LinkKind
import com.relos.personalfinance.data.ProviderKey
import com.relos.personalfinance.importer.ImportPreview

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        setContent { FinanceTheme { FinanceHubApp() } }
    }
}

@Composable
private fun FinanceHubApp(vm: MainViewModel = viewModel()) {
    val state by vm.state.collectAsStateWithLifecycle()
    val snapshot by vm.ledger.collectAsStateWithLifecycle()
    val rawFeed by vm.transactions.collectAsStateWithLifecycle()
    val filters by vm.filters.collectAsStateWithLifecycle()
    val rawSummary by vm.summary.collectAsStateWithLifecycle()
    val excludeSelfTransfers by vm.excludeSelfTransfers.collectAsStateWithLifecycle()
    val excludeReconciledRefunds by vm.excludeReconciledRefunds.collectAsStateWithLifecycle()
    val reconciliation by vm.reconciliation.collectAsStateWithLifecycle()
    val summaryMode by vm.summaryMode.collectAsStateWithLifecycle()
    val rawRefundReview by vm.refundReview.collectAsStateWithLifecycle()
    val rawSameTransactions by vm.sameTransactions.collectAsStateWithLifecycle()
    val rawFxPanel by vm.fxPanel.collectAsStateWithLifecycle()
    val statisticsFilters by vm.statisticsFilters.collectAsStateWithLifecycle()
    val rawStatistics by vm.statistics.collectAsStateWithLifecycle()
    val rawStatisticsFx by vm.statisticsFx.collectAsStateWithLifecycle()
    val merchantAliases by vm.merchantAliases.collectAsStateWithLifecycle()
    val autoRules by vm.autoRules.collectAsStateWithLifecycle()
    val customCategories by vm.customCategories.collectAsStateWithLifecycle()
    val sameTransactionRule by vm.sameTransactionRule.collectAsStateWithLifecycle()
    val refundRule by vm.refundRule.collectAsStateWithLifecycle()
    val autoRuleUndoAvailable by vm.autoRuleUndoAvailable.collectAsStateWithLifecycle()
    val reconciliationUndoAvailable by vm.reconciliationUndoAvailable.collectAsStateWithLifecycle()
    val merchantUndoAvailable by vm.merchantUndoAvailable.collectAsStateWithLifecycle()
    val recordExplanation by vm.recordExplanation.collectAsStateWithLifecycle()
    val returnTab by vm.returnTab.collectAsStateWithLifecycle()
    val visibleSnapshot = if (snapshot.demoMode == state.demoMode) snapshot else LedgerSnapshot(state.demoMode)
    val feed = if (rawFeed.demoMode == state.demoMode && rawFeed.filters == filters) rawFeed
        else TransactionFeed(demoMode = state.demoMode, filters = filters)
    // Hoisted scroll state for the transactions list: survives tab switches (the
    // when(state.tab) block disposes TransactionsScreen, so its internal implicit
    // list state would otherwise reset scroll to the top on every tab change or
    // on "显示更多" re-emission). Lives for the whole FinanceHubApp composition.
    val transactionsListState = rememberLazyListState()
    // Key transient sheets/dialogs by the active ledger.  This resets them
    // synchronously when entering/leaving demo mode and avoids a late effect
    // clearing a sheet immediately after the user opens it.
    var details by remember(state.demoMode) { mutableStateOf<EventWithProvenance?>(null) }
    var categoryEdit by remember(state.demoMode) { mutableStateOf<EventWithProvenance?>(null) }
    var transferEdit by remember(state.demoMode) { mutableStateOf<EventWithProvenance?>(null) }
    var splitEdit by remember(state.demoMode) { mutableStateOf<EventWithProvenance?>(null) }
    var fxOpen by remember(state.demoMode) { mutableStateOf(false) }
    var statisticsFxOpen by remember(state.demoMode) { mutableStateOf(false) }
    var merchantConfigOpen by remember(state.demoMode) { mutableStateOf(false) }
    var autoRuleConfigOpen by remember(state.demoMode) { mutableStateOf(false) }
    var reconciliationRuleConfigOpen by remember(state.demoMode) { mutableStateOf(false) }
    val fxPanel = rawFxPanel?.takeIf { it.demoMode == state.demoMode }
    val statisticsFx = rawStatisticsFx?.takeIf { it.demoMode == state.demoMode }
    val statistics = if (rawStatistics.demoMode == state.demoMode && rawStatistics.filters == statisticsFilters) rawStatistics
        else StatisticsFeed(state.demoMode, statisticsFilters)
    val visibleSummary = if (rawSummary.demoMode == state.demoMode && rawSummary.filters == filters && rawSummary.excludeSelfTransfers == excludeSelfTransfers && rawSummary.excludeReconciledRefunds == excludeReconciledRefunds && rawSummary.mode == summaryMode) rawSummary
        else SummarySnapshot(state.demoMode, filters, excludeSelfTransfers, excludeReconciledRefunds, mode = summaryMode)
    val refundReview = if (rawRefundReview.demoMode == state.demoMode) rawRefundReview else RefundReviewFeed(demoMode = state.demoMode)
    val sameTransactions = if (rawSameTransactions.demoMode == state.demoMode) rawSameTransactions
        else SameTransactionFeed(demoMode = state.demoMode)
    val snackbar = remember { SnackbarHostState() }
    val context = LocalContext.current
    var pickerProvider by rememberSaveable { mutableStateOf<ProviderKey?>(null) }
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) {
            runCatching { context.contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION) }
            vm.prepareImport(pickerProvider ?: ProviderKey.ALIPAY, uri)
        }
    }
    LaunchedEffect(state.notice) {
        state.notice?.let { snackbar.showSnackbar(it); vm.clearNotice() }
    }

    // v0.10 修复 P0：从统计页进入「交易明细」后，系统返回应回到统计页而不是退出 App。
    // 明细页内若还有 ModalBottomSheet，它们会先自行消费返回事件；这里只兜底跨标签返回。
    BackHandler(enabled = returnTab != null && state.tab == FinanceTab.TRANSACTIONS) {
        vm.navigateBackFromTransactions()
    }

    Scaffold(
        containerColor = MaterialTheme.colorScheme.background,
        contentWindowInsets = WindowInsets.safeDrawing,
        snackbarHost = { SnackbarHost(snackbar) },
        bottomBar = {
            NavigationBar(containerColor = MaterialTheme.colorScheme.surface, tonalElevation = 0.dp) {
                FinanceTab.entries.forEach { tab ->
                    NavigationBarItem(
                        selected = state.tab == tab,
                        onClick = { vm.selectTab(tab) },
                        icon = { LedgerIcon(when (tab) {
                            FinanceTab.IMPORT -> "import"
                            FinanceTab.HISTORY -> "history"
                            FinanceTab.ORGANIZE -> "organize"
                            FinanceTab.STATISTICS -> "stats"
                            else -> "transactions"
                        }, if (state.tab == tab) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant) },
                        label = { Text(tab.label) },
                        colors = NavigationBarItemDefaults.colors(indicatorColor = MaterialTheme.colorScheme.primaryContainer),
                    )
                }
            }
        },
    ) { padding ->
        Column(Modifier.fillMaxSize().padding(padding)) {
            if (state.demoMode) {
                Row(Modifier.fillMaxWidth().padding(horizontal = 20.dp), verticalAlignment = Alignment.CenterVertically) {
                    Text("演示账本 · 虚构数据", Modifier.weight(1f), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.primary)
                    TextButton(onClick = vm::exitDemoMode, enabled = !state.busy) { Text("退出演示") }
                }
            }
            if (state.busy) LinearProgressIndicator(Modifier.fillMaxWidth())
            Box(Modifier.fillMaxSize()) {
                when (state.tab) {
                    FinanceTab.TRANSACTIONS -> TransactionsScreen(
                        feed, filters, state.enrichmentBusy, state.enrichmentNotice,
                        onFilters = vm::changeFilters,
                        onImport = { vm.selectTab(FinanceTab.IMPORT) },
                        onEvent = { details = it; vm.explainRecord(it) },
                        onCategory = { categoryEdit = it },
                        onLoadMore = vm::loadMoreTransactions,
                        onMerchantFilter = vm::filterByMerchant,
                        listState = transactionsListState,
                        stats = visibleSummary.value,
                        statsLoading = visibleSummary.loading,
                        excludeSelfTransfers = excludeSelfTransfers,
                        onExcludeSelfTransfers = vm::setExcludeSelfTransfers,
                        excludeReconciledRefunds = excludeReconciledRefunds,
                        onExcludeReconciledRefunds = vm::setExcludeReconciledRefunds,
                        onSelfTransfer = { transferEdit = it },
                        summaryMode = summaryMode,
                        onSummaryMode = vm::setSummaryMode,
                        onOrganize = { vm.selectTab(FinanceTab.ORGANIZE) },
                        fxPanel = fxPanel,
                        fxResult = fxPanel?.result,
                        onFxOpen = { fxOpen = true; if (fxPanel == null) vm.convertCurrency("CNY") },
                        onFxClear = vm::clearFxConversion,
                        customCategories = customCategories,
                    )
                    FinanceTab.STATISTICS -> if (merchantConfigOpen) {
                        MerchantConfigScreen(
                            merchantNames = statistics.snapshot.merchants.map { it.key },
                            groups = merchantAliases,
                            onMerge = vm::mergeMerchantAliases,
                            onRemove = vm::removeMerchantAlias,
                            onUndo = vm::undoMerchantAlias,
                            undoAvailable = merchantUndoAvailable,
                            onClose = { merchantConfigOpen = false },
                        )
                    } else {
                        StatisticsScreen(
                            feed = statistics,
                            onFilters = vm::changeStatisticsFilters,
                            onReset = vm::resetStatisticsFilters,
                            onOpenMerchant = vm::openTransactionsForMerchant,
                            onOpenCategory = vm::openTransactionsForCategory,
                            onOpenDate = { date -> vm.openTransactionsForDate(date, statistics.filters) },
                            customCategories = customCategories,
                            onFxOpen = {
                                statisticsFxOpen = true
                                if (statisticsFx == null) vm.convertStatisticsCurrency("CNY")
                            },
                            statisticsFxResult = statisticsFx?.result,
                            onFxClear = { statisticsFxOpen = false; vm.clearStatisticsFx() },
                            onOpenMerchantConfig = { merchantConfigOpen = true },
                        )
                    }
                    FinanceTab.ORGANIZE -> when {
                        autoRuleConfigOpen -> AutoRuleConfigScreen(
                            rules = autoRules,
                            onSave = vm::saveAutoRulesFromUi,
                            onReset = vm::resetAutoRules,
                            onUndo = vm::undoAutoRules,
                            undoAvailable = autoRuleUndoAvailable,
                            onClose = { autoRuleConfigOpen = false },
                        )
                        reconciliationRuleConfigOpen -> ReconciliationRuleConfigScreen(
                            sameRule = sameTransactionRule,
                            refundRule = refundRule,
                            onSameRule = vm::setSameTransactionRule,
                            onRefundRule = vm::setRefundRule,
                            onReset = vm::resetReconciliationRules,
                            onUndo = vm::undoReconciliationRules,
                            undoAvailable = reconciliationUndoAvailable,
                            onClose = { reconciliationRuleConfigOpen = false },
                        )
                        else -> OrganizeScreen(
                        sameTransactions = sameTransactions,
                        refunds = refundReview,
                        onSameRefresh = { vm.refreshSameTransactions() },
                        onAutoMatch = vm::autoMatchSameTransactions,
                        onAutoMatchRule = vm::autoMatchSameTransactions,
                        onConfirmAllSamePending = vm::confirmAllSamePending,
                        onUnlinkSameTransaction = vm::unlinkSameTransaction,
                        onManualSameTransaction = { event -> vm.openReconciliation(event, LinkKind.SAME_TRANSACTION) },
                        onRefundRefresh = { vm.refreshRefundSuggestions() },
                        onConfirmRefund = vm::confirmRefundSuggestion,
                        onManualRefund = vm::openReconciliation,
                        onAutoMatchRefund = vm::autoMatchRefunds,
                        onConfirmAllRefunds = vm::confirmAllRefundSuggestions,
                        onOpenAutoRuleConfig = { autoRuleConfigOpen = true },
                        onOpenReconciliationRuleConfig = { reconciliationRuleConfigOpen = true },
                        sameRule = sameTransactionRule,
                        refundRule = refundRule,
                        onSameRuleSelected = vm::setSameTransactionRule,
                        onRefundRuleSelected = vm::setRefundRule,
                    )
                    }
                    FinanceTab.IMPORT -> ImportTab(state, visibleSnapshot.counts, vm) { provider ->
                        pickerProvider = provider
                        picker.launch(arrayOf("text/*", "application/pdf", "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet"))
                    }
                    FinanceTab.HISTORY -> HistoryTab(visibleSnapshot.attempts, visibleSnapshot.counts)
                }
            }
        }
    }
    details?.let { original ->
        val event = feed.events.firstOrNull { it.eventId == original.eventId } ?: original
        val splits by remember(event.eventId, state.demoMode) {
            vm.observeEventSplits(event.eventId)
        }.collectAsStateWithLifecycle(initialValue = emptyList<EventAmountSplitEntity>())
        TransactionDetailsSheet(
            event,
            onDismiss = { details = null },
            // 子编辑 Sheet 叠在详情之上；取消/保存后详情仍在，系统返回按层级逐层退出。
            onEditCategory = { categoryEdit = event },
            onEditSelfTransfer = { transferEdit = event },
            onReconcile = { vm.openReconciliation(event) },
            explanation = recordExplanation,
            onMerchantFilter = { details = null; vm.filterByMerchant(event.merchant) },
            customCategories = customCategories,
            existingSplits = splits,
            onEditSplit = { splitEdit = event },
        )
    }
    categoryEdit?.let { original ->
        val event = feed.events.firstOrNull { it.eventId == original.eventId } ?: original
        CategoryPickerSheet(
            event = event,
            onDismiss = { categoryEdit = null },
            onSelfTransfer = { categoryEdit = null; transferEdit = event },
            customCategories = customCategories,
            onCreateCustomCategory = vm::addCustomCategory,
            onSelect = { category ->
                categoryEdit = null
                vm.setCategory(event.eventId, category)
            },
            onSelectCustom = { categoryId ->
                categoryEdit = null
                vm.setCategoryId(event.eventId, categoryId)
            },
            onSelectForMerchant = { category ->
                categoryEdit = null
                vm.setCategoryForMerchant(event.merchant, category)
            },
            onSelectForMerchantCustom = { categoryId ->
                categoryEdit = null
                vm.setCategoryForMerchantId(event.merchant, categoryId)
            },
            onSelectForCategory = { sourceCategory, category ->
                categoryEdit = null
                vm.setCategoryForCategory(sourceCategory, category)
            },
            onSelectForCategoryCustom = { sourceCategoryId, categoryId ->
                categoryEdit = null
                vm.setCategoryForCategoryId(sourceCategoryId, categoryId)
            },
        )
    }
    transferEdit?.let { original ->
        val event = feed.events.firstOrNull { it.eventId == original.eventId } ?: original
        SelfTransferSheet(event, onDismiss = { transferEdit = null }, onSelect = { decision ->
            transferEdit = null
            vm.setSelfTransfer(event.eventId, decision)
        }, onSelectForMerchant = { decision ->
            transferEdit = null
            vm.setSelfTransferForMerchant(event.merchant, decision)
        })
    }
    splitEdit?.let { original ->
        val event = feed.events.firstOrNull { it.eventId == original.eventId } ?: original
        val splits by remember(event.eventId, state.demoMode) {
            vm.observeEventSplits(event.eventId)
        }.collectAsStateWithLifecycle(initialValue = emptyList<EventAmountSplitEntity>())
        TransactionSplitSheet(
            event = event,
            existingSplits = splits,
            customCategories = customCategories,
            saving = state.categorySavingId == "splits:${event.eventId}",
            onDismiss = { splitEdit = null },
            onSave = { rows -> vm.saveTransactionSplits(event.eventId, rows) },
            onRestoreWhole = { vm.saveTransactionSplits(event.eventId, emptyList()) },
        )
    }
    reconciliation?.takeIf { it.demoMode == state.demoMode }?.let { current ->
        ReconciliationSheet(current, vm::closeReconciliation, vm::setReconciliationKind, vm::searchReconciliation, vm::confirmReconciliation, vm::unlinkReconciliation, vm::sortReconciliation)
    }
    if (fxOpen) FxConversionSheet(fxPanel, visibleSummary.value?.currencies?.map { it.currency }.orEmpty(), onDismiss = { fxOpen = false }, onConvert = vm::convertCurrency, onClear = { fxOpen = false; vm.clearFxConversion() })
    if (statisticsFxOpen) FxConversionSheet(
        statisticsFx,
        statistics.snapshot.currencies.map { it.currency },
        onDismiss = { statisticsFxOpen = false },
        onConvert = vm::convertStatisticsCurrency,
        onClear = { statisticsFxOpen = false; vm.clearStatisticsFx() },
    )
}

@Composable
private fun ImportTab(state: MainUiState, counts: DatabaseCounts, vm: MainViewModel, onPickFile: (ProviderKey) -> Unit) {
    Column(
        Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(horizontal = 20.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        Spacer(Modifier.height(6.dp))
        Text("导入账单", style = MaterialTheme.typography.headlineSmall)
        Text("把原账单保存在手机里，整理每一笔交易。", style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
        ContentCard {
            Text("选择账单来源", style = MaterialTheme.typography.titleMedium)
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                listOf(ProviderKey.WECHAT, ProviderKey.ALIPAY, ProviderKey.CMB).forEach { provider ->
                    ProtoChip(selected = state.provider == provider, enabled = !state.busy && state.preview == null,
                        onClick = { vm.selectProvider(provider) },
                        label = { Text(provider.label, maxLines = 1, overflow = TextOverflow.Ellipsis) },
                        modifier = Modifier.weight(1f).testTag("import-provider-${provider.name}"),
                    )
                }
            }
            PButtonPrimary(
                onClick = { onPickFile(state.provider) }, modifier = Modifier.fillMaxWidth(),
                enabled = !state.busy && state.preview == null && !state.demoMode,
            ) { Text(if (state.demoMode) "退出演示后可导入个人账单" else "选择 ${state.provider.label} 账单文件") }
            Text(state.statusMessage, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        state.preview?.let { PreviewCard(it, state.busy, vm) }
        ContentCard {
            Text("已保存在手机", style = MaterialTheme.typography.titleMedium)
            Text("${counts.documents} 份源文件　·　${counts.events} 笔去重后交易", style = MaterialTheme.typography.bodyMedium)
            Text("当前每个平台使用一个导入账户。分类和原始账单保存在本机。", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        if (BuildConfig.DEBUG) ContentCard {
            Text("先体验演示账本", style = MaterialTheme.typography.titleMedium)
            Text("使用虚构账单体验商户识别、分类和导入流程，个人账本单独保存。", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            state.demoNotice?.let { Text(it, style = MaterialTheme.typography.bodySmall) }
            PButtonSecondary(onClick = vm::enterDemoMode, enabled = !state.busy && state.preview == null && !state.demoMode, modifier = Modifier.fillMaxWidth()) { Text("进入演示模式") }
        }
        ContentCard {
            Text("支持与说明", style = MaterialTheme.typography.titleMedium)
            Text("支持 CSV / TSV / XLSX，以及招行六列文字流水 PDF。扫描图片、其他 PDF 版式和旧版 XLS 暂不支持；加密 ZIP 请先在手机上解压。", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            Text("当前通过文件导入，账户 API 尚未接入。微信 XLSX 已有用户导入反馈；不同平台和版本的实际格式仍需逐项核对。", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        Spacer(Modifier.height(12.dp))
    }
}

@Composable
private fun ContentCard(content: @Composable androidx.compose.foundation.layout.ColumnScope.() -> Unit) {
    Card(
        Modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
        shape = RoundedCornerShape(17.dp),
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
        elevation = CardDefaults.cardElevation(defaultElevation = 0.dp),
    ) {
        Column(Modifier.padding(18.dp), verticalArrangement = Arrangement.spacedBy(10.dp), content = content)
    }
}

@Composable
private fun PreviewCard(preview: ImportPreview, busy: Boolean, vm: MainViewModel) {
    ContentCard {
        Text("确认导入内容", style = MaterialTheme.typography.titleMedium)
        Text(preview.fileName, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        Text("识别到 ${preview.parsedCount} 笔交易", style = MaterialTheme.typography.titleLarge)
        Text("已有 ${preview.duplicateExistingCount} 笔将跳过　·　${preview.crossFileCandidateCount} 笔待复核", style = MaterialTheme.typography.bodySmall)
        if (preview.invalidCount > 0 || preview.duplicateInFileCount > 0) {
            Text("${preview.invalidCount} 条未识别　·　${preview.duplicateInFileCount} 条文件内重复", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
        preview.samples.take(5).forEach { sample ->
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp), verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text(sample.merchant.ifBlank { sample.product }.ifBlank { "交易说明未提供" }, maxLines = 1, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.bodyMedium)
                    Text(TransactionPresentation.shortTime(sample.occurredAtText), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                Text("${directionText(sample.direction)} ${sample.amountDecimal} ${sample.currency}", style = MaterialTheme.typography.bodyMedium)
            }
        }
        if (preview.samples.size > 5) Text("预览前 5 笔，确认后可查看全部已导入记录。", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        if (preview.warnings.isNotEmpty()) {
            var expanded by rememberSaveable(preview.attemptId) { mutableStateOf(false) }
            TextButton(onClick = { expanded = !expanded }) { Text(if (expanded) "收起导入提示" else "查看 ${preview.warnings.size} 条导入提示") }
            if (expanded) preview.warnings.forEach { Text(it, style = MaterialTheme.typography.bodySmall) }
        }
        PButtonPrimary(onClick = vm::confirmImport, enabled = !busy && preview.parsedCount > 0, modifier = Modifier.fillMaxWidth()) { Text("确认导入") }
        TextButton(onClick = vm::cancelImport, enabled = !busy, modifier = Modifier.fillMaxWidth()) { Text("取消，暂不导入") }
    }
}
