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
import com.relos.personalfinance.sync.EmailSyncNotifier
import kotlinx.coroutines.launch

private enum class BillExportGuideTarget {
    ALIPAY,
    WECHAT,
    CMB_STATEMENT,
    CMB_CREDIT_CARD,
}

class MainActivity : ComponentActivity() {
    private val pendingNotificationTab = mutableStateOf<FinanceTab?>(null)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        handleNotificationIntent(intent)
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
                    pendingOpenTab = pendingNotificationTab.value,
                    onConsumePendingOpenTab = { pendingNotificationTab.value = null },
                )
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleNotificationIntent(intent)
    }

    private fun handleNotificationIntent(intent: Intent?) {
        val tabName = intent?.getStringExtra(EmailSyncNotifier.EXTRA_OPEN_TAB) ?: return
        FinanceTab.entries.firstOrNull { it.name == tabName }?.let { target ->
            pendingNotificationTab.value = target
            intent.removeExtra(EmailSyncNotifier.EXTRA_OPEN_TAB)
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
    pendingOpenTab: FinanceTab? = null,
    onConsumePendingOpenTab: () -> Unit = {},
    vm: MainViewModel = viewModel(),
) {
    val state by vm.state.collectAsStateWithLifecycle()
    val installUpdate = rememberUpdateInstaller { vm.selectTab(FinanceTab.SETTINGS) }
    val emailAccounts by vm.emailAccounts.collectAsStateWithLifecycle()
    val pendingEmailAttachments by vm.pendingEmailAttachments.collectAsStateWithLifecycle()
    val emailBusy by vm.emailBusy.collectAsStateWithLifecycle()
    var unlockAttachmentTarget by remember { mutableStateOf<EmailAttachmentImportEntity?>(null) }
    var unlockAttachmentError by remember { mutableStateOf<String?>(null) }
    val snapshot by vm.ledger.collectAsStateWithLifecycle()
    val batchImportDelete by vm.batchImportDelete.collectAsStateWithLifecycle()
    val reconciliation by vm.reconciliation.collectAsStateWithLifecycle()
    val rawRefundReview by vm.refundReview.collectAsStateWithLifecycle()
    val rawSameTransactions by vm.sameTransactions.collectAsStateWithLifecycle()
    val returnTab by vm.returnTab.collectAsStateWithLifecycle()
    val transactionBackFilters by vm.transactionBackFilters.collectAsStateWithLifecycle()
    val visibleSnapshot = if (snapshot.demoMode == state.demoMode) snapshot else LedgerSnapshot(state.demoMode)

    LaunchedEffect(pendingOpenTab) {
        if (pendingOpenTab != null) {
            vm.selectTab(pendingOpenTab)
            onConsumePendingOpenTab()
        }
    }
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
                    FinanceTab.TRANSACTIONS -> TransactionsTabHost(
                        vm = vm,
                        state = state,
                        listState = transactionsListState,
                        onOpenDetails = {
                            details = it
                            vm.explainRecord(it)
                            vm.loadRefundBreakdown(it.eventId)
                            vm.loadRuleDiagnosis(it.eventId)
                        },
                        onOpenCategory = { categoryEdit = it },
                        onOpenSelfTransfer = { transferEdit = it },
                    )
                    FinanceTab.STATISTICS -> StatisticsTabHost(
                        vm = vm,
                        demoMode = state.demoMode,
                        listState = statisticsListState,
                        merchantConfigOpen = merchantConfigOpen,
                        onMerchantConfigOpen = { merchantConfigOpen = it },
                    )
                    FinanceTab.ORGANIZE -> OrganizeTabHost(
                        vm = vm,
                        sameTransactions = sameTransactions,
                        refundReview = refundReview,
                        initialMode = organizeInitialMode,
                        autoRuleConfigOpen = autoRuleConfigOpen,
                        onAutoRuleConfigOpen = { autoRuleConfigOpen = it },
                        reconciliationRuleConfigOpen = reconciliationRuleConfigOpen,
                        onReconciliationRuleConfigOpen = { reconciliationRuleConfigOpen = it },
                        capitalRuleCatalogOpen = capitalRuleCatalogOpen,
                        capitalRuleHighlight = capitalRuleHighlight,
                        onOpenCapitalRuleCatalog = {
                            capitalRuleHighlight = null
                            capitalRuleCatalogOpen = true
                        },
                        onCloseCapitalRuleCatalog = {
                            capitalRuleCatalogOpen = false
                            capitalRuleHighlight = null
                            val back = catalogReturnEvent
                            catalogReturnEvent = null
                            if (back != null) {
                                details = back
                                vm.selectTab(FinanceTab.TRANSACTIONS)
                                vm.explainRecord(back)
                                vm.loadRefundBreakdown(back.eventId)
                                vm.loadRuleDiagnosis(back.eventId)
                            }
                        },
                    )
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
                    FinanceTab.HISTORY -> HistoryTabHost(
                        vm = vm,
                        visibleSnapshot = visibleSnapshot,
                    )
                    // v0.13.18 / 二期 L8+S1：设置主页保持轻量，只读诊断工具统一收拢到 LedgerDiagnosticsScreen。
                    FinanceTab.SETTINGS -> SettingsTabHost(
                        vm = vm,
                        themeMode = themeMode,
                        onThemeMode = onThemeMode,
                        installUpdate = installUpdate,
                        refundReview = refundReview,
                        diagnosticsOpen = diagnosticsOpen,
                        onDiagnosticsOpen = { diagnosticsOpen = it },
                        onOpenMaintenance = { maintenanceOpen = true },
                        onOpenEmailEditor = { accountId ->
                            emailEditorAccountId = accountId
                            emailEditorOpen = true
                        },
                        onUnlockPendingEmail = { item ->
                            unlockAttachmentError = null
                            unlockAttachmentTarget = item
                        },
                    )
                    }
                }
            }
        }
    }
    details?.let { original ->
        TransactionDetailSheetHost(
            vm = vm,
            demoMode = state.demoMode,
            original = original,
            onDismiss = { details = null },
            onEditCategory = { categoryEdit = it },
            onEditSelfTransfer = { transferEdit = it },
            onEditSplit = { splitEdit = it },
            onOpenRuleCatalog = { event, ruleId ->
                catalogReturnEvent = event
                details = null
                capitalRuleHighlight = ruleId
                capitalRuleCatalogOpen = true
                vm.selectTab(FinanceTab.ORGANIZE)
            },
        )
    }
    categoryEdit?.let { original ->
        CategoryEditSheetHost(
            vm = vm,
            original = original,
            onDismiss = { categoryEdit = null },
        )
    }
    transferEdit?.let { original ->
        SelfTransferEditSheetHost(
            vm = vm,
            original = original,
            onDismiss = { transferEdit = null },
        )
    }
    splitEdit?.let { original ->
        SplitEditSheetHost(
            vm = vm,
            state = state,
            original = original,
            onDismiss = { splitEdit = null },
        )
    }
    reconciliation?.takeIf { it.demoMode == state.demoMode }?.let { current ->
        ReconciliationSheet(current, vm::closeReconciliation, vm::setReconciliationKind, vm::searchReconciliation, vm::confirmReconciliation, vm::unlinkReconciliation, vm::sortReconciliation, vm::confirmReconciliationGroup)
    }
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
        MaintenanceSheetHost(
            vm = vm,
            state = state,
            onDismiss = { maintenanceOpen = false },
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
                    if (bulk == null) "选择账单文件（可多选）"
                    else "继续添加账单文件（已选 ${bulk.total} 份）",
                )
            }
            PButtonSecondary(
                onClick = { onPickFile(state.provider) }, modifier = Modifier.fillMaxWidth(),
                enabled = !state.busy && state.preview == null && !state.demoMode,
            ) {
                LedgerActionLabel(
                    LedgerGlyph.File,
                    if (state.demoMode) "退出演示后可导入个人账单" else "单选文件（兼容模式）",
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
                ) { Text("支付宝导出指引") }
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
                ) { Text("微信导出指引") }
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
                ) { Text("招行流水导出指引") }
                PButtonSecondary(
                    onClick = { onOpenCmb(CmbExportKind.CREDIT_CARD) },
                    enabled = !state.busy && state.preview == null && !state.demoMode,
                    modifier = Modifier.fillMaxWidth().testTag("import-cmb-open-credit-card"),
                ) { Text("掌上生活账单指引") }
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
                        ) { Text("跳过") }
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
