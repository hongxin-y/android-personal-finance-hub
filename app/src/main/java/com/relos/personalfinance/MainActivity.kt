package com.relos.personalfinance

import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.ui.draw.clip
import android.app.Activity
import android.content.ClipData
import android.content.ClipboardManager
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
import androidx.compose.foundation.clickable
import androidx.compose.foundation.background
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.RadioButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.runtime.setValue
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.core.view.WindowCompat
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import com.relos.personalfinance.data.EditResult
import com.relos.personalfinance.data.EmailAttachmentImportEntity
import com.relos.personalfinance.data.EmailVerificationStatus
import com.relos.personalfinance.data.EventWithProvenance
import com.relos.personalfinance.data.EventAmountSplitEntity
import com.relos.personalfinance.data.InvalidTransactionDecision
import com.relos.personalfinance.data.ValidityVisibility
import com.relos.personalfinance.data.InvalidTransactionRules
import com.relos.personalfinance.data.LinkKind
import com.relos.personalfinance.data.ProviderKey
import com.relos.personalfinance.importer.ImportPreview
import com.relos.personalfinance.importer.ImportDeleteMode
import com.relos.personalfinance.importer.ImportDeletePreview
import kotlinx.coroutines.launch

private enum class BillExportGuideTarget {
    ALIPAY,
    WECHAT,
    CMB_STATEMENT,
    CMB_CREDIT_CARD,
}

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        setContent {
            // 审计 U-03：外观可选 跟随系统 / 浅色 / 深色，选择持久化在本地偏好里。
            var themeMode by rememberSaveable { mutableStateOf(ThemeModeStore.load(this)) }
            val dark = ThemeModeStore.isDark(themeMode, isSystemInDarkTheme())
            SideEffect {
                WindowCompat.getInsetsController(window, window.decorView).apply {
                    isAppearanceLightStatusBars = !dark
                    isAppearanceLightNavigationBars = !dark
                }
            }
            FinanceTheme(darkTheme = dark) {
                FinanceHubApp(
                    themeMode = themeMode,
                    onThemeMode = { mode -> themeMode = mode; ThemeModeStore.save(this, mode) },
                )
            }
        }
    }
}

/** 账单文件的可选 MIME：文本账单、HTML 电子账单、PDF、XLSX/XLS、ZIP。 */
private val BILL_MIME_TYPES = arrayOf(
    "text/*",
    "application/pdf",
    "application/zip",
    "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet",
    "application/vnd.ms-excel",
)

/**
 * v0.13.25 构造「多选账单文件」的 Intent。
 *
 * 不用 `ActivityResultContracts.OpenMultipleDocuments()` 的原因：它在部分文件
 * 提供方上会退回单选（用户反映「还是得一个个选」）。自己拼 Intent 可以把
 * `EXTRA_ALLOW_MULTIPLE`、持久化授权、`CATEGORY_OPENABLE` 都带上，
 * 并且在提供方不支持多选时仍然能拿到单选结果，不会白点一次。
 */
private fun bulkPickIntent(mimeTypes: Array<String>): Intent =
    Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
        addCategory(Intent.CATEGORY_OPENABLE)
        type = "*/*"
        putExtra(Intent.EXTRA_MIME_TYPES, mimeTypes)
        putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true)
        addFlags(
            Intent.FLAG_GRANT_READ_URI_PERMISSION or
                Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION,
        )
    }

