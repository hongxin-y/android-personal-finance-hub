package com.relos.personalfinance

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.relos.personalfinance.data.EditResult
import com.relos.personalfinance.data.EmailAttachmentImportEntity
import com.relos.personalfinance.data.EventAmountSplitEntity
import com.relos.personalfinance.data.EventWithProvenance
import com.relos.personalfinance.data.InvalidTransactionDecision
import com.relos.personalfinance.data.InvalidTransactionRules
import com.relos.personalfinance.data.LinkKind
import com.relos.personalfinance.data.ValidityVisibility

/**
 * 各 Tab 与高频弹窗的独立状态宿主：
 * 将各页面独有的 `collectAsStateWithLifecycle()` 从 `FinanceHubApp` 根组件下沉到对应子树，
 * 避免某一页的数据变化或筛选输入引起整个 App 根框架和底部导航反复重组；
 * 同时配合 `MainViewModel` 60 秒的 `WhileSubscribed` 缓存，切回页面可立即命中缓存。
 */
@Composable
internal fun TransactionsTabHost(
    vm: MainViewModel,
    state: MainUiState,
    listState: LazyListState,
    onOpenDetails: (EventWithProvenance) -> Unit,
    onOpenCategory: (EventWithProvenance) -> Unit,
    onOpenSelfTransfer: (EventWithProvenance) -> Unit,
) {
    val rawFeed by vm.transactions.collectAsStateWithLifecycle()
    val filters by vm.filters.collectAsStateWithLifecycle()
    val rawSummary by vm.summary.collectAsStateWithLifecycle()
    val excludeSelfTransfers by vm.excludeSelfTransfers.collectAsStateWithLifecycle()
    val excludeReconciledRefunds by vm.excludeReconciledRefunds.collectAsStateWithLifecycle()
    val summaryMode by vm.summaryMode.collectAsStateWithLifecycle()
    val rawFxPanel by vm.fxPanel.collectAsStateWithLifecycle()
    val viewOptions by vm.viewOptions.collectAsStateWithLifecycle()
    val customCategories by vm.customCategories.collectAsStateWithLifecycle()

    var fxOpen by remember(state.demoMode) { mutableStateOf(false) }

    val feed = if (rawFeed.demoMode == state.demoMode && rawFeed.filters == filters) rawFeed
        else TransactionFeed(demoMode = state.demoMode, filters = filters)
    val visibleSummary = if (
        rawSummary.demoMode == state.demoMode &&
        rawSummary.filters == filters &&
        rawSummary.excludeSelfTransfers == excludeSelfTransfers &&
        rawSummary.excludeReconciledRefunds == excludeReconciledRefunds &&
        rawSummary.mode == summaryMode
    ) rawSummary else SummarySnapshot(state.demoMode, filters, excludeSelfTransfers, excludeReconciledRefunds, mode = summaryMode)
    val fxPanel = rawFxPanel?.takeIf { it.demoMode == state.demoMode }

    TransactionsScreen(
        feed = feed,
        filters = filters,
        enriching = state.enrichmentBusy,
        enrichmentNotice = state.enrichmentNotice,
        onFilters = vm::changeFilters,
        onImport = { vm.selectTab(FinanceTab.IMPORT) },
        onEvent = onOpenDetails,
        onCategory = onOpenCategory,
        onLoadMore = vm::loadMoreTransactions,
        onMerchantFilter = vm::filterByMerchant,
        listState = listState,
        stats = visibleSummary.value,
        statsLoading = visibleSummary.loading,
        onSelfTransfer = onOpenSelfTransfer,
        summaryMode = summaryMode,
        onSummaryMode = vm::setSummaryMode,
        onOrganize = { vm.selectTab(FinanceTab.ORGANIZE) },
        fxPanel = fxPanel,
        fxResult = fxPanel?.result,
        onFxOpen = { fxOpen = true; if (fxPanel == null) vm.convertCurrency("CNY") },
        onFxClear = vm::clearFxConversion,
        customCategories = customCategories,
        onDismissEnrichment = vm::clearEnrichmentNotice,
        viewOptions = viewOptions,
        onViewOptions = vm::setViewOptions,
        diagnosticDetail = state.enrichmentNotice,
        splitsByEvent = feed.splitsByEvent,
    )

    if (fxOpen) {
        FxConversionSheet(
            state = fxPanel,
            currencies = visibleSummary.value?.currencies?.map { it.currency }.orEmpty(),
            onDismiss = { fxOpen = false },
            onConvert = vm::convertCurrency,
            onClear = { fxOpen = false; vm.clearFxConversion() },
        )
    }
}

@Composable
internal fun StatisticsTabHost(
    vm: MainViewModel,
    demoMode: Boolean,
    listState: LazyListState,
    merchantConfigOpen: Boolean,
    onMerchantConfigOpen: (Boolean) -> Unit,
) {
    val statisticsFilters by vm.statisticsFilters.collectAsStateWithLifecycle()
    val rawStatistics by vm.statistics.collectAsStateWithLifecycle()
    val ledgerInsights by vm.ledgerInsights.collectAsStateWithLifecycle()
    val budgetConfig by vm.budgetConfig.collectAsStateWithLifecycle()
    val rawStatisticsFx by vm.statisticsFx.collectAsStateWithLifecycle()
    val rawStatisticsChartFx by vm.statisticsChartFx.collectAsStateWithLifecycle()
    val merchantAliases by vm.merchantAliases.collectAsStateWithLifecycle()
    val merchantUndoAvailable by vm.merchantUndoAvailable.collectAsStateWithLifecycle()
    val customCategories by vm.customCategories.collectAsStateWithLifecycle()
    val viewOptions by vm.viewOptions.collectAsStateWithLifecycle()

    var statisticsFxOpen by remember(demoMode) { mutableStateOf(false) }

    val statisticsFx = rawStatisticsFx?.takeIf { it.demoMode == demoMode }
    val statisticsChartFx = rawStatisticsChartFx?.takeIf { it.demoMode == demoMode }
    val statistics = if (rawStatistics.demoMode == demoMode && rawStatistics.filters == statisticsFilters) rawStatistics
        else StatisticsFeed(demoMode, statisticsFilters)

    LaunchedEffect(demoMode, statistics.filters, statistics.snapshot.currencies) {
        if (!statistics.loading && statistics.snapshot.currencies.size > 1 && statisticsFx == null && statisticsChartFx == null) {
            dominantStatisticsCurrency(statistics.snapshot)?.let(vm::convertStatisticsChartCurrency)
        }
    }

    if (merchantConfigOpen) {
        MerchantConfigScreen(
            merchantNames = statistics.snapshot.merchants.map { it.key },
            groups = merchantAliases,
            onMerge = vm::mergeMerchantAliases,
            onRemove = vm::removeMerchantAlias,
            onUndo = vm::undoMerchantAlias,
            undoAvailable = merchantUndoAvailable,
            onClose = { onMerchantConfigOpen(false) },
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
            chartFxResult = statisticsChartFx?.result,
            chartFxLoading = statisticsChartFx?.loading == true,
            chartFxError = statisticsChartFx?.error,
            listState = listState,
            onFxClear = { statisticsFxOpen = false; vm.clearStatisticsFx() },
            onOpenMerchantConfig = { onMerchantConfigOpen(true) },
            viewOptions = viewOptions,
            onViewOptions = vm::setViewOptions,
            insights = ledgerInsights,
            budgetConfig = budgetConfig,
            onSaveBudget = vm::saveBudgetConfig,
            onOpenMonth = vm::openTransactionsForMonth,
        )
    }

    if (statisticsFxOpen) {
        FxConversionSheet(
            state = statisticsFx,
            currencies = statistics.snapshot.currencies.map { it.currency },
            onDismiss = { statisticsFxOpen = false },
            onConvert = vm::convertStatisticsCurrency,
            onClear = { statisticsFxOpen = false; vm.clearStatisticsFx() },
        )
    }
}