@Composable
private fun FinanceHubApp(
    themeMode: ThemeMode = ThemeMode.SYSTEM,
    onThemeMode: (ThemeMode) -> Unit = {},
    vm: MainViewModel = viewModel(),
) {
    val state by vm.state.collectAsStateWithLifecycle()
    val installUpdate = rememberUpdateInstaller { vm.selectTab(FinanceTab.SETTINGS) }
    val emailAccounts by vm.emailAccounts.collectAsStateWithLifecycle()
    val pendingEmailAttachments by vm.pendingEmailAttachments.collectAsStateWithLifecycle()
    val emailBusy by vm.emailBusy.collectAsStateWithLifecycle()
    val emailNotice by vm.emailNotice.collectAsStateWithLifecycle()
    var unlockAttachmentTarget by remember { mutableStateOf<EmailAttachmentImportEntity?>(null) }
    var unlockAttachmentError by remember { mutableStateOf<String?>(null) }
    val snapshot by vm.ledger.collectAsStateWithLifecycle()
    val refundDiagnosis by vm.refundDiagnosis.collectAsStateWithLifecycle()
    // v0.15：最近一次隐藏 / 恢复显示，用于在详情页给出「撤销刚才的隐藏操作」。
    val lastHiddenToggle by vm.lastHiddenToggle.collectAsStateWithLifecycle()
    val merchantCategoryLearning by vm.merchantCategoryLearning.collectAsStateWithLifecycle()
    val merchantCategoryRuleCount by vm.merchantCategoryRuleCount.collectAsStateWithLifecycle()
    val historySelectionMode by vm.historySelectionMode.collectAsStateWithLifecycle()
    val historySelection by vm.historySelection.collectAsStateWithLifecycle()
    val batchImportDelete by vm.batchImportDelete.collectAsStateWithLifecycle()
    val ledgerOverview by vm.ledgerOverview.collectAsStateWithLifecycle()
    val ledgerDiagnostics by vm.ledgerDiagnostics.collectAsStateWithLifecycle()
    val rawFeed by vm.transactions.collectAsStateWithLifecycle()
    val filters by vm.filters.collectAsStateWithLifecycle()
    val rawSummary by vm.summary.collectAsStateWithLifecycle()
    val excludeSelfTransfers by vm.excludeSelfTransfers.collectAsStateWithLifecycle()
    val excludeReconciledRefunds by vm.excludeReconciledRefunds.collectAsStateWithLifecycle()
    val viewOptions by vm.viewOptions.collectAsStateWithLifecycle()
    val reconciliation by vm.reconciliation.collectAsStateWithLifecycle()
    val summaryMode by vm.summaryMode.collectAsStateWithLifecycle()
    val rawRefundReview by vm.refundReview.collectAsStateWithLifecycle()
    val rawSameTransactions by vm.sameTransactions.collectAsStateWithLifecycle()
    val rawFxPanel by vm.fxPanel.collectAsStateWithLifecycle()
    val statisticsFilters by vm.statisticsFilters.collectAsStateWithLifecycle()
    val rawStatistics by vm.statistics.collectAsStateWithLifecycle()
    val rawStatisticsFx by vm.statisticsFx.collectAsStateWithLifecycle()
    val rawStatisticsChartFx by vm.statisticsChartFx.collectAsStateWithLifecycle()
    val merchantAliases by vm.merchantAliases.collectAsStateWithLifecycle()
    val autoRules by vm.autoRules.collectAsStateWithLifecycle()
    val customCategories by vm.customCategories.collectAsStateWithLifecycle()
    val sameTransactionRule by vm.sameTransactionRule.collectAsStateWithLifecycle()
    val refundRule by vm.refundRule.collectAsStateWithLifecycle()
    val autoRuleUndoAvailable by vm.autoRuleUndoAvailable.collectAsStateWithLifecycle()
    val autoRuleMigrationNotice by vm.autoRuleMigrationNotice.collectAsStateWithLifecycle()
    // 规格 §4.2：只读诊断导出的结果（设置页可直接查看/复制，不依赖 FileProvider）。
    val provenanceExport by vm.provenanceExport.collectAsStateWithLifecycle()
    val reanalysisPlan by vm.reanalysisPlan.collectAsStateWithLifecycle()
    val reanalysisBusy by vm.reanalysisBusy.collectAsStateWithLifecycle()
    val reanalysisSelection by vm.reanalysisSelection.collectAsStateWithLifecycle()
    val reanalysisResult by vm.reanalysisResult.collectAsStateWithLifecycle()
    val reanalysisSelectionSummary by vm.reanalysisSelectionSummary.collectAsStateWithLifecycle()
    val reconciliationUndoAvailable by vm.reconciliationUndoAvailable.collectAsStateWithLifecycle()
    val merchantUndoAvailable by vm.merchantUndoAvailable.collectAsStateWithLifecycle()
    val recordExplanation by vm.recordExplanation.collectAsStateWithLifecycle()
    val ruleDiagnosis by vm.ruleDiagnosis.collectAsStateWithLifecycle()
    val refundBreakdown by vm.refundBreakdown.collectAsStateWithLifecycle()
    val transactionEdit by vm.transactionEdit.collectAsStateWithLifecycle()
    val returnTab by vm.returnTab.collectAsStateWithLifecycle()
    val transactionBackFilters by vm.transactionBackFilters.collectAsStateWithLifecycle()
    val visibleSnapshot = if (snapshot.demoMode == state.demoMode) snapshot else LedgerSnapshot(state.demoMode)
    val feed = if (rawFeed.demoMode == state.demoMode && rawFeed.filters == filters) rawFeed
        else TransactionFeed(demoMode = state.demoMode, filters = filters)
    // Hoisted scroll state for the transactions list: survives tab switches (the
    // when(state.tab) block disposes TransactionsScreen, so its internal implicit
    // list state would otherwise reset scroll to the top on every tab change or
    // on "显示更多" re-emission). Lives for the whole FinanceHubApp composition.
    val transactionsListState = rememberLazyListState()
    val statisticsListState = rememberLazyListState()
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
    // v0.16：只读的「资金性质与统计规则」页；highlight 用于从交易详情跳到具体一条规则。
    var capitalRuleCatalogOpen by remember(state.demoMode) { mutableStateOf(false) }
    var capitalRuleHighlight by remember(state.demoMode) { mutableStateOf<String?>(null) }
    // 从交易详情跳去规则页时记住原交易，返回时把详情原样打开（规格 §B5）。
    var catalogReturnEvent by remember(state.demoMode) { mutableStateOf<EventWithProvenance?>(null) }
    var maintenanceOpen by remember(state.demoMode) { mutableStateOf(false) }
    var billExportGuideTarget by remember(state.demoMode) { mutableStateOf<BillExportGuideTarget?>(null) }
    var emailEditorOpen by rememberSaveable { mutableStateOf(false) }
    var emailEditorAccountId by rememberSaveable { mutableStateOf<String?>(null) }
    var emailSetupPromptOpen by rememberSaveable { mutableStateOf(false) }
    var emailSetupPromptDismissed by rememberSaveable { mutableStateOf(false) }
    var diagnosticsOpen by remember(state.demoMode) { mutableStateOf(false) }
    val maintenanceLog by vm.maintenanceLog.collectAsStateWithLifecycle()
    val fxPanel = rawFxPanel?.takeIf { it.demoMode == state.demoMode }
    val statisticsFx = rawStatisticsFx?.takeIf { it.demoMode == state.demoMode }
    val statisticsChartFx = rawStatisticsChartFx?.takeIf { it.demoMode == state.demoMode }
    val statistics = if (rawStatistics.demoMode == state.demoMode && rawStatistics.filters == statisticsFilters) rawStatistics
        else StatisticsFeed(state.demoMode, statisticsFilters)
    val visibleSummary = if (rawSummary.demoMode == state.demoMode && rawSummary.filters == filters && rawSummary.excludeSelfTransfers == excludeSelfTransfers && rawSummary.excludeReconciledRefunds == excludeReconciledRefunds && rawSummary.mode == summaryMode) rawSummary
        else SummarySnapshot(state.demoMode, filters, excludeSelfTransfers, excludeReconciledRefunds, mode = summaryMode)
    val refundReview = if (rawRefundReview.demoMode == state.demoMode) rawRefundReview else RefundReviewFeed(demoMode = state.demoMode)
    val sameTransactions = if (rawSameTransactions.demoMode == state.demoMode) rawSameTransactions
        else SameTransactionFeed(demoMode = state.demoMode)
    val snackbar = remember { SnackbarHostState() }
    val snackbarScope = rememberCoroutineScope()
    val context = LocalContext.current
    val emailAccountsLoaded by vm.emailAccountsLoaded.collectAsStateWithLifecycle()
    // “已配置”只表示本机已有邮箱账户；待验证账户也不应反复弹出首次配置提示。
    // 是否已验证由设置页和邮箱卡片单独提示，不影响这里的首次引导判断。
    val hasConfiguredEmail = emailAccounts.isNotEmpty()
    LaunchedEffect(emailAccountsLoaded, hasConfiguredEmail, emailSetupPromptDismissed) {
        if (!emailAccountsLoaded) return@LaunchedEffect
        if (hasConfiguredEmail) {
            // 数据库加载完成后发现已有账户，关闭首帧期间可能已经打开的提示。
            emailSetupPromptOpen = false
        } else if (!emailSetupPromptDismissed) {
            emailSetupPromptOpen = true
        }
    }
    var pickerProvider by rememberSaveable { mutableStateOf<ProviderKey?>(null) }
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) {
            runCatching { context.contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION) }
            vm.prepareImport(pickerProvider ?: ProviderKey.ALIPAY, uri)
        }
    }
    // v0.13.25 多选账单文件。
    //
    // v0.13.23 用的是 ActivityResultContracts.OpenMultipleDocuments()，它在部分文件
    // 提供方（厂商自带的「我的文件」、部分国产 ROM 的文件管理器）上会退回单选：
    // 用户反映「还是得一个个选」。这里自己构造 Intent，把标准标志补全：
    //   - EXTRA_ALLOW_MULTIPLE = true       让选择器进入多选模式
    //   - FLAG_GRANT_PERSISTABLE_URI_PERMISSION  允许 takePersistableUriPermission
    //   - CATEGORY_OPENABLE                 只让能读的文件可勾
    // 并且同时接受单选结果（Uri）与多选结果（ClipData），保证任何提供方都不白点一次。
    var bulkPickerProvider by rememberSaveable { mutableStateOf<ProviderKey?>(null) }
    val bulkPicker = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        if (result.resultCode == Activity.RESULT_OK) {
            val data = result.data
            val picked = buildList {
                data?.clipData?.let { clip ->
                    for (index in 0 until clip.itemCount) {
                        clip.getItemAt(index)?.uri?.let { add(it) }
                    }
                }
                // 单选结果（data.data）与 ClipData 可能同时存在，按顺序去重后都收下。
                data?.data?.let { if (it !in this) add(it) }
            }.distinct()
            if (picked.isNotEmpty()) {
                runCatching {
                    picked.forEach { uri ->
                        context.contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
                    }
                }
                vm.prepareBulkImport(bulkPickerProvider ?: ProviderKey.ALIPAY, picked)
            }
        }
    }
    // v0.13.24：选「一个文件夹」—— 把目录里的账单文件一次摊出来勾选，
    // 不用在系统选择器里一个个点文件名。
    var folderPickerProvider by rememberSaveable { mutableStateOf<ProviderKey?>(null) }
    val folderPicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()) { treeUri ->
        if (treeUri != null) {
            runCatching { context.contentResolver.takePersistableUriPermission(treeUri, Intent.FLAG_GRANT_READ_URI_PERMISSION) }
            vm.scanFolder(folderPickerProvider ?: ProviderKey.ALIPAY, treeUri)
        }
    }
    val folderPick by vm.folderPick.collectAsStateWithLifecycle()
    val bulkImport by vm.bulkImport.collectAsStateWithLifecycle()
    LaunchedEffect(state.demoMode, statistics.filters, statistics.snapshot.currencies) {
        // 混合币种的图表不能按各币种各自归一化。仅为图表请求历史汇率，
        // 汇总卡仍由用户主动折算；基准币种按交易笔数最多（同数优先 CNY）。
        if (!statistics.loading && statistics.snapshot.currencies.size > 1 && statisticsFx == null && statisticsChartFx == null) {
            dominantStatisticsCurrency(statistics.snapshot)?.let(vm::convertStatisticsChartCurrency)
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
    // 从账单行进入商户筛选时，系统返回先撤销这次上下文筛选，符合用户对
    // 「点进一个商户再返回」的直觉；只有第二次返回才离开账单页。
    BackHandler(enabled = returnTab == null && state.tab == FinanceTab.TRANSACTIONS && transactionBackFilters != null) {
        vm.navigateBackFromTransactions()
    }
    val organizeAttention = (sameTransactions.pending.size + sameTransactions.ambiguous.size + refundReview.suggestions.size)
        .takeIf { it > 0 }
    val sameOrganizeAttention = sameTransactions.pending.size + sameTransactions.ambiguous.size
    val refundOrganizeAttention = refundReview.suggestions.size
    val organizeInitialMode = when {
        sameOrganizeAttention > 0 -> OrganizeMode.SAME_TRANSACTION
        refundOrganizeAttention > 0 -> OrganizeMode.REFUND
        else -> OrganizeMode.SAME_TRANSACTION
    }
    val historyAttention = visibleSnapshot.attempts.count { it.status == "FAILED" || it.status == "PREPARED" }.takeIf { it > 0 }

    Scaffold(
        containerColor = MaterialTheme.colorScheme.background,
        contentWindowInsets = WindowInsets.safeDrawing,
        snackbarHost = { SnackbarHost(snackbar) },
        bottomBar = {
            FinanceNavigation(
                selectedTab = state.tab,
                onSelect = vm::selectTab,
                organizeAttention = organizeAttention,
                historyAttention = historyAttention,
                importAttention = state.preview != null || bulkImport?.hasAttention == true,
            )
        },
    ) { padding ->
        Column(Modifier.fillMaxSize().background(MaterialTheme.colorScheme.background).padding(padding)) {
            if (state.busy) LinearProgressIndicator(Modifier.fillMaxWidth())
            // 审计 S-05：底部 Tab 只负责主导航，各页的二级页、滚动位置与搜索关键词按 Tab 独立保存，
            // 避免切走再回来时丢掉页面内状态（此前只有两个 LazyListState 被提升）。
            val tabStateHolder = rememberSaveableStateHolder()
            Box(Modifier.fillMaxSize()) {
                tabStateHolder.SaveableStateProvider(state.tab.name) {
                    when (state.tab) {
                    FinanceTab.TRANSACTIONS -> TransactionsScreen(
                        feed, filters, state.enrichmentBusy, state.enrichmentNotice,
                        onFilters = vm::changeFilters,
                        onImport = { vm.selectTab(FinanceTab.IMPORT) },
                        onEvent = { details = it; vm.explainRecord(it); vm.loadRefundBreakdown(it.eventId); vm.loadRuleDiagnosis(it.eventId) },
                        onCategory = { categoryEdit = it },
                        onLoadMore = vm::loadMoreTransactions,
                        onMerchantFilter = vm::filterByMerchant,
                        listState = transactionsListState,
                        stats = visibleSummary.value,
                        statsLoading = visibleSummary.loading,
                        // 审计 P0-01：显示规则单一来源，账单页不再传两个旧布尔回调
                        // （它们表达不了「仅看 / 仅退款」，会把三态冲掉）。
                        onSelfTransfer = { transferEdit = it },
                        summaryMode = summaryMode,
                        onSummaryMode = vm::setSummaryMode,
                        onOrganize = { vm.selectTab(FinanceTab.ORGANIZE) },
                        fxPanel = fxPanel,
                        fxResult = fxPanel?.result,
                        onFxOpen = { fxOpen = true; if (fxPanel == null) vm.convertCurrency("CNY") },
                        onFxClear = vm::clearFxConversion,
                        customCategories = customCategories,
                        onDismissEnrichment = vm::clearEnrichmentNotice,
                        // 审计 P0-01 / P0-02：可见性只有一个来源（LedgerViewOptions），
                        // 列表、笔数、汇总、统计都由它派生，界面不再各存一份布尔。
                        viewOptions = viewOptions,
                        onViewOptions = vm::setViewOptions,
                        diagnosticDetail = state.enrichmentNotice,
                        // v0.13.2：拆分交易在行内显示多个分类标签（拆分才是分类维度的事实来源）。
                        splitsByEvent = feed.splitsByEvent,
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
                            chartFxResult = statisticsChartFx?.result,
                            chartFxLoading = statisticsChartFx?.loading == true,
                            chartFxError = statisticsChartFx?.error,
                            listState = statisticsListState,
                            onFxClear = { statisticsFxOpen = false; vm.clearStatisticsFx() },
                            onOpenMerchantConfig = { merchantConfigOpen = true },
                            viewOptions = viewOptions,
                            onViewOptions = vm::setViewOptions,
                        )
                    }
                    FinanceTab.ORGANIZE -> when {
                        autoRuleConfigOpen -> AutoRuleConfigScreen(
                            rules = autoRules,
                            onSave = vm::saveAutoRulesFromUi,
                            onReset = vm::resetAutoRules,
                            onUndo = vm::undoAutoRules,
                            undoAvailable = autoRuleUndoAvailable,
                            migrationNotice = autoRuleMigrationNotice,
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
                        // v0.16（规格 §A2/B2）：只读的「资金性质与统计规则」页。
                        capitalRuleCatalogOpen -> CapitalRuleCatalogScreen(
                            highlightRuleId = capitalRuleHighlight,
                            onClose = {
                                capitalRuleCatalogOpen = false
                                capitalRuleHighlight = null
                                val back = catalogReturnEvent
                                catalogReturnEvent = null
                                if (back != null) {
                                    // 回到刚才的交易详情，诊断结果重新按这笔加载。
                                    details = back
                                    vm.selectTab(FinanceTab.TRANSACTIONS)
                                    vm.explainRecord(back)
                                    vm.loadRefundBreakdown(back.eventId)
                                    vm.loadRuleDiagnosis(back.eventId)
                                }
                            },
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
                        onOpenAutoRuleConfig = { autoRuleConfigOpen = true },
                        onOpenReconciliationRuleConfig = { reconciliationRuleConfigOpen = true },
                        onOpenCapitalRuleCatalog = {
                            capitalRuleHighlight = null
                            capitalRuleCatalogOpen = true
                        },
                        sameRule = sameTransactionRule,
                        refundRule = refundRule,
                        onSameRuleSelected = vm::setSameTransactionRule,
                        onRefundRuleSelected = vm::setRefundRule,
                        onDetectInvalid = vm::detectInvalidTransactions,
                        // v0.13.18：诊断类入口（自检 / 账本概况 / 查单笔）已整体搬到设置页，
                        // 整理页只保留「实际操作」（自动匹配、重建关联、识别无效）。
                        onRebuildRefundLinks = { vm.rebuildRefundLinks() },
                        onRebuildSameLinks = { vm.rebuildSameTransactionLinks() },
                        initialMode = organizeInitialMode,
                    )
                    }
                    FinanceTab.IMPORT -> ImportTab(
                        state = state,
                        counts = visibleSnapshot.counts,
                        vm = vm,
                        bulk = bulkImport,
                        folderPick = folderPick,
                        pendingEmailAttachments = pendingEmailAttachments,
                        emailBusy = emailBusy,
                        onUnlockPendingEmail = { item ->
                            unlockAttachmentError = null
                            unlockAttachmentTarget = item
                        },
                        onDismissPendingEmail = vm::dismissPendingEmailAttachment,
                        onPickFile = { provider ->
                            pickerProvider = provider
                            picker.launch(BILL_MIME_TYPES)
                        },
                        onPickFiles = { provider ->
                            bulkPickerProvider = provider
                            bulkPicker.launch(bulkPickIntent(BILL_MIME_TYPES))
                        },
                        onPickFolder = { provider ->
                            folderPickerProvider = provider
                            folderPicker.launch(null)
                        },
                        onOpenAlipay = {
                            billExportGuideTarget = BillExportGuideTarget.ALIPAY
                        },
                        onOpenWechat = {
                            billExportGuideTarget = BillExportGuideTarget.WECHAT
                        },
                        onOpenCmb = { kind ->
                            billExportGuideTarget = if (kind == CmbExportKind.CREDIT_CARD) {
                                BillExportGuideTarget.CMB_CREDIT_CARD
                            } else {
                                BillExportGuideTarget.CMB_STATEMENT
                            }
                        },
                        onManageImports = {
                            vm.startHistorySelection()
                            vm.selectTab(FinanceTab.HISTORY)
                        },
                    )
                    FinanceTab.HISTORY -> HistoryTab(
                        visibleSnapshot.attempts,
                        visibleSnapshot.counts,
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
                    // v0.13.18 / 二期 L8+S1：设置主页保持轻量，只读诊断工具统一收拢到 LedgerDiagnosticsScreen。
                    FinanceTab.SETTINGS -> if (diagnosticsOpen) {
                        BackHandler { diagnosticsOpen = false }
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
                            onClose = { diagnosticsOpen = false },
                        )
                    } else SettingsScreen(
                        onInstallUpdate = installUpdate,
                        themeMode = themeMode,
                        onThemeMode = onThemeMode,
                        onOpenMaintenance = { maintenanceOpen = true },
                        onOpenDiagnostics = { diagnosticsOpen = true },
                        invalidCount = refundReview.invalidCount,
                        onOpenInvalidTransactions = {
                            vm.setViewOptions(
                                viewOptions.withValidity(ValidityVisibility.ONLY_INVALID),
                            )
                            vm.selectTab(FinanceTab.TRANSACTIONS)
                        },
                        merchantCategoryLearning = merchantCategoryLearning,
                        merchantCategoryRuleCount = merchantCategoryRuleCount,
                        onMerchantCategoryLearning = vm::setMerchantCategoryLearning,
                        emailAccounts = emailAccounts,
                        pendingEmailAttachments = pendingEmailAttachments,
                        emailBusy = emailBusy,
                        emailNotice = emailNotice,
                        onOpenEmailEditor = {
                            emailEditorAccountId = null
                            emailEditorOpen = true
                        },
                        onResendEmailVerification = vm::resendEmailVerification,
                        onCheckEmailVerification = vm::checkEmailVerification,
                        onVerifyEmailCode = vm::verifyEmailCode,
                        onSyncEmailNow = vm::syncEmailNow,
                        onSetEmailEnabled = vm::setEmailEnabled,
                        onEditEmail = { accountId ->
                            emailEditorAccountId = accountId
                            emailEditorOpen = true
                        },
                        onDeleteEmailAccount = vm::deleteEmailAccount,
                        onUnlockPendingEmail = { item ->
                            unlockAttachmentError = null
                            unlockAttachmentTarget = item
                        },
                        onDismissPendingEmail = vm::dismissPendingEmailAttachment,
                    )
                    }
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
            // v0.13.4：有效性翻转 / 清除人工决定。结果走 transactionEdit，成功才提示。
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
            // v0.15：列表可见性（只影响账单列表显示，不改任何金额与决定）。
            isHidden = event.eventId in feed.hiddenEventIds,
            onToggleHidden = { vm.setHidden(event.eventId, event.eventId !in feed.hiddenEventIds) },
            onUndoHidden = if (lastHiddenToggle?.eventId == event.eventId) ({ vm.undoLastHiddenToggle() }) else null,
            // v0.13.15：一笔付款可分多次部分退款，详情里逐条列出并能单独取消。
            breakdown = refundBreakdown?.takeIf { it.eventId == event.eventId }?.value,
            onCancelRefundPart = { linkId -> vm.cancelRefundPart(event.eventId, linkId) },
            // v0.16：规则命中诊断 + 跳转到只读规则页（返回后重新打开这条详情）。
            diagnosis = ruleDiagnosis?.takeIf { it.eventId == event.eventId },
            onOpenRuleCatalog = { ruleId ->
                catalogReturnEvent = event
                details = null
                capitalRuleHighlight = ruleId
                capitalRuleCatalogOpen = true
                vm.selectTab(FinanceTab.ORGANIZE)
            },
        )
    }
    categoryEdit?.let { original ->
        val event = feed.events.firstOrNull { it.eventId == original.eventId } ?: original
        CategoryPickerSheet(
            event = event,
            // 审计 D-12：成功才关闭；失败留在原处显示原因。
            onDismiss = { categoryEdit = null; vm.clearTransactionEdit() },
            customCategories = customCategories,
            onCreateCustomCategory = vm::addCustomCategory,
            onSelect = { category ->
                vm.setCategory(event.eventId, category)
            },
            onSelectCustom = { categoryId ->
                vm.setCategoryId(event.eventId, categoryId)
            },
            onSelectForMerchant = { category ->
                vm.setCategoryForMerchant(event.merchant, category)
            },
            onSelectForMerchantCustom = { categoryId ->
                vm.setCategoryForMerchantId(event.merchant, categoryId)
            },
            onSelectForCategory = { sourceCategory, category ->
                vm.setCategoryForCategory(sourceCategory, category)
            },
            onSelectForCategoryCustom = { sourceCategoryId, categoryId ->
                vm.setCategoryForCategoryId(sourceCategoryId, categoryId)
            },
            onBulkPreview = { scope ->
                vm.categoryBulkPreview(scope, event.merchant, event.effectiveCategory)
            },
            merchantLearningEnabled = merchantCategoryLearning,
            editResult = transactionEdit,
        )
        LaunchedEffect(transactionEdit) {
            if (transactionEdit is EditResult.Success) {
                categoryEdit = null
                vm.clearTransactionEdit()
            }
        }
    }
    transferEdit?.let { original ->
        val event = feed.events.firstOrNull { it.eventId == original.eventId } ?: original
        SelfTransferSheet(event, onDismiss = { transferEdit = null }, onSelect = { decision ->
            transferEdit = null
            vm.setSelfTransfer(event.eventId, decision)
        }, onSelectForMerchant = { decision ->
            transferEdit = null
            vm.setSelfTransferForMerchant(event.merchant, decision)
        }, onBulkPreview = { merchant -> vm.selfTransferBulkPreview(merchant) })
    }
    splitEdit?.let { original ->
        val event = feed.events.firstOrNull { it.eventId == original.eventId } ?: original
        val splits by remember(event.eventId, state.demoMode) {
            vm.observeEventSplits(event.eventId)
        }.collectAsStateWithLifecycle(initialValue = emptyList<EventAmountSplitEntity>())
        val splitSaving = state.categorySavingId == "splits:${event.eventId}"
        // 审计 P0-07 / D-12：关闭与失败提示由保存结果驱动，而不是凭 notice 文案猜。
        LaunchedEffect(transactionEdit) {
            if (transactionEdit is EditResult.Success) {
                splitEdit = null
                vm.clearTransactionEdit()
            }
        }
        TransactionSplitSheet(
            event = event,
            existingSplits = splits,
            customCategories = customCategories,
            saving = splitSaving,
            errorMessage = (transactionEdit as? EditResult.Error)?.message,
            onDismiss = { splitEdit = null; vm.clearTransactionEdit() },
            // 异步保存完成前不关闭面板，失败时保留当前草稿供用户修正/重试。
            onSave = { rows -> vm.saveTransactionSplits(event.eventId, rows) },
            onRestoreWhole = { vm.saveTransactionSplits(event.eventId, emptyList()) },
        )
    }
    reconciliation?.takeIf { it.demoMode == state.demoMode }?.let { current ->
        ReconciliationSheet(current, vm::closeReconciliation, vm::setReconciliationKind, vm::searchReconciliation, vm::confirmReconciliation, vm::unlinkReconciliation, vm::sortReconciliation, vm::confirmReconciliationGroup)
    }
    if (fxOpen) FxConversionSheet(fxPanel, visibleSummary.value?.currencies?.map { it.currency }.orEmpty(), onDismiss = { fxOpen = false }, onConvert = vm::convertCurrency, onClear = { fxOpen = false; vm.clearFxConversion() })
    if (statisticsFxOpen) FxConversionSheet(
        statisticsFx,
        statistics.snapshot.currencies.map { it.currency },
        onDismiss = { statisticsFxOpen = false },
        onConvert = vm::convertStatisticsCurrency,
        onClear = { statisticsFxOpen = false; vm.clearStatisticsFx() },
    )
    state.importDeletePreview?.let { preview ->
        ImportDeleteDialog(
            preview = preview,
            mode = state.importDeleteMode,
            deleting = state.deletingImportAttemptId != null,
            onMode = vm::setImportDeleteMode,
            onConfirm = vm::confirmImportDelete,
            onDismiss = vm::dismissImportDelete,
        )
    }
    // v0.13.29：多选批量删除（历史页与导入页共用同一个确认框）。
    batchImportDelete?.let { batch ->
        BatchImportDeleteDialog(
            state = batch,
            onMode = vm::setBatchImportDeleteMode,
            onConfirm = vm::confirmBatchImportDelete,
            onDismiss = vm::dismissBatchImportDelete,
        )
    }
    if (billExportGuideTarget == BillExportGuideTarget.ALIPAY) {
        AlipayExportGuideDialog(
            onDismiss = { billExportGuideTarget = null },
            onLaunchAlipay = {
                billExportGuideTarget = null
                when (val result = AlipayBillExportLauncher.launch(context)) {
                    AlipayBillExportLauncher.Result.BILL_PAGE_OPENED -> snackbarScope.launch {
                        snackbar.showSnackbar("已打开支付宝账单页；请在支付宝选择“开具交易流水证明”并发送到邮箱")
                    }
                    AlipayBillExportLauncher.Result.APP_OPENED -> snackbarScope.launch {
                        snackbar.showSnackbar("已打开支付宝，请进入“我的 → 账单”开始导出")
                    }
                    AlipayBillExportLauncher.Result.NOT_INSTALLED -> snackbarScope.launch {
                        snackbar.showSnackbar("未检测到支付宝，请先安装支付宝后再试")
                    }
                }
            },
            onOpenEmailSettings = {
                billExportGuideTarget = null
                vm.selectTab(FinanceTab.SETTINGS)
                emailEditorAccountId = null
                emailEditorOpen = true
            },
        )
    }
    if (billExportGuideTarget == BillExportGuideTarget.WECHAT) {
        val verifiedEmail = emailAccounts.firstOrNull {
            it.verificationStatus == EmailVerificationStatus.VERIFIED.name
        }?.email
        WechatExportGuideDialog(
            verifiedEmail = verifiedEmail,
            onDismiss = { billExportGuideTarget = null },
            onLaunchWechat = {
                billExportGuideTarget = null
                if (!verifiedEmail.isNullOrBlank()) {
                    val clipboard = context.getSystemService(ClipboardManager::class.java)
                    clipboard?.setPrimaryClip(ClipData.newPlainText("收件邮箱", verifiedEmail))
                }
                if (WechatBillExportLauncher.launch(context)) {
                    snackbarScope.launch {
                        snackbar.showSnackbar(
                            if (!verifiedEmail.isNullOrBlank()) {
                                "已复制收件邮箱，请进入微信「我 → 服务 → 钱包 → 账单 → … → 账单下载」"
                            } else {
                                "已打开微信，请进入“我 → 服务 → 钱包 → 账单”"
                            },
                        )
                    }
                } else {
                    snackbarScope.launch { snackbar.showSnackbar("未检测到微信，请先安装微信后再试") }
                }
            },
            onOpenEmailSettings = {
                billExportGuideTarget = null
                vm.selectTab(FinanceTab.SETTINGS)
                emailEditorAccountId = null
                emailEditorOpen = true
            },
        )
    }
    val cmbGuideKind = when (billExportGuideTarget) {
        BillExportGuideTarget.CMB_CREDIT_CARD -> CmbExportKind.CREDIT_CARD
        BillExportGuideTarget.CMB_STATEMENT -> CmbExportKind.STATEMENT
        else -> null
    }
    cmbGuideKind?.let { kind ->
        CmbExportGuideDialog(
            kind = kind,
            onDismiss = { billExportGuideTarget = null },
            onLaunchCmb = {
                billExportGuideTarget = null
                val opened = if (kind == CmbExportKind.CREDIT_CARD) {
                    CmbBillExportLauncher.launchCreditCard(context)
                } else {
                    CmbBillExportLauncher.launchStatement(context)
                }
                if (opened) {
                    snackbarScope.launch {
                        snackbar.showSnackbar(
                            if (kind == CmbExportKind.CREDIT_CARD) "已尝试打开掌上生活账单入口，请查看账单明细并导出"
                            else "已打开招商银行，请进入“账户总览 → 选择账户 → 交易明细”",
                        )
                    }
                } else {
                    val appName = if (kind == CmbExportKind.CREDIT_CARD) "掌上生活" else "招商银行 App"
                    val packageName = if (kind == CmbExportKind.CREDIT_CARD) {
                        CmbBillExportLauncher.CMB_LIFE_PACKAGE
                    } else {
                        CmbBillExportLauncher.CMB_BANK_PACKAGE
                    }
                    val message = if (CmbBillExportLauncher.isDisabled(context, packageName)) {
                        "$appName 被手机支付安全策略暂时停用，请关闭 USB 调试后重新打开 $appName，再回到这里重试"
                    } else {
                        "未检测到$appName，请先安装后再试"
                    }
                    snackbarScope.launch { snackbar.showSnackbar(message) }
                }
            },
            onOpenEmailSettings = {
                billExportGuideTarget = null
                vm.selectTab(FinanceTab.SETTINGS)
                emailEditorAccountId = null
                emailEditorOpen = true
            },
        )
    }
    if (emailSetupPromptOpen) {
        AlertDialog(
            onDismissRequest = {
                emailSetupPromptOpen = false
                emailSetupPromptDismissed = true
            },
            title = { Text("配置账单邮箱") },
            text = {
                Text(
                    "绑定邮箱后，App 可以监控支付宝、微信或招商银行发来的账单附件并自动导入。" +
                        "首次绑定需要应用专用密码，已有本地文件导入不受影响。",
                )
            },
            confirmButton = {
                TextButton(onClick = {
                    emailSetupPromptOpen = false
                    emailSetupPromptDismissed = true
                    emailEditorAccountId = null
                    emailEditorOpen = true
                }) { Text("现在配置") }
            },
            dismissButton = {
                TextButton(onClick = {
                    emailSetupPromptOpen = false
                    emailSetupPromptDismissed = true
                }) { Text("稍后设置") }
            },
        )
    }
    unlockAttachmentTarget?.let { target ->
        UnlockEmailAttachmentDialog(
            attachment = target,
            busy = emailBusy,
            errorMessage = unlockAttachmentError,
            onDismiss = {
                unlockAttachmentTarget = null
                unlockAttachmentError = null
            },
            onConfirmPassword = { pwd ->
                unlockAttachmentError = null
                vm.unlockPendingEmailAttachment(target.attachmentSha256, pwd) { result ->
                    result.onSuccess {
                        unlockAttachmentTarget = null
                        unlockAttachmentError = null
                    }.onFailure { err ->
                        unlockAttachmentError = err.message ?: "解压失败，请核对解压码"
                    }
                }
            },
        )
    }
    if (emailEditorOpen) {
        EmailAccountEditorDialog(
            account = emailAccounts.firstOrNull { it.accountId == emailEditorAccountId },
            busy = emailBusy,
            onDismiss = {
                emailEditorOpen = false
                emailEditorAccountId = null
            },
            onSave = { draft ->
                val accountId = emailEditorAccountId
                if (accountId == null) vm.addEmailAccount(draft) else vm.updateEmailAccount(accountId, draft)
            },
        )
    }
    if (maintenanceOpen) {
        MaintenanceSheet(
            state = state,
            records = maintenanceLog,
            onDismiss = { maintenanceOpen = false },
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
}

@Composable
internal fun ImportDeleteDialog(
    preview: ImportDeletePreview,
    mode: ImportDeleteMode,
    deleting: Boolean = false,
    onMode: (ImportDeleteMode) -> Unit,
    onConfirm: () -> Unit,
    onDismiss: () -> Unit,
) {
    // 审计 I-04：删除账单及交易不可撤销，必须显式确认后果后才能点「确认删除」。
    var acknowledged by rememberSaveable(preview.attemptId, mode) { mutableStateOf(false) }
    val hasDeletableBill = preview.documentId != null
    val effectiveMode = if (hasDeletableBill) mode else ImportDeleteMode.RECORD_ONLY
    val needsAck = effectiveMode == ImportDeleteMode.BILL_AND_TRANSACTIONS
    val disabledReason = when {
        deleting -> null
        needsAck && !acknowledged -> "请先勾选上方「我已了解」确认项后再删除"
        else -> null
    }
    AlertDialog(
        onDismissRequest = { if (!deleting) onDismiss() },
        title = { Text("确认删除导入任务") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Column(
                    Modifier.heightIn(max = 360.dp).verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Text("${providerText(preview.providerId)} · ${preview.fileName}", style = MaterialTheme.typography.titleSmall)
                    preview.originalRange?.takeIf { it.isNotBlank() }?.let { Text("账单覆盖：$it", style = MaterialTheme.typography.bodySmall) }
                    if (preview.sharedDocument) {
                        Text(
                            "该原始文件被 ${preview.referencingAttemptCount} 个导入任务共享。本次仅移除当前导入任务，关联的 ${preview.transactionCount} 笔交易和原始文件仍会保留。",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.primary,
                        )
                    } else {
                        Text("将影响 ${preview.transactionCount} 笔交易、${preview.rawRecordCount} 条原始行、${preview.linkedCount} 条关联、${preview.splitCount} 个拆分项。", style = MaterialTheme.typography.bodySmall)
                    }
                    Text("请选择删除范围。删除账单及交易不可恢复，关联的退款和同账关系会解除。", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
                    ImportDeleteMode.entries.forEach { item ->
                        val optionEnabled = !deleting && when (item) {
                            ImportDeleteMode.RECORD_ONLY -> true
                            ImportDeleteMode.BILL_AND_TRANSACTIONS -> hasDeletableBill
                        }
                        Row(
                            Modifier.fillMaxWidth()
                                .clickable(enabled = optionEnabled) { onMode(item); acknowledged = false }
                                .testTag("import-delete-mode-${item.name}"),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            RadioButton(selected = effectiveMode == item, onClick = { onMode(item); acknowledged = false }, enabled = optionEnabled)
                            Text(
                                when (item) {
                                    ImportDeleteMode.RECORD_ONLY -> "仅删除导入任务（保留交易和原始文件）"
                                    ImportDeleteMode.BILL_AND_TRANSACTIONS -> "删除账单及其关联交易（不可恢复）"
                                },
                                style = MaterialTheme.typography.bodyMedium,
                                color = if (optionEnabled) MaterialTheme.colorScheme.onSurface else MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }
                    if (!hasDeletableBill) {
                        Text("本次导入未生成关联账单，仅可删除导入任务。", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                    if (needsAck) {
                        Row(
                            Modifier.fillMaxWidth().clickable(enabled = !deleting) { acknowledged = !acknowledged }.testTag("import-delete-ack"),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Checkbox(checked = acknowledged, onCheckedChange = { acknowledged = it }, enabled = !deleting)
                            Text("我已了解：这笔删除不可撤销，退款/同账关联会解除。", style = MaterialTheme.typography.bodySmall)
                        }
                    }
                    LedgerSectionTitle("文件来源")
                    Text("原始文件：${preview.localPath.ifBlank { "未保存" }}", style = MaterialTheme.typography.bodySmall)
                    preview.documentId?.let { Text("源文档：$it", style = MaterialTheme.typography.bodySmall) }
                }
                disabledReason?.let {
                    Text(it, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.error)
                }
            }
        },
        confirmButton = {
            Button(onClick = onConfirm, enabled = !deleting && (!needsAck || acknowledged)) {
                Text(if (deleting) "正在删除…" else "确认删除")
            }
        },
        dismissButton = { TextButton(onClick = onDismiss, enabled = !deleting) { Text("取消") } },
    )
}

/**
 * v0.13.29：多选批量删除的确认框。
 *
 * 与单条删除的区别只在**影响面是合计值**：用户点「删除 7 份」时，
 * 必须先看到合计多少笔交易、多少条关联、多少份共享原始文件，
 * 否则这个按钮就是一把没有刻度的刀。
 */
@Composable
internal fun BatchImportDeleteDialog(
    state: MainViewModel.BatchImportDeleteState,
    onMode: (ImportDeleteMode) -> Unit,
    onConfirm: () -> Unit,
    onDismiss: () -> Unit,
) {
    var acknowledged by rememberSaveable(state.attemptIds.size, state.mode) { mutableStateOf(false) }
    val needsAck = state.mode == ImportDeleteMode.BILL_AND_TRANSACTIONS
    val disabledReason = when {
        state.running || state.loading -> null
        state.previews.isEmpty() -> "未找到可删除的导入任务，请取消后刷新列表"
        needsAck && !acknowledged -> "请先勾选上方「我已了解」确认项后再删除"
        else -> null
    }
    AlertDialog(
        onDismissRequest = { if (!state.running) onDismiss() },
        title = { Text("删除 ${state.attemptIds.size} 个导入任务") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Column(
                    Modifier.heightIn(max = 360.dp).verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    if (state.loading) {
                        Text("正在统计影响面…", style = MaterialTheme.typography.bodySmall)
                    } else {
                        Text(
                            "合计涉及 ${state.transactionCount} 笔交易、${state.rawRecordCount} 条原始行、" +
                                "${state.linkedCount} 条关联、${state.splitCount} 个拆分项。",
                            style = MaterialTheme.typography.bodySmall,
                        )
                        if (state.sharedCount > 0) {
                            Text(
                                "其中 ${state.sharedCount} 个任务的原始文件仍被其他导入记录共享；若仍有未选中的任务引用同一文件，对应共享文件及交易会保留。",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.primary,
                            )
                        }
                    }
                    Text(
                        "请选择删除范围。取消不做任何改动；删除账单及交易不可恢复，关联的退款/同账关系会解除。",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error,
                    )
                    ImportDeleteMode.entries.forEach { item ->
                        val enabled = !state.running && when (item) {
                            ImportDeleteMode.RECORD_ONLY -> true
                            ImportDeleteMode.BILL_AND_TRANSACTIONS -> state.hasDeletableBill
                        }
                        Row(
                            Modifier.fillMaxWidth()
                                .clickable(enabled = enabled) { onMode(item); acknowledged = false }
                                .testTag("batch-import-delete-mode-${item.name}"),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            RadioButton(selected = state.mode == item, onClick = { onMode(item); acknowledged = false }, enabled = enabled)
                            Text(
                                when (item) {
                                    ImportDeleteMode.RECORD_ONLY -> "仅删除导入任务（保留交易和原始文件）"
                                    ImportDeleteMode.BILL_AND_TRANSACTIONS -> "删除账单及其关联交易（不可恢复）"
                                },
                                style = MaterialTheme.typography.bodyMedium,
                                color = if (enabled) MaterialTheme.colorScheme.onSurface else MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }
                    if (!state.loading && !state.hasDeletableBill) {
                        Text("所选任务没有可删除的账单，仅可删除导入任务。", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                    if (needsAck) {
                        Row(
                            Modifier.fillMaxWidth()
                                .clickable(enabled = !state.running) { acknowledged = !acknowledged }
                                .testTag("batch-import-delete-ack"),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Checkbox(checked = acknowledged, onCheckedChange = { acknowledged = it }, enabled = !state.running)
                            Text("我已了解：这些删除不可撤销，退款/同账关联会解除。", style = MaterialTheme.typography.bodySmall)
                        }
                    }
                    if (!state.loading && state.previews.isNotEmpty()) {
                        LedgerSectionTitle("涉及的文件")
                        state.previews.forEach { file ->
                            val tag = if (file.sharedDocument) "（共享文件）" else ""
                            Text("${providerText(file.providerId)} · ${file.fileName}$tag", style = MaterialTheme.typography.bodySmall)
                        }
                    }
                }
                disabledReason?.let {
                    Text(it, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.error)
                }
            }
        },
        confirmButton = {
            Button(
                onClick = onConfirm,
                enabled = !state.running && !state.loading &&
                    state.previews.isNotEmpty() && (!needsAck || acknowledged),
            ) { Text(if (state.running) "正在删除…" else "确认删除") }
        },
        dismissButton = { TextButton(onClick = onDismiss, enabled = !state.running) { Text("取消") } },
    )
}

@Composable
private fun FinanceNavigation(
    selectedTab: FinanceTab,
    onSelect: (FinanceTab) -> Unit,
    organizeAttention: Int?,
    historyAttention: Int?,
    importAttention: Boolean,
) {
    val scheme = MaterialTheme.colorScheme
    Column(Modifier.fillMaxWidth().background(scheme.surface).navigationBarsPadding()) {
        HorizontalDivider(color = scheme.outlineVariant)
        Row(
            Modifier.fillMaxWidth().selectableGroup().testTag("finance-bottom-navigation")
                .padding(vertical = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            FinanceTab.entries.forEach { tab ->
                val selected = tab == selectedTab
                val icon = when (tab) {
                    FinanceTab.TRANSACTIONS -> LedgerGlyph.Book
                    FinanceTab.STATISTICS -> LedgerGlyph.Stats
                    FinanceTab.ORGANIZE -> LedgerGlyph.Layers
                    FinanceTab.IMPORT -> LedgerGlyph.Import
                    FinanceTab.HISTORY -> LedgerGlyph.History
                    FinanceTab.SETTINGS -> LedgerGlyph.Settings
                }
                val attention = when (tab) {
                    FinanceTab.ORGANIZE -> organizeAttention
                    FinanceTab.HISTORY -> historyAttention
                    FinanceTab.IMPORT -> if (importAttention) 1 else null
                    else -> null
                }
                val ink = if (selected) scheme.primary else scheme.onSurfaceVariant
                Column(
                    Modifier.weight(1f).clip(MaterialTheme.shapes.medium)
                        .selectable(selected, role = Role.Tab, onClick = { onSelect(tab) })
                        .semantics {
                            if (attention != null) stateDescription = "有 ${attention} 项待处理"
                        }
                        .testTag("bottom-nav-${tab.name.lowercase()}")
                        .heightIn(min = 56.dp).padding(vertical = 4.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.Center,
                ) {
                    Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) {
                        Box(
                            Modifier.width(44.dp).height(30.dp)
                                .background(
                                    if (selected) scheme.primaryContainer else androidx.compose.ui.graphics.Color.Transparent,
                                    MaterialTheme.shapes.medium,
                                ),
                            contentAlignment = Alignment.Center,
                        ) {
                            LedgerIcon(icon, if (selected) scheme.onPrimaryContainer else ink, Modifier.size(22.dp))
                        }
                        if (attention != null) {
                            Text(
                                if (attention > 9) "9+" else attention.toString(),
                                Modifier.align(Alignment.TopEnd).padding(end = 2.dp)
                                    .background(scheme.error, RoundedCornerShape(8.dp))
                                    .padding(horizontal = 3.dp),
                                color = scheme.onError,
                                style = MaterialTheme.typography.labelSmall,
                                maxLines = 1,
                            )
                        }
                    }
                    Text(
                        tab.label, Modifier.padding(top = 2.dp), color = ink,
                        style = MaterialTheme.typography.labelSmall,
                        fontWeight = if (selected) FontWeight.Bold else FontWeight.Medium,
                    )
                }
            }
        }
    }
}

@Composable
private fun ImportTab(
    state: MainUiState,
    counts: DatabaseCounts,
    vm: MainViewModel,
    bulk: BulkImportSession? = null,
    folderPick: FolderPickState? = null,
    pendingEmailAttachments: List<EmailAttachmentImportEntity> = emptyList(),
    emailBusy: Boolean = false,
    onUnlockPendingEmail: (EmailAttachmentImportEntity) -> Unit = {},
    onDismissPendingEmail: (String) -> Unit = {},
    onPickFile: (ProviderKey) -> Unit,
    onOpenAlipay: () -> Unit,
    onOpenWechat: () -> Unit,
    onOpenCmb: (CmbExportKind) -> Unit,
    onPickFiles: (ProviderKey) -> Unit = {},
    onPickFolder: (ProviderKey) -> Unit = {},
    onManageImports: () -> Unit = {},
) {
    Column(
        Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(LedgerPagePadding),
        verticalArrangement = Arrangement.spacedBy(LedgerSectionGap),
    ) {
        LedgerHeader("导入账单")
        if (pendingEmailAttachments.isNotEmpty() && !state.demoMode) {
            PendingEncryptedAttachmentsSection(
                pendingAttachments = pendingEmailAttachments,
                busy = emailBusy,
                onUnlock = onUnlockPendingEmail,
                onDismiss = onDismissPendingEmail,
            )
        }
        if (state.preview != null || bulk?.hasAttention == true) {
            Surface(
                Modifier.fillMaxWidth().testTag("import-attention-summary"),
                shape = RoundedCornerShape(12.dp),
                color = MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.55f),
                border = androidx.compose.foundation.BorderStroke(1.dp, MaterialTheme.colorScheme.primary.copy(alpha = 0.35f)),
            ) {
                Text(
                    when {
                        state.preview != null -> "有 1 份账单待确认导入"
                        bulk?.parsing == true -> "正在解析 ${bulk.total} 份账单"
                        bulk?.committing == true -> "正在写入批量账单"
                        (bulk?.readyCount ?: 0) > 0 -> "有 ${bulk?.readyCount} 份账单待确认导入"
                        else -> "有 ${bulk?.failedCount ?: 0} 份账单未导入"
                    },
                    Modifier.padding(horizontal = 14.dp, vertical = 10.dp),
                    style = MaterialTheme.typography.titleSmall,
                    color = MaterialTheme.colorScheme.primary,
                )
            }
        }
        state.preview?.let { PreviewCard(it, state.busy, vm) }
        folderPick?.let { FolderPickPanel(it, vm) }
        ContentCard {
            Text("本地文件", style = MaterialTheme.typography.titleMedium)
            LedgerSegments {
                listOf(ProviderKey.WECHAT, ProviderKey.ALIPAY, ProviderKey.CMB).forEach { provider ->
                    LedgerSegment(
                        label = provider.label,
                        selected = state.provider == provider,
                        enabled = !state.busy && state.preview == null,
                        onClick = { vm.selectProvider(provider) },
                        modifier = Modifier.testTag("import-provider-${provider.name}"),
                    )
                }
            }
            Text(
                if (state.provider == ProviderKey.CMB) "支持招商银行六列带文字层的交易流水 PDF" else "支持 CSV、TSV、XLSX 账单",
                style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            PButtonPrimary(
                onClick = { onPickFiles(state.provider) },
                modifier = Modifier.fillMaxWidth().testTag("import-bulk-pick"),
                enabled = !state.busy && state.preview == null,
            ) {
                LedgerActionLabel(
                    LedgerGlyph.Files,
                    if (bulk == null) "选择文件 · 可多选"
                    else "继续添加账单文件（已选 ${bulk.total} 份）",
                )
            }
            PButtonSecondary(
                onClick = { onPickFile(state.provider) }, modifier = Modifier.fillMaxWidth(),
                enabled = !state.busy && state.preview == null && !state.demoMode,
            ) {
                LedgerActionLabel(
                    LedgerGlyph.File,
                    if (state.demoMode) "退出演示后可导入个人账单" else "选择单个账单文件",
                )
            }
            PButtonSecondary(
                onClick = { onPickFolder(state.provider) },
                modifier = Modifier.fillMaxWidth().testTag("import-folder-pick"),
                enabled = !state.busy && state.preview == null,
            ) { LedgerActionLabel(LedgerGlyph.Folder, "扫描文件夹") }
            if (state.statusMessage.isNotBlank() && !state.statusMessage.startsWith("微信 / 支付宝支持")) {
                Text(
                    state.statusMessage,
                    style = MaterialTheme.typography.bodySmall,
                    color = if (state.statusMessage.contains("失败") || state.statusMessage.contains("无法") || state.statusMessage.contains("错误")) {
                        MaterialTheme.colorScheme.error
                    } else {
                        MaterialTheme.colorScheme.onSurfaceVariant
                    },
                )
            }
        }
        bulk?.let { BulkImportPanel(it, vm) }
        ContentCard {
            var platformSource by rememberSaveable(state.provider) { mutableStateOf(state.provider) }
            Text("从平台获取账单", style = MaterialTheme.typography.titleMedium)
            LedgerSegments {
                listOf(ProviderKey.WECHAT, ProviderKey.ALIPAY, ProviderKey.CMB).forEach { provider ->
                    LedgerSegment(
                        label = provider.label,
                        selected = platformSource == provider,
                        enabled = !state.busy && state.preview == null,
                        onClick = { platformSource = provider },
                    )
                }
            }
            if (platformSource == ProviderKey.ALIPAY) {
                PButtonSecondary(
                    onClick = onOpenAlipay,
                    enabled = !state.busy && state.preview == null && !state.demoMode,
                    modifier = Modifier.fillMaxWidth().testTag("import-alipay-open-bill"),
                ) { Text("打开支付宝并开具账单") }
                Text(
                    "导出格式：CSV / ZIP（含加密 CSV）。在支付宝内确认时间范围、邮箱和支付验证；邮件可由已验证邮箱自动导入。",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.testTag("import-alipay-export-help"),
                )
            }
            if (platformSource == ProviderKey.WECHAT) {
                PButtonSecondary(
                    onClick = onOpenWechat,
                    enabled = !state.busy && state.preview == null && !state.demoMode,
                    modifier = Modifier.fillMaxWidth().testTag("import-wechat-open-bill"),
                ) { Text("打开微信并申请账单") }
                Text(
                    "导出格式：CSV / XLSX / ZIP。在微信内完成时间范围、收件邮箱和身份验证；邮件到达后自动导入。",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.testTag("import-wechat-export-help"),
                )
            }
            if (platformSource == ProviderKey.CMB) {
                PButtonSecondary(
                    onClick = { onOpenCmb(CmbExportKind.STATEMENT) },
                    enabled = !state.busy && state.preview == null && !state.demoMode,
                    modifier = Modifier.fillMaxWidth().testTag("import-cmb-open-statement"),
                ) { Text("打开招商银行并查看交易明细") }
                PButtonSecondary(
                    onClick = { onOpenCmb(CmbExportKind.CREDIT_CARD) },
                    enabled = !state.busy && state.preview == null && !state.demoMode,
                    modifier = Modifier.fillMaxWidth().testTag("import-cmb-open-credit-card"),
                ) { Text("打开掌上生活并申请信用卡账单") }
                Text(
                    "导出格式：带文字层的交易流水 PDF / 信用卡对账邮件。两者都可由已验证邮箱自动导入。",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.testTag("import-cmb-export-help"),
                )
            }
        }
        ContentCard {
            LedgerSectionHeading("邮箱自动导入", "绑定并验证邮箱后，自动识别并导入邮件中的 CSV、XLSX、ZIP 及招行 PDF / 信用卡账单。")
            PButtonSecondary(onClick = { vm.selectTab(FinanceTab.SETTINGS) }, modifier = Modifier.fillMaxWidth()) {
                LedgerActionLabel(LedgerGlyph.Mail, "管理账单邮箱")
            }
        }
        // 二期 S6 选项 A：底部改为紧凑状态与单行尾注链接，收回 ~140dp 高度且保留导错删账直达路径。
        Column(Modifier.fillMaxWidth().padding(horizontal = 4.dp), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(
                "已保存在手机：${counts.documents} 份源文件 · ${counts.events} 笔去重后交易（共 ${counts.attempts} 个导入任务）",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            if (counts.attempts > 0) {
                TextButton(
                    onClick = onManageImports,
                    contentPadding = androidx.compose.foundation.layout.PaddingValues(horizontal = 0.dp, vertical = 2.dp),
                    modifier = Modifier.testTag("import-manage-imports"),
                ) {
                    Text("导错了？去导入历史多选删除 ›", style = MaterialTheme.typography.labelMedium)
                }
            }
        }
        // v0.13.18：外观 / 数据维护与诊断 / 支持与说明 / 演示模式已全部移出导入页 ——
        // 前三个搬进「设置」，演示模式直接删除。
        Spacer(Modifier.height(12.dp))
    }
}

@Composable
internal fun AlipayExportGuideDialog(
    onDismiss: () -> Unit,
    onLaunchAlipay: () -> Unit = {},
    onOpenEmailSettings: () -> Unit = {},
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("支付宝开具账单") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("请打开支付宝并按以下步骤申请流水证明：")
                Text("1. 在账单页点击右上角“…”")
                Text("2. 选择“开具交易流水证明”")
                Text("3. 选择“用于个人对账（Excel）”并点击申请")
                Text("4. 选择时间范围；有选项时勾选交易对手和商品说明")
                Text("5. 填写邮箱并完成身份/支付验证")
                Text("邮件收到 CSV 或 ZIP 后，可由已验证邮箱自动监控导入，也可以回到本 App 手动选择文件。")
            }
        },
        confirmButton = {
            Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                TextButton(onClick = onLaunchAlipay) { Text("打开支付宝") }
                TextButton(onClick = onOpenEmailSettings) { Text("配置收件邮箱") }
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("知道了") }
        },
    )
}

/**
 * v0.13.24 文件夹勾选面板：扫描出的账单文件默认全选，用户取消不想要的那几份。
 *
 * 这是「不想一个个点文件名」的答案 —— 系统选择器里只点一次目录，回来自动全选。
 */
@Composable
private fun FolderPickPanel(pick: FolderPickState, vm: MainViewModel) {
    ContentCard {
        Text("选择要导入的文件", style = MaterialTheme.typography.titleMedium)
        Text(
            pick.folderName,
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.testTag("folder-pick-name"),
        )
        when {
            pick.error != null -> Text(
                pick.error,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.error,
                modifier = Modifier.testTag("folder-pick-error"),
            )
            pick.files.isEmpty() && pick.folderName == "正在扫描…" ->
                Text("正在扫描文件夹…", style = MaterialTheme.typography.bodySmall)
            pick.files.isEmpty() -> Text(
                "这个文件夹里没有找到 .csv / .pdf / .xlsx 账单文件。换一个文件夹，或直接「手动多选文件」。",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            else -> {
                Text(
                    "找到 ${pick.files.size} 份账单文件，已选 ${pick.selectedCount} 份",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.testTag("folder-pick-summary"),
                )
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    TextButton(
                        onClick = { vm.selectAllFolderFiles(!pick.allSelected) },
                        modifier = Modifier.testTag("folder-pick-toggle-all"),
                    ) { Text(if (pick.allSelected) "全不选" else "全选") }
                }
                HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                pick.files.forEach { file ->
                    val checked = file.uri.toString() in pick.selected
                    Row(
                        Modifier
                            .fillMaxWidth()
                            .clickable { vm.toggleFolderFile(file.uri.toString()) }
                            .testTag("folder-pick-row:${file.name}"),
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Checkbox(checked = checked, onCheckedChange = { vm.toggleFolderFile(file.uri.toString()) })
                        Column(Modifier.weight(1f)) {
                            Text(file.relativePath, style = MaterialTheme.typography.bodyMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
                            val size = FolderScanner.sizeLabel(file.sizeBytes)
                            if (size.isNotEmpty()) {
                                Text(size, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                            }
                        }
                    }
                }
                if (pick.truncated) {
                    Text(
                        "目录里文件较多，只列出前 ${FolderScanner.MAX_SCAN} 份；其余请换一个更具体的子目录。",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                PButtonPrimary(
                    onClick = { vm.importSelectedFolderFiles() },
                    modifier = Modifier.fillMaxWidth().testTag("folder-pick-import"),
                    enabled = pick.selectedCount > 0,
                ) { Text("导入选中的 ${pick.selectedCount} 份") }
            }
        }
        TextButton(onClick = { vm.dismissFolderPick() }, modifier = Modifier.fillMaxWidth()) { Text("取消") }
    }
}

/**
 * v0.13.23 批量导入面板。
 *
 * 每份文件一行，状态从「等待解析」一路走到「已导入」或「未导入」；
 * 底部固定给出「全部导入（N 份待确认）」。任何一份失败都不会让整批静默消失。
 */
@Composable
private fun BulkImportPanel(session: BulkImportSession, vm: MainViewModel) {
    ContentCard {
        Text("批量导入", style = MaterialTheme.typography.titleMedium)
        Text(
            if (session.parsing) {
                "正在解析第 ${session.parsedCount.coerceAtMost(session.total)} / ${session.total} 份…"
            } else {
                session.summary()
            },
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.testTag("bulk-import-summary"),
        )
        if (session.parsing || session.committing) LinearProgressIndicator(Modifier.fillMaxWidth())

        HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
        session.items.forEach { item ->
            Column(
                Modifier.fillMaxWidth().testTag("bulk-import-row:${item.queueId}"),
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                Text(
                    item.fileName.ifBlank { "（读取中…）" },
                    style = MaterialTheme.typography.bodyMedium,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
                val detail = when (item.state) {
                    BulkImportState.READY -> item.preview?.let {
                        "识别 ${it.parsedCount} 笔 · 将跳过 ${it.duplicateExistingCount} 笔重复" +
                            (if (it.invalidCount > 0) " · ${it.invalidCount} 条未识别" else "")
                    } ?: "待确认"
                    BulkImportState.IMPORTED -> buildString {
                        append("新增 ${item.insertedEvents} 条")
                        if (item.skippedExisting > 0) append(" · 跳过 ${item.skippedExisting} 条")
                        item.message?.let { append(" · $it") }
                    }
                    BulkImportState.FAILED -> item.message ?: "未导入"
                    else -> item.state.label
                }
                Text(
                    detail,
                    style = MaterialTheme.typography.bodySmall,
                    color = when (item.state) {
                        BulkImportState.FAILED -> MaterialTheme.colorScheme.error
                        BulkImportState.IMPORTED -> MaterialTheme.colorScheme.primary
                        else -> MaterialTheme.colorScheme.onSurfaceVariant
                    },
                    modifier = Modifier.testTag("bulk-import-detail:${item.queueId}"),
                )
                when (item.state) {
                    BulkImportState.READY -> Row(
                        Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End),
                    ) {
                        TextButton(
                            onClick = { vm.cancelBulkItem(item.queueId) },
                            enabled = !session.committing,
                        ) { Text("放弃") }
                        TextButton(
                            onClick = { vm.commitBulkItem(item.queueId) },
                            enabled = !session.committing,
                            modifier = Modifier.testTag("bulk-import-commit:${item.queueId}"),
                        ) { Text("导入这份") }
                    }
                    BulkImportState.FAILED, BulkImportState.IMPORTED -> Row(
                        Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.End,
                    ) {
                        TextButton(
                            onClick = { vm.removeBulkItem(item.queueId) },
                            enabled = !session.committing,
                        ) { Text("移除") }
                    }
                    else -> Unit
                }
            }
        }

        HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
        PButtonPrimary(
            onClick = { vm.commitAllBulkReady() },
            modifier = Modifier.fillMaxWidth().testTag("bulk-import-commit-all"),
            enabled = !session.committing && !session.parsing && session.readyCount > 0,
        ) { Text(if (session.committing) "正在写入…" else "全部导入（${session.readyCount} 份待确认）") }
        TextButton(
            onClick = { vm.dismissBulkImport() },
            enabled = !session.committing,
            modifier = Modifier.fillMaxWidth(),
        ) { Text(if (session.importedCount > 0) "关闭" else "取消批量导入") }
    }
}

@Composable
internal fun ContentCard(content: @Composable androidx.compose.foundation.layout.ColumnScope.() -> Unit) {
    LedgerCard(modifier = Modifier.fillMaxWidth(), content = content)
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