@Composable
internal fun OrganizeTabHost(
    vm: MainViewModel,
    sameTransactions: SameTransactionFeed,
    refundReview: RefundReviewFeed,
    initialMode: OrganizeMode,
    autoRuleConfigOpen: Boolean,
    onAutoRuleConfigOpen: (Boolean) -> Unit,
    reconciliationRuleConfigOpen: Boolean,
    onReconciliationRuleConfigOpen: (Boolean) -> Unit,
    capitalRuleCatalogOpen: Boolean,
    capitalRuleHighlight: String?,
    onOpenCapitalRuleCatalog: () -> Unit,
    onCloseCapitalRuleCatalog: () -> Unit,
) {
    val autoRules by vm.autoRules.collectAsStateWithLifecycle()
    val sameTransactionRule by vm.sameTransactionRule.collectAsStateWithLifecycle()
    val refundRule by vm.refundRule.collectAsStateWithLifecycle()
    val autoRuleUndoAvailable by vm.autoRuleUndoAvailable.collectAsStateWithLifecycle()
    val autoRuleMigrationNotice by vm.autoRuleMigrationNotice.collectAsStateWithLifecycle()
    val reconciliationUndoAvailable by vm.reconciliationUndoAvailable.collectAsStateWithLifecycle()

    when {
        autoRuleConfigOpen -> AutoRuleConfigScreen(
            rules = autoRules,
            onSave = vm::saveAutoRulesFromUi,
            onReset = vm::resetAutoRules,
            onUndo = vm::undoAutoRules,
            undoAvailable = autoRuleUndoAvailable,
            migrationNotice = autoRuleMigrationNotice,
            onClose = { onAutoRuleConfigOpen(false) },
        )
        reconciliationRuleConfigOpen -> ReconciliationRuleConfigScreen(
            sameRule = sameTransactionRule,
            refundRule = refundRule,
            onSameRule = vm::setSameTransactionRule,
            onRefundRule = vm::setRefundRule,
            onReset = vm::resetReconciliationRules,
            onUndo = vm::undoReconciliationRules,
            undoAvailable = reconciliationUndoAvailable,
            onClose = { onReconciliationRuleConfigOpen(false) },
        )
        capitalRuleCatalogOpen -> CapitalRuleCatalogScreen(
            highlightRuleId = capitalRuleHighlight,
            onClose = onCloseCapitalRuleCatalog,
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
            onUnlinkRefund = vm::unlinkReconciliation,
            onOpenAutoRuleConfig = { onAutoRuleConfigOpen(true) },
            onOpenReconciliationRuleConfig = { onReconciliationRuleConfigOpen(true) },
            onOpenCapitalRuleCatalog = onOpenCapitalRuleCatalog,
            sameRule = sameTransactionRule,
            refundRule = refundRule,
            onSameRuleSelected = vm::setSameTransactionRule,
            onRefundRuleSelected = vm::setRefundRule,
            onDetectInvalid = vm::detectInvalidTransactions,
            onRebuildRefundLinks = { vm.rebuildRefundLinks() },
            onRebuildSameLinks = { vm.rebuildSameTransactionLinks() },
            initialMode = initialMode,
        )
    }
}

@Composable
internal fun HistoryTabHost(
    vm: MainViewModel,
    visibleSnapshot: LedgerSnapshot,
) {
    val historySelectionMode by vm.historySelectionMode.collectAsStateWithLifecycle()
    val historySelection by vm.historySelection.collectAsStateWithLifecycle()
    HistoryTab(
        attempts = visibleSnapshot.attempts,
        counts = visibleSnapshot.counts,
        onDeleteAttempt = vm::requestImportDelete,
        selectionMode = historySelectionMode,
        selection = historySelection,
        onStartSelection = vm::startHistorySelection,
        onStopSelection = vm::stopHistorySelection,
        onToggleSelection = vm::toggleHistorySelection,
        onSelectAll = vm::selectAllHistory,
        onBatchDelete = vm::requestBatchImportDelete,
        onImport = { vm.selectTab(FinanceTab.IMPORT) },
    )
}

@Composable
internal fun SettingsTabHost(
    vm: MainViewModel,
    themeMode: ThemeMode,
    onThemeMode: (ThemeMode) -> Unit,
    installUpdate: () -> Unit,
    refundReview: RefundReviewFeed,
    diagnosticsOpen: Boolean,
    onDiagnosticsOpen: (Boolean) -> Unit,
    onOpenMaintenance: () -> Unit,
    onOpenEmailEditor: (String?) -> Unit,
    onUnlockPendingEmail: (EmailAttachmentImportEntity) -> Unit,
) {
    val emailAccounts by vm.emailAccounts.collectAsStateWithLifecycle()
    val pendingEmailAttachments by vm.pendingEmailAttachments.collectAsStateWithLifecycle()
    val emailBusy by vm.emailBusy.collectAsStateWithLifecycle()
    val emailNotice by vm.emailNotice.collectAsStateWithLifecycle()
    val merchantCategoryLearning by vm.merchantCategoryLearning.collectAsStateWithLifecycle()
    val merchantCategoryRuleCount by vm.merchantCategoryRuleCount.collectAsStateWithLifecycle()
    val viewOptions by vm.viewOptions.collectAsStateWithLifecycle()
    val backupState by vm.backupState.collectAsStateWithLifecycle()

    if (diagnosticsOpen) {
        val ledgerOverview by vm.ledgerOverview.collectAsStateWithLifecycle()
        val ledgerDiagnostics by vm.ledgerDiagnostics.collectAsStateWithLifecycle()
        val refundDiagnosis by vm.refundDiagnosis.collectAsStateWithLifecycle()
        val provenanceExport by vm.provenanceExport.collectAsStateWithLifecycle()
        BackHandler { onDiagnosticsOpen(false) }
        LedgerDiagnosticsScreen(
            overview = ledgerOverview,
            onLoadOverview = vm::refreshLedgerOverview,
            audit = refundReview.audit,
            auditing = refundReview.auditing,
            auditError = refundReview.auditError,
            onAudit = vm::auditRefundData,
            diagnosis = refundDiagnosis,
            onDiagnose = vm::diagnoseRefundRows,
            ledgerDiagnostics = ledgerDiagnostics,
            onLoadLedgerDiagnostics = vm::refreshLedgerDiagnostics,
            onExportSourceProvenance = vm::exportSourceProvenanceDiagnostics,
            provenanceExport = provenanceExport,
            onClose = { onDiagnosticsOpen(false) },
        )
    } else {
        SettingsScreen(
            onInstallUpdate = installUpdate,
            themeMode = themeMode,
            onThemeMode = onThemeMode,
            onOpenMaintenance = onOpenMaintenance,
            onOpenDiagnostics = { onDiagnosticsOpen(true) },
            invalidCount = refundReview.invalidCount,
            onOpenInvalidTransactions = {
                vm.setViewOptions(viewOptions.withValidity(ValidityVisibility.ONLY_INVALID))
                vm.selectTab(FinanceTab.TRANSACTIONS)
            },
            merchantCategoryLearning = merchantCategoryLearning,
            merchantCategoryRuleCount = merchantCategoryRuleCount,
            onMerchantCategoryLearning = vm::setMerchantCategoryLearning,
            emailAccounts = emailAccounts,
            pendingEmailAttachments = pendingEmailAttachments,
            emailBusy = emailBusy,
            emailNotice = emailNotice,
            onOpenEmailEditor = { onOpenEmailEditor(null) },
            onResendEmailVerification = vm::resendEmailVerification,
            onCheckEmailVerification = vm::checkEmailVerification,
            onVerifyEmailCode = vm::verifyEmailCode,
            onSyncEmailNow = vm::syncEmailNow,
            onSetEmailEnabled = vm::setEmailEnabled,
            onEditEmail = onOpenEmailEditor,
            onDeleteEmailAccount = vm::deleteEmailAccount,
            onUnlockPendingEmail = onUnlockPendingEmail,
            onDismissPendingEmail = vm::dismissPendingEmailAttachment,
            backupState = backupState,
            onRefreshNasMeta = vm::refreshNasBackupMeta,
            onSaveNasUrl = vm::saveNasBackupUrl,
            onBackupToNas = vm::backupToNas,
            onRestoreFromNas = vm::restoreFromNas,
            onExportLocalBackup = vm::exportEncryptedBackupToUri,
            onRestoreLocalBackup = vm::restoreEncryptedBackupFromUri,
            onExportCsv = vm::exportStandardizedCsvToUri,
            onConsumeRestoreRestart = vm::consumeRestoreRestartFlag,
        )
    }
}

@Composable
internal fun MaintenanceSheetHost(
    vm: MainViewModel,
    state: MainUiState,
    onDismiss: () -> Unit,
) {
    val maintenanceLog by vm.maintenanceLog.collectAsStateWithLifecycle()
    val reanalysisPlan by vm.reanalysisPlan.collectAsStateWithLifecycle()
    val reanalysisBusy by vm.reanalysisBusy.collectAsStateWithLifecycle()
    val reanalysisSelection by vm.reanalysisSelection.collectAsStateWithLifecycle()
    val reanalysisResult by vm.reanalysisResult.collectAsStateWithLifecycle()
    val reanalysisSelectionSummary by vm.reanalysisSelectionSummary.collectAsStateWithLifecycle()
    MaintenanceSheet(
        state = state,
        records = maintenanceLog,
        onDismiss = onDismiss,
        onRun = vm::runMaintenance,
        reanalysisBusy = reanalysisBusy,
        reanalysisPlan = reanalysisPlan,
        reanalysisSelection = reanalysisSelection,
        reanalysisResult = reanalysisResult,
        onPreviewReanalysis = vm::previewHistoricalReanalysis,
        onToggleReanalysis = vm::toggleReanalysisSelection,
        onSelectAllReanalysis = vm::selectAllReviewableReanalysis,
        onClearReanalysisSelection = vm::clearReanalysisSelection,
        onDismissReanalysis = vm::dismissReanalysisPlan,
        onApplyReanalysis = vm::applyHistoricalReanalysis,
        onRestoreReanalysis = vm::restoreHistoricalReanalysis,
        reanalysisSelectionSummary = reanalysisSelectionSummary,
    )
}

@Composable
internal fun TransactionDetailSheetHost(
    vm: MainViewModel,
    demoMode: Boolean,
    original: EventWithProvenance,
    onDismiss: () -> Unit,
    onEditCategory: (EventWithProvenance) -> Unit,
    onEditSelfTransfer: (EventWithProvenance) -> Unit,
    onEditSplit: (EventWithProvenance) -> Unit,
    onOpenRuleCatalog: (EventWithProvenance, String?) -> Unit,
) {
    val rawFeed by vm.transactions.collectAsStateWithLifecycle()
    val recordExplanation by vm.recordExplanation.collectAsStateWithLifecycle()
    val ruleDiagnosis by vm.ruleDiagnosis.collectAsStateWithLifecycle()
    val refundBreakdown by vm.refundBreakdown.collectAsStateWithLifecycle()
    val lastHiddenToggle by vm.lastHiddenToggle.collectAsStateWithLifecycle()
    val customCategories by vm.customCategories.collectAsStateWithLifecycle()

    val event = rawFeed.events.firstOrNull { it.eventId == original.eventId } ?: original
    val splits by remember(event.eventId, demoMode) {
        vm.observeEventSplits(event.eventId)
    }.collectAsStateWithLifecycle(initialValue = emptyList<EventAmountSplitEntity>())

    TransactionDetailsSheet(
        event = event,
        onDismiss = onDismiss,
        onEditCategory = { onEditCategory(event) },
        onEditSelfTransfer = { onEditSelfTransfer(event) },
        onReconcile = { vm.openReconciliation(event) },
        explanation = recordExplanation,
        onMerchantFilter = { onDismiss(); vm.filterByMerchant(event.merchant) },
        customCategories = customCategories,
        existingSplits = splits,
        onEditSplit = { onEditSplit(event) },
        onToggleInvalid = {
            vm.setValidity(
                event.eventId,
                if (InvalidTransactionRules.isInvalid(event.validityDecision)) {
                    InvalidTransactionDecision.VALID
                } else {
                    InvalidTransactionDecision.INVALID
                },
            )
        },
        onClearInvalid = { vm.setValidity(event.eventId, null) },
        isHidden = event.eventId in rawFeed.hiddenEventIds,
        onToggleHidden = { vm.setHidden(event.eventId, event.eventId !in rawFeed.hiddenEventIds) },
        onUndoHidden = if (lastHiddenToggle?.eventId == event.eventId) ({ vm.undoLastHiddenToggle() }) else null,
        breakdown = refundBreakdown?.takeIf { it.eventId == event.eventId }?.value,
        onCancelRefundPart = { linkId -> vm.cancelRefundPart(event.eventId, linkId) },
        diagnosis = ruleDiagnosis?.takeIf { it.eventId == event.eventId },
        onOpenRuleCatalog = { ruleId -> onOpenRuleCatalog(event, ruleId) },
    )
}

@Composable
internal fun CategoryEditSheetHost(
    vm: MainViewModel,
    original: EventWithProvenance,
    onDismiss: () -> Unit,
) {
    val rawFeed by vm.transactions.collectAsStateWithLifecycle()
    val customCategories by vm.customCategories.collectAsStateWithLifecycle()
    val merchantCategoryLearning by vm.merchantCategoryLearning.collectAsStateWithLifecycle()
    val transactionEdit by vm.transactionEdit.collectAsStateWithLifecycle()
    val event = rawFeed.events.firstOrNull { it.eventId == original.eventId } ?: original

    CategoryPickerSheet(
        event = event,
        onDismiss = { onDismiss(); vm.clearTransactionEdit() },
        customCategories = customCategories,
        onCreateCustomCategory = vm::addCustomCategory,
        onSelect = { category -> vm.setCategory(event.eventId, category) },
        onSelectCustom = { categoryId -> vm.setCategoryId(event.eventId, categoryId) },
        onSelectForMerchant = { category -> vm.setCategoryForMerchant(event.merchant, category) },
        onSelectForMerchantCustom = { categoryId -> vm.setCategoryForMerchantId(event.merchant, categoryId) },
        onSelectForCategory = { sourceCategory, category -> vm.setCategoryForCategory(sourceCategory, category) },
        onSelectForCategoryCustom = { sourceCategoryId, categoryId -> vm.setCategoryForCategoryId(sourceCategoryId, categoryId) },
        onBulkPreview = { scope -> vm.categoryBulkPreview(scope, event.merchant, event.effectiveCategory) },
        merchantLearningEnabled = merchantCategoryLearning,
        editResult = transactionEdit,
    )
    LaunchedEffect(transactionEdit) {
        if (transactionEdit is EditResult.Success) {
            onDismiss()
            vm.clearTransactionEdit()
        }
    }
}

@Composable
internal fun SelfTransferEditSheetHost(
    vm: MainViewModel,
    original: EventWithProvenance,
    onDismiss: () -> Unit,
) {
    val rawFeed by vm.transactions.collectAsStateWithLifecycle()
    val event = rawFeed.events.firstOrNull { it.eventId == original.eventId } ?: original
    SelfTransferSheet(
        event = event,
        onDismiss = onDismiss,
        onSelect = { decision -> onDismiss(); vm.setSelfTransfer(event.eventId, decision) },
        onSelectForMerchant = { decision -> onDismiss(); vm.setSelfTransferForMerchant(event.merchant, decision) },
        onBulkPreview = { merchant -> vm.selfTransferBulkPreview(merchant) },
    )
}

@Composable
internal fun SplitEditSheetHost(
    vm: MainViewModel,
    state: MainUiState,
    original: EventWithProvenance,
    onDismiss: () -> Unit,
) {
    val rawFeed by vm.transactions.collectAsStateWithLifecycle()
    val customCategories by vm.customCategories.collectAsStateWithLifecycle()
    val transactionEdit by vm.transactionEdit.collectAsStateWithLifecycle()
    val event = rawFeed.events.firstOrNull { it.eventId == original.eventId } ?: original
    val splits by remember(event.eventId, state.demoMode) {
        vm.observeEventSplits(event.eventId)
    }.collectAsStateWithLifecycle(initialValue = emptyList<EventAmountSplitEntity>())
    val splitSaving = state.categorySavingId == "splits:${event.eventId}"

    LaunchedEffect(transactionEdit) {
        if (transactionEdit is EditResult.Success) {
            onDismiss()
            vm.clearTransactionEdit()
        }
    }
    TransactionSplitSheet(
        event = event,
        existingSplits = splits,
        customCategories = customCategories,
        saving = splitSaving,
        errorMessage = (transactionEdit as? EditResult.Error)?.message,
        onDismiss = { onDismiss(); vm.clearTransactionEdit() },
        onSave = { rows -> vm.saveTransactionSplits(event.eventId, rows) },
        onRestoreWhole = { vm.saveTransactionSplits(event.eventId, emptyList()) },
    )
}
