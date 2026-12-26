package com.relos.personalfinance

import android.app.Application
import android.net.Uri
import android.provider.DocumentsContract
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.relos.personalfinance.data.EventWithProvenance
import com.relos.personalfinance.data.FinanceDao
import com.relos.personalfinance.data.FinanceDatabase
import com.relos.personalfinance.data.ImportAttemptEntity
import com.relos.personalfinance.data.ProviderKey
import com.relos.personalfinance.data.TransactionCategory
import com.relos.personalfinance.data.CustomCategory
import com.relos.personalfinance.data.categoryLabelOf
import com.relos.personalfinance.data.TransactionRepository
import com.relos.personalfinance.data.SelfTransferDecision
import com.relos.personalfinance.data.SelfTransferProjection
import com.relos.personalfinance.data.TransactionSummary
import com.relos.personalfinance.data.LinkCandidate
import com.relos.personalfinance.data.LinkKind
import com.relos.personalfinance.data.HiddenVisibility
import com.relos.personalfinance.data.LedgerViewOptions
import com.relos.personalfinance.data.NonContributingRule
import com.relos.personalfinance.data.LedgerSourceProvenanceRepository
import com.relos.personalfinance.data.InvalidDetectionResult
import com.relos.personalfinance.data.InvalidTransactionDecision
import com.relos.personalfinance.data.reanalysis.HistoricalReanalysisRepository
import com.relos.personalfinance.data.reanalysis.ReanalysisChange
import com.relos.personalfinance.data.reanalysis.ReanalysisException
import com.relos.personalfinance.data.reanalysis.ReanalysisModule
import com.relos.personalfinance.data.reanalysis.ReanalysisPlan
import com.relos.personalfinance.data.reanalysis.ReanalysisRequest
import com.relos.personalfinance.data.reanalysis.ReanalysisResult
import com.relos.personalfinance.data.reanalysis.ReanalysisSummary
import com.relos.personalfinance.data.reanalysis.ReanalysisTier
import com.relos.personalfinance.data.VALIDITY_MODE_ALL
import com.relos.personalfinance.data.RefundVisibility
import com.relos.personalfinance.data.SelfTransferVisibility
import com.relos.personalfinance.data.ReconciliationRepository
import com.relos.personalfinance.data.RefundRowDiagnosis
import com.relos.personalfinance.data.LedgerOverview
import com.relos.personalfinance.data.RefundSuggestion
import com.relos.personalfinance.data.RefundAutoMatchRule
import com.relos.personalfinance.data.RefundAutoMatchRules
import com.relos.personalfinance.data.SameTransactionAutoMatchRule
import com.relos.personalfinance.data.SameTransactionAutoMatchRules
import com.relos.personalfinance.data.AutoRule
import com.relos.personalfinance.data.AutoRuleAction
import com.relos.personalfinance.data.AutoRuleDefaults
import com.relos.personalfinance.data.AutoRuleField
import com.relos.personalfinance.data.AutoRuleMatchType
import com.relos.personalfinance.data.AutoRuleDirection
import com.relos.personalfinance.data.DefaultLedgerRules
import com.relos.personalfinance.data.AutoRuleRegistry
import com.relos.personalfinance.data.StatisticsDateRange
import com.relos.personalfinance.data.StatisticsFilters
import com.relos.personalfinance.data.StatisticsRange
import com.relos.personalfinance.data.StatisticsSnapshot
import com.relos.personalfinance.data.SummaryMode
import com.relos.personalfinance.data.TransactionSummaryRow
import com.relos.personalfinance.data.RefundLinkRow
import com.relos.personalfinance.data.RefundBreakdown
import com.relos.personalfinance.data.TransactionSummaryCalculator
import com.relos.personalfinance.data.EventTimeParser
import com.relos.personalfinance.data.ReviewExplanation
import com.relos.personalfinance.data.RuleDiagnosis
import com.relos.personalfinance.data.RuleDiagnosisRepository
import com.relos.personalfinance.data.ledger.LedgerDiagnosticsRepository
import com.relos.personalfinance.data.ledger.LedgerDiagnosticsSnapshot
import com.relos.personalfinance.data.EventAmountSplitEntity
import com.relos.personalfinance.data.AmountSplitPart
import com.relos.personalfinance.data.AmountSplitRules
import com.relos.personalfinance.data.CategoryBulkPreview
import com.relos.personalfinance.backup.BackupRestoreManager
import com.relos.personalfinance.backup.LedgerCsvExporter
import com.relos.personalfinance.backup.NasBackupClient
import com.relos.personalfinance.backup.NasBackupMeta
import com.relos.personalfinance.data.BudgetAnalyzer
import com.relos.personalfinance.data.BudgetConfig
import com.relos.personalfinance.data.BudgetStore
import com.relos.personalfinance.data.RecurringExpenseDetector
import com.relos.personalfinance.data.TrendAnalyzer
import com.relos.personalfinance.data.EditResult
import com.relos.personalfinance.data.EmailAccountDraft
import com.relos.personalfinance.data.EmailAccountEntity
import com.relos.personalfinance.data.EmailAttachmentImportEntity
import com.relos.personalfinance.forex.FxContribution
import com.relos.personalfinance.forex.FxConversionResult
import com.relos.personalfinance.forex.FxGroupAmount
import com.relos.personalfinance.forex.HistoricalFxRepository
import com.relos.personalfinance.importer.CancelOutcome
import com.relos.personalfinance.importer.ConfirmOutcome
import com.relos.personalfinance.importer.ImportDeleteMode
import com.relos.personalfinance.importer.ImportDeletePreview
import com.relos.personalfinance.importer.ImportPreview
import com.relos.personalfinance.importer.ImportRepository
import com.relos.personalfinance.importer.PrepareOutcome
import com.relos.personalfinance.importer.SafStatementReader
import com.relos.personalfinance.importer.StatementInput
import com.relos.personalfinance.importer.StatementReadException
import com.relos.personalfinance.sync.EmailAccountRepository
import com.relos.personalfinance.sync.EmailSecretStore
import com.relos.personalfinance.sync.EmailSyncScheduler
import com.relos.personalfinance.sync.UnlockAttachmentResult
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.FlowPreview
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.onStart
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.time.LocalDate
import java.math.BigDecimal
import java.math.RoundingMode
import java.util.concurrent.atomic.AtomicLong
import java.util.UUID
import kotlin.coroutines.coroutineContext

enum class FinanceTab(val label: String) {
    TRANSACTIONS("账单"),

    /** v0.8：独立统计页（时间段 / 来源 / 方向 / 商户 / 分类 / 口径 / 币种 + 图表）。 */
    STATISTICS("统计"),
    ORGANIZE("整理"),
    IMPORT("导入"),
    HISTORY("历史"),

    /**
     * v0.13.18：设置独立成 Tab。
     *
     * 原来「外观 / 数据维护与诊断 / 支持说明」挤在导入页底部，而「退款数据自检 / 账本概况 /
     * 查单笔记录」又挤在整理 → 退款匹配里 —— 两类都是低频的排障工具，却占据了两个主流程
     * 页面（导入、整理）的视觉重心。现在统一收到这里，主流程页面只留实际操作。
     */
    SETTINGS("设置"),
}

enum class TransactionSort(val label: String) {
    TIME_DESC("时间 ↓ 最新"),
    TIME_ASC("时间 ↑ 最早"),
    AMOUNT_DESC("金额 ↓ 高到低"),
    AMOUNT_ASC("金额 ↑ 低到高"),
}

private data class TransactionListRequest(
    val demo: Boolean,
    val filters: TransactionFilters,
    val limit: Int,
    val options: LedgerViewOptions = LedgerViewOptions.DEFAULT,
    val fxResult: FxConversionResult? = null,
)

data class MainUiState(
    val tab: FinanceTab = FinanceTab.TRANSACTIONS,
    val provider: ProviderKey = ProviderKey.ALIPAY,
    val busy: Boolean = false,
    val statusMessage: String = "微信 / 支付宝支持 CSV、XLSX；招行另支持带文字层的交易流水 PDF",
    val preview: ImportPreview? = null,
    val demoMode: Boolean = false,
    val demoNotice: String? = null,
    val enrichmentBusy: Boolean = false,
    val enrichmentNotice: String? = null,
    val categorySavingId: String? = null,
    val transferSavingId: String? = null,
    val notice: String? = null,
    /** 导入历史删除确认所需的只读影响预览（审计 I-0x：先给影响再确认）。 */
    val importDeletePreview: ImportDeletePreview? = null,
    val importDeleteMode: ImportDeleteMode = ImportDeleteMode.RECORD_ONLY,
    val deletingImportAttemptId: String? = null,
)

/**
 * 交易列表筛选条件。
 *
 * v0.8 追加 [merchant] 与 [selfTransferOnly]，都**有默认值**，旧调用方（`TransactionFilters()`
 * 或只传部分字段）无需改动；两者都下推 SQL，列表、条数与汇总使用完全相同的条件。
 */
data class TransactionFilters(
    val providerId: String? = null,
    val categoryId: String? = null,
    val month: String? = null,
    /** 闭区间日期筛选；统计页点击某一天查看明细时使用。 */
    val dateFrom: String? = null,
    val dateTo: String? = null,
    val search: String = "",
    /** v0.9：收支方向筛选，null = 全部，IN = 仅收入，OUT = 仅支出。 */
    val direction: String? = null,
    /** v0.8：只看某个商户（大小写不敏感子串匹配账单「交易对方」字段）。 */
    val merchant: String? = null,
    /** v0.8：只看本人互转（手动 SELF 或朝朝宝转入/转出）。 */
    val selfTransferOnly: Boolean = false,
    val sort: TransactionSort = TransactionSort.TIME_DESC,
)

data class TransactionFeed(
    val demoMode: Boolean = false,
    val filters: TransactionFilters = TransactionFilters(),
    val events: List<EventWithProvenance> = emptyList(),
    /** 显示规则已下推 SQL，这里与 [events] 保持同一份投影（保留字段避免调用方大面积改动）。 */
    val visibleEvents: List<EventWithProvenance> = events,
    /** 当前显示规则下的笔数（列表里真正能看到的条数）。 */
    val matchingCount: Int = 0,
    /** 同一套基本筛选、但**不**套显示规则的笔数；用于「共 N 笔，当前显示 0 笔」。 */
    val allMatchingCount: Int = matchingCount,
    /**
     * 被「自定义本人互转规则」隐藏的条数（审计 P0-01 补充）。
     *
     * 这类规则只存在于进程内存，SQL 谓词无法覆盖；命中率极低，但必须计入「隐藏」
     * 的可见性说明，否则「匹配 / 显示 / 隐藏」三个数字对不上。
     */
    val customRuleHiddenCount: Int = 0,
    /**
     * v0.13.2：当前列表里**金额守恒**的多分类拆分（eventId -> 各项）。
     *
     * 拆分才是分类维度的事实来源（见 [com.relos.personalfinance.data.AmountSplitRules]），
     * 所以交易行不能只显示 `effectiveCategory`，否则「待分类」拆成「宠物 / 餐饮」后
     * 行里仍写着「待分类」，让人以为分类没生效、统计也没算上。
     * 只收 [AmountSplitRules.validParts] 认可（合计等于原金额、至少两项）的拆分。
     */
    val splitsByEvent: Map<String, List<AmountSplitPart>> = emptyMap(),
    /** v0.15：全库已手动隐藏的交易条数（不随筛选变化），用于「排除 N」文案与空态说明。 */
    val hiddenCount: Int = 0,
    /** v0.15：已隐藏的 eventId 集合（详情页据此在「隐藏此交易 / 恢复显示」之间切换）。 */
    val hiddenEventIds: Set<String> = emptySet(),
    val months: List<String> = emptyList(),
    val limit: Int = 200,
    val loading: Boolean = true,
)

/**
 * v0.15：一次「隐藏 / 恢复显示」操作的撤销凭据。
 *
 * [hidden] 是操作后的状态：撤销就是把 [hidden] 取反写回去。带上 [demoMode] 是因为
 * 演示账本与真实账本各自一个库，撤销必须回到当初那个库。
 */
data class HiddenToggle(
    val eventId: String,
    val hidden: Boolean,
    val demoMode: Boolean = false,
)

data class SummarySnapshot(
    val demoMode: Boolean = false,
    val filters: TransactionFilters = TransactionFilters(),
    val excludeSelfTransfers: Boolean = true,
    val excludeReconciledRefunds: Boolean = false,
    val value: TransactionSummary? = null,
    val loading: Boolean = true,
    val mode: SummaryMode = SummaryMode.PERSONAL,
    /** 供汇总卡显示「当前规则」文案；与列表/统计使用同一个来源。 */
    val options: LedgerViewOptions = LedgerViewOptions.DEFAULT,
)

data class DatabaseCounts(val events: Int = 0, val documents: Int = 0, val attempts: Int = 0)

/**
 * v0.8 统计页状态。
 *
 * [filters] 里已经包含生效的日期区间（[StatisticsFilters.resolvedRange] 由 ViewModel 解析），
 * [snapshot] 是**同一套 SQL 筛选**下的聚合结果；切换演示模式时 [demoMode] 不匹配的快照不显示。
 */
data class StatisticsFeed(
    val demoMode: Boolean = false,
    val filters: StatisticsFilters = StatisticsFilters(),
    val dateRange: StatisticsDateRange? = null,
    val snapshot: StatisticsSnapshot = StatisticsSnapshot(),
    val loading: Boolean = true,
    /** 自定义区间无效时的中文提示（此时不下推日期条件，避免误显示「全部」）。 */
    val rangeNotice: String? = null,
)

data class RecordExplanationState(val eventId: String, val value: ReviewExplanation? = null, val loading: Boolean = true)

/** v0.13.15：详情页的退款拆解状态（一笔付款可能对应多笔部分退款）。 */
data class RefundBreakdownState(
    val eventId: String,
    val value: RefundBreakdown? = null,
    val loading: Boolean = true,
)

/**
 * v0.16（规格 §B4）：详情页「规则命中诊断」的状态。
 *
 * 按 eventId 命中才写入，换一笔交易时旧结果不会串台；[value] 为 null 表示算不出来
 * （例如记录刚被删除），界面显示「当前不可用」而不是编一个结果。
 */
data class RuleDiagnosisState(
    val eventId: String,
    val value: RuleDiagnosis? = null,
    val loading: Boolean = true,
)

/**
 * 审计 U-16 / U-10：补全、年份修复这类「维护动作」的结果不再只是一条会被覆盖的提示，
 * 而是可在「数据维护与诊断」里回看的记录（本次运行内保留最近 20 条）。
 */
data class MaintenanceRecord(
    val atEpochMs: Long,
    val title: String,
    val detail: String,
)

/**
 * 规格 §4.2：只读诊断导出的**可查看结果**。
 *
 * 应用没有配置 `FileProvider`，因此不能直接把文件「分享」出去；改为把内容与路径放进状态，
 * 界面提供「查看内容 / 复制路径」，用户能自己带走证据（不上传任何服务器）。
 *
 * @param path 导出文件绝对路径（应用私有缓存目录，用户可随时清理）
 * @param count 导出条数
 * @param payload 已脱敏的 JSON 原文
 */
data class ProvenanceExport(
    val path: String,
    val count: Int,
    val payload: String,
)

/** 给整个数据库快照加上模式，切换时不展示另一数据库缓存的数据。 */
data class LedgerSnapshot(
    val demoMode: Boolean = false,
    val attempts: List<ImportAttemptEntity> = emptyList(),
    val events: List<EventWithProvenance> = emptyList(),
    val counts: DatabaseCounts = DatabaseCounts(),
)

@OptIn(ExperimentalCoroutinesApi::class)
class MainViewModel(application: Application) : AndroidViewModel(application) {
    /** 目录扫描要用 ContentResolver；[AndroidViewModel.getApplication] 是 private，这里存一份。 */
    private val appContext: Application = application
    private val mainDatabase: FinanceDatabase = FinanceDatabase.get(application)
    private val mainRepository = ImportRepository(
        database = mainDatabase,
        sourceDirectory = File(application.filesDir, "source_documents"),
    )
    private val emailRepository = EmailAccountRepository(
        database = mainDatabase,
        sourceDirectory = File(application.filesDir, "source_documents"),
        secretStore = EmailSecretStore(application),
    )
    val emailAccounts: StateFlow<List<EmailAccountEntity>> = emailRepository.accountsFlow()
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())
    val pendingEmailAttachments: StateFlow<List<EmailAttachmentImportEntity>> =
        emailRepository.pendingPasswordAttachmentsFlow()
            .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())
    /**
     * Room Flow 的首个值可能晚于首帧 Compose；单独暴露加载状态，避免把已有邮箱
     * 暂时还没读出来误判成“尚未配置”并弹出配置提示。
     */
    val emailAccountsLoaded: StateFlow<Boolean> = emailRepository.accountsFlow()
        .map { true }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), false)
    private val _emailBusy = MutableStateFlow(false)
    val emailBusy: StateFlow<Boolean> = _emailBusy.asStateFlow()
    private val _emailNotice = MutableStateFlow<String?>(null)
    val emailNotice: StateFlow<String?> = _emailNotice.asStateFlow()
    private val safReader = SafStatementReader(application.contentResolver)
    private val mainTransactions = TransactionRepository(mainDatabase)
    private val mainReconciliation = ReconciliationRepository(mainDatabase)
    private val _reconciliation = MutableStateFlow<ReconciliationUiState?>(null)
    val reconciliation: StateFlow<ReconciliationUiState?> = _reconciliation.asStateFlow()
    private var reconciliationJob: Job? = null
    private val _refundReview = MutableStateFlow(RefundReviewFeed())
    val refundReview: StateFlow<RefundReviewFeed> = _refundReview.asStateFlow()
    /** v0.13.6：单笔诊断结果（只读，不参与账本状态）。 */
    private val _refundDiagnosis = MutableStateFlow<List<RefundRowDiagnosis>>(emptyList())
    val refundDiagnosis: StateFlow<List<RefundRowDiagnosis>> = _refundDiagnosis.asStateFlow()
    /** v0.13.6：账本概况（只读）：确认「这笔到底导进来了没有」。 */
    private val _ledgerOverview = MutableStateFlow<LedgerOverview?>(null)
    val ledgerOverview: StateFlow<LedgerOverview?> = _ledgerOverview.asStateFlow()
    /** v2 账务模型只读诊断；刷新不会回填或改写任何旧账。 */
    private val _ledgerDiagnostics = MutableStateFlow<LedgerDiagnosticsSnapshot?>(null)
    val ledgerDiagnostics: StateFlow<LedgerDiagnosticsSnapshot?> = _ledgerDiagnostics.asStateFlow()
    private val ledgerDiagnosticsRepository by lazy { LedgerDiagnosticsRepository(mainDatabase) }
    private val sourceProvenanceRepository by lazy { LedgerSourceProvenanceRepository(mainDatabase) }
    private var refundReviewJob: Job? = null
    private val _sameTransactions = MutableStateFlow(SameTransactionFeed())
    val sameTransactions: StateFlow<SameTransactionFeed> = _sameTransactions.asStateFlow()
    private var sameTransactionJob: Job? = null
    private val forexRepository by lazy { HistoricalFxRepository(File(application.filesDir, "fx_rates")) }
    private val _fxPanel = MutableStateFlow<FxPanelState?>(null)
    val fxPanel: StateFlow<FxPanelState?> = _fxPanel.asStateFlow()
    private var fxJob: Job? = null
    private var fxRestoreJob: Job? = null
    private val fxSequence = AtomicLong()
    private val _recordExplanation = MutableStateFlow<RecordExplanationState?>(null)
    val recordExplanation: StateFlow<RecordExplanationState?> = _recordExplanation.asStateFlow()

    /** 审计 U-16：维护与诊断记录（本次运行内最近 20 条，按时间倒序）。 */
    private val _maintenanceLog = MutableStateFlow(loadMaintenanceLog())

    /** 规格 §4.2：最近一次只读诊断导出的可查看结果；null = 本次没有导出。 */
    private val _provenanceExport = MutableStateFlow<ProvenanceExport?>(null)
    val provenanceExport: StateFlow<ProvenanceExport?> = _provenanceExport.asStateFlow()

    fun dismissProvenanceExport() {
        _provenanceExport.value = null
    }
    val maintenanceLog: StateFlow<List<MaintenanceRecord>> = _maintenanceLog.asStateFlow()

    /** v0.14 历史账单重算（规格 §5）：预览计划、勾选、执行结果。 */
    private val _reanalysisPlan = MutableStateFlow<ReanalysisPlan?>(null)
    private val _reanalysisSelection = MutableStateFlow<Set<String>>(emptySet())
    private val _reanalysisBusy = MutableStateFlow(false)
    private val _reanalysisResult = MutableStateFlow<ReanalysisResult?>(null)
    private val _reanalysisSelectionSummary = MutableStateFlow<ReanalysisSummary?>(null)
    private var explanationJob: Job? = null

    /** v0.13.15：当前详情页的退款拆解（多笔部分退款逐条列出）。 */
    private val _refundBreakdown = MutableStateFlow<RefundBreakdownState?>(null)
    val refundBreakdown: StateFlow<RefundBreakdownState?> = _refundBreakdown.asStateFlow()
    private var refundBreakdownJob: Job? = null

    /** v0.16：当前详情页的「规则命中诊断」（只读，不写库、不触发重算）。 */
    private val _ruleDiagnosis = MutableStateFlow<RuleDiagnosisState?>(null)
    val ruleDiagnosis: StateFlow<RuleDiagnosisState?> = _ruleDiagnosis.asStateFlow()
    private var ruleDiagnosisJob: Job? = null

    /**
     * 审计 D-12 / P0-07：分类、互转、拆分的统一保存结果。
     * UI 只在 [EditResult.Success] 时关闭编辑弹窗，[EditResult.Error] 保留草稿。
     */
    private val editSequence = AtomicLong()
    private val _transactionEdit = MutableStateFlow<EditResult>(EditResult.Idle)
    val transactionEdit: StateFlow<EditResult> = _transactionEdit.asStateFlow()

    /**
     * v0.15：最近一次「隐藏 / 恢复显示」操作，用于撤销（规格「列表可见性」第 9 条）。
     *
     * 只保留一条：撤销是「后悔一下」而不是操作历史栈，多条反而让用户不知道该撤销哪一步。
     */
    private val _lastHiddenToggle = MutableStateFlow<HiddenToggle?>(null)
    val lastHiddenToggle: StateFlow<HiddenToggle?> = _lastHiddenToggle.asStateFlow()

    private val summaryPreferences = application.getSharedPreferences("summary_preferences", android.content.Context.MODE_PRIVATE)
    /** 规格 §2.4/U08：测试要断言「界面选择真的写进了偏好」，必须拿到 ViewModel 自己那一份。 */
    internal fun viewOptionsPreferencesForTest(): android.content.SharedPreferences = summaryPreferences

    private val merchantAliasPreferences = application.getSharedPreferences("merchant_aliases", android.content.Context.MODE_PRIVATE)
    private val autoRulePreferences = application.getSharedPreferences("auto_rules", android.content.Context.MODE_PRIVATE)

    /** 规格 §5.6：维护记录永久保留（重启后仍能在「数据维护与诊断」里回看）。 */
    private val maintenancePreferences = application.getSharedPreferences("maintenance_log", android.content.Context.MODE_PRIVATE)
    private val categoryPreferences = application.getSharedPreferences("custom_categories", android.content.Context.MODE_PRIVATE)
    private val reconciliationRulePreferences = application.getSharedPreferences("reconciliation_rules", android.content.Context.MODE_PRIVATE)
    private val merchantCategoryPreferences = application.getSharedPreferences(MerchantCategoryRules.PREFERENCES_NAME, android.content.Context.MODE_PRIVATE)
    private val enrichingModes = mutableSetOf<Boolean>()

    private companion object {

        /** 账单列表每次「继续加载」的步长。 */
        const val TRANSACTION_PAGE_SIZE = 200

        /** 规格 §5.6：永久维护记录保留的条数上限（按时间倒序，超出丢掉最旧的）。 */
        const val MAINTENANCE_LOG_LIMIT = 100
        const val MAINTENANCE_LOG_KEY = "records"

        /**
         * 列表上限。
         *
         * 支付宝/微信单年导出就有 2 000~3 000 行；旧上限 2 000 会让最早的记录永远翻不到
         * （用户报「压根找不到 1 月的退款」）。提到 20 000 后个人账本多年数据也能一次翻完。
         */
        const val MAX_TRANSACTION_LIMIT = 20_000

        /**
         * 溯源诊断单次导出的事件上限（规格 §4.2）。
         *
         * 溯源要连表取原始行/文档/关联，全库导出既慢又难读；200 条足够覆盖用户当天在看的账单，
         * 且导出 JSON 仍然可以一次贴进对话。
         */
        const val SOURCE_PROVENANCE_PAGE = 200
    }

    private val _state = MutableStateFlow(MainUiState())
    val state: StateFlow<MainUiState> = _state.asStateFlow()

    /**
     * v0.13.23 批量导入队列；null = 没有进行中的批量导入（单文件导入路径不受影响）。
     *
     * 队列里的每一份都独立走「解析 → 预览 → 确认写入」，不合并、不静默批量确认：
     * 审计 §10 明确要求任何批量写入都必须先说清影响面。
     */
    private val _bulkImport = MutableStateFlow<BulkImportSession?>(null)
    val bulkImport: StateFlow<BulkImportSession?> = _bulkImport.asStateFlow()

    /**
     * v0.13.24 选目录后待勾选的文件清单；null = 没有正在挑文件。
     *
     * 顺序是「选目录 → 摊出文件 → 勾选 → 解析 → 确认写入」，勾选这一步解决
     * 「批量选择仍要一个个点文件名」的问题：目录里一次全摊出来，默认全选。
     */
    private val _folderPick = MutableStateFlow<FolderPickState?>(null)
    internal val folderPick: StateFlow<FolderPickState?> = _folderPick.asStateFlow()

    /** 记住这次挑文件用哪个平台，勾完直接开解析。 */
    private var folderPickProvider: ProviderKey = ProviderKey.ALIPAY

    private val uiPreferences = UiPreferenceStore.prefs(application)
    private val budgetPreferences = BudgetStore.prefs(application)
    private val _budgetConfig = MutableStateFlow(BudgetStore.load(budgetPreferences))
    val budgetConfig: StateFlow<BudgetConfig> = _budgetConfig.asStateFlow()

    data class BackupUiState(
        val busy: Boolean = false,
        val nasUrl: String = NasBackupClient.DEFAULT_BASE_URL,
        val nasMeta: NasBackupMeta? = null,
        val lastBackupEpochMs: Long = 0L,
        val notice: String? = null,
        val isError: Boolean = false,
        val restoreCompletedRestartNeeded: Boolean = false,
    )

    private val _backupState = MutableStateFlow(
        BackupUiState(
            nasUrl = NasBackupClient.loadBaseUrl(application),
            lastBackupEpochMs = NasBackupClient.loadLastBackupEpochMs(application),
        ),
    )
    val backupState: StateFlow<BackupUiState> = _backupState.asStateFlow()

    private val demoMode = MutableStateFlow(false)
    private val _filters = MutableStateFlow(
        TransactionFilters(month = UiPreferenceStore.loadLedgerMonth(uiPreferences)),
    )
    val filters: StateFlow<TransactionFilters> = _filters.asStateFlow()
    private val displayLimit = MutableStateFlow(TRANSACTION_PAGE_SIZE)
    /**
     * v0.10 从统计页跳进「交易明细」时的返回目标：非空时系统返回应回到该标签页，
     * 而不是直接退出 App（修复「统计→分类明细→返回退出」的 P0 缺陷）。
     */
    private val _returnTab = MutableStateFlow<FinanceTab?>(null)
    val returnTab: StateFlow<FinanceTab?> = _returnTab.asStateFlow()
    /** 账单列表内点击商户/快捷筛选前的条件；系统返回时恢复，避免用户手动删除筛选 chip。 */
    private val _transactionBackFilters = MutableStateFlow<TransactionFilters?>(null)
    val transactionBackFilters: StateFlow<TransactionFilters?> = _transactionBackFilters.asStateFlow()

    /**
     * 审计 S-04：从统计页下钻到明细页时，显示规则（互转/退款）是**临时上下文**。
     * 进入时记下用户原来的显示规则，返回统计页时还原，避免「点一次分类就永久改掉总账口径」。
     */
    private var drilldownPreviousOptions: LedgerViewOptions? = null
    /**
     * 审计 §9.1：**交易显示规则**的唯一来源。
     *
     * 以前「本人互转」是两套布尔（`TransactionFilters.selfTransferOnly` 与
     * `_excludeSelfTransfers`），「已匹配退款」又是第三套，于是同一屏上会出现
     * 「仅看互转」和「排除互转」同时生效、汇总卡与列表各算各的口径。
     * 现在只保留一个 [LedgerViewOptions]，列表 / 笔数 / 汇总 / 统计 / 图表全部由它驱动；
     * 旧的两个布尔 StateFlow 退化成**只读镜像**，唯一写入口是 [applyViewOptions]。
     */
    private val _viewOptions = MutableStateFlow(readViewOptions(false))
    val viewOptions: StateFlow<LedgerViewOptions> = _viewOptions.asStateFlow()

    /** 兼容镜像：只由 [applyViewOptions] 写入，供既有界面/测试继续读取布尔值。 */
    private val _excludeSelfTransfers = MutableStateFlow(_viewOptions.value.excludeSelfTransfers)
    val excludeSelfTransfers: StateFlow<Boolean> = _excludeSelfTransfers.asStateFlow()
    private fun refundExclusionPreferenceKey(mode: Boolean) = if (mode) "exclude_reconciled_refunds_demo" else "exclude_reconciled_refunds_main"
    private fun readReconciledRefundExclusion(mode: Boolean) = summaryPreferences.getBoolean(refundExclusionPreferenceKey(mode), false)
    private val _excludeReconciledRefunds = MutableStateFlow(_viewOptions.value.excludeReconciledRefunds)
    val excludeReconciledRefunds: StateFlow<Boolean> = _excludeReconciledRefunds.asStateFlow()
    private val _summaryMode = MutableStateFlow(readSummaryMode(false))
    val summaryMode: StateFlow<SummaryMode> = _summaryMode.asStateFlow()

    /**
     * v0.8 统计页筛选：与列表筛选**互相独立**（统计页有自己的时间段/方向/商户条件）。
     * 默认沿用「排除本人互转」与统计口径的已保存偏好。
     */
    private val _statisticsFilters = MutableStateFlow(
        UiPreferenceStore.loadStatisticsFilters(
            prefs = uiPreferences,
            excludeSelfTransfers = readSummaryExclusion(false),
            mode = readSummaryMode(false),
        ),
    )
    val statisticsFilters: StateFlow<StatisticsFilters> = _statisticsFilters.asStateFlow()
    private val _merchantAliases = MutableStateFlow(MerchantAliasStore.load(merchantAliasPreferences))
    val merchantAliases: StateFlow<List<MerchantAliasGroup>> = _merchantAliases.asStateFlow()
    private val _autoRules = MutableStateFlow(loadAutoRules())
    val autoRules: StateFlow<List<AutoRule>> = _autoRules.asStateFlow()
    /**
     * v0.14（规格 §3.2「规则版本迁移」）：加载旧配置时发现「与新版默认同 id、但内容被用户改过」
     * 的规则。这些规则**没有被升级**（禁止静默重写用户表达式），但新版口径可能和它冲突，
     * 所以要在规则页明确提示用户去哪儿看。
     */
    private val _autoRuleMigrationNotice = MutableStateFlow(loadAutoRuleMigrationNotice())
    val autoRuleMigrationNotice: StateFlow<String?> = _autoRuleMigrationNotice.asStateFlow()

    /**
     * v0.13.29：按商户记住分类（默认开启）。
     *
     * v0.16.2 修正触发条件：**只有把「应用范围」选成「同商户全部交易」时**才记住这条规则，
     * 以后导入的同一商户自动落到同一分类；「仅当前交易」只改那一笔，绝不写规则
     * （用户原话：勾选了应用到所有商户才会记住，没勾选就不）。
     * 开关与规则条数都暴露给设置页，避免「它背着我做了什么」。
     */
    private val _merchantCategoryLearning = MutableStateFlow(
        MerchantCategoryRules.isLearningEnabled(merchantCategoryPreferences),
    )
    val merchantCategoryLearning: StateFlow<Boolean> = _merchantCategoryLearning.asStateFlow()
    private val _merchantCategoryRuleCount = MutableStateFlow(
        MerchantCategoryRules.load(merchantCategoryPreferences).size,
    )
    val merchantCategoryRuleCount: StateFlow<Int> = _merchantCategoryRuleCount.asStateFlow()

    fun setMerchantCategoryLearning(enabled: Boolean) {
        MerchantCategoryRules.setLearningEnabled(merchantCategoryPreferences, enabled)
        _merchantCategoryLearning.value = enabled
    }

    fun clearEmailNotice() {
        _emailNotice.value = null
    }

    fun addEmailAccount(draft: EmailAccountDraft) {
        viewModelScope.launch {
            _emailBusy.value = true
            val result = runCatching { emailRepository.addAndSendVerification(draft) }.getOrElse { Result.failure(it) }
            _emailBusy.value = false
            _emailNotice.value = result.fold(
                onSuccess = { "验证邮件已发送到 ${draft.email}，请填写邮件中的 6 位验证码。" },
                onFailure = { it.message ?: "邮箱绑定失败" },
            )
            if (result.isSuccess) EmailSyncScheduler.schedule(appContext)
        }
    }

    fun updateEmailAccount(accountId: String, draft: EmailAccountDraft) {
        viewModelScope.launch {
            _emailBusy.value = true
            val result = runCatching {
                emailRepository.updateAndSendVerification(accountId, draft)
            }.getOrElse { Result.failure(it) }
            _emailBusy.value = false
            _emailNotice.value = result.fold(
                onSuccess = { "邮箱配置已更新，验证邮件已重新发送，请填写邮件中的 6 位验证码。" },
                onFailure = { it.message ?: "更新邮箱配置失败" },
            )
        }
    }

    fun resendEmailVerification(accountId: String) {
        viewModelScope.launch {
            _emailBusy.value = true
            val account = emailAccounts.value.firstOrNull { it.accountId == accountId }
            val result = runCatching { emailRepository.resendVerification(accountId) }.getOrElse { Result.failure(it) }
            _emailBusy.value = false
            _emailNotice.value = result.fold(
                onSuccess = { "验证邮件已重新发送到 ${account?.email ?: "邮箱"}。" },
                onFailure = { it.message ?: "发送验证邮件失败" },
            )
        }
    }

    fun checkEmailVerification(accountId: String) {
        viewModelScope.launch {
            _emailBusy.value = true
            val result = runCatching { emailRepository.checkVerification(accountId) }.getOrElse { Result.failure(it) }
            _emailBusy.value = false
            _emailNotice.value = result.fold(
                onSuccess = { verified ->
                    if (verified) {
                        EmailSyncScheduler.runNow(appContext)
                        "邮箱验证成功，已启动首次账单检查，之后会自动监控账单附件。"
                    } else {
                        "还没找到验证邮件，请稍后再检查。"
                    }
                },
                onFailure = { it.message ?: "检查验证邮件失败" },
            )
        }
    }

    fun verifyEmailCode(accountId: String, code: String) {
        viewModelScope.launch {
            _emailBusy.value = true
            val result = runCatching { emailRepository.verifyCode(accountId, code) }.getOrElse { Result.failure(it) }
            _emailBusy.value = false
            _emailNotice.value = result.fold(
                onSuccess = { verified ->
                    if (verified) {
                        EmailSyncScheduler.runNow(appContext)
                        "邮箱验证成功，已启动首次账单检查，之后会自动监控账单附件。"
                    } else {
                        "验证码不正确，请核对邮件中的 6 位数字或重新发送。"
                    }
                },
                onFailure = { it.message ?: "验证邮箱失败" },
            )
        }
    }

    fun setEmailEnabled(accountId: String, enabled: Boolean) {
        viewModelScope.launch {
            emailRepository.setEnabled(accountId, enabled)
            if (enabled) EmailSyncScheduler.runNow(appContext)
            _emailNotice.value = if (enabled) "已恢复自动监控。" else "已暂停该邮箱的自动监控。"
        }
    }

    fun deleteEmailAccount(accountId: String) {
        viewModelScope.launch {
            _emailBusy.value = true
            val deleted = runCatching { emailRepository.delete(accountId) }.getOrDefault(false)
            _emailBusy.value = false
            _emailNotice.value = if (deleted) "邮箱已解绑，已有账单和交易不会删除。" else "邮箱不存在或已解绑。"
        }
    }

    fun syncEmailNow() {
        if (_emailBusy.value) return
        viewModelScope.launch {
            _emailBusy.value = true
            _emailNotice.value = "正在连接邮箱并拉取账单邮件…"
            val summary = runCatching { emailRepository.syncAll() }
            _emailBusy.value = false
            _emailNotice.value = summary.fold(
                onSuccess = {
                    buildString {
                        append("已检查 ${it.checkedAccounts} 个邮箱：导入 ${it.importedAttachments} 份账单")
                        if (it.pendingPasswordAttachments > 0) append("，${it.pendingPasswordAttachments} 份加密压缩包待输入解压码")
                        if (it.skippedAttachments > 0) append("，跳过 ${it.skippedAttachments} 份已处理记录")
                        if (it.failedAttachments > 0) append("，失败 ${it.failedAttachments} 份")
                        if (it.errors.isNotEmpty()) append("。${it.errors.take(2).joinToString("；")}") else append("。")
                    }
                },
                onFailure = { it.message ?: "邮箱同步失败" },
            )
            EmailSyncScheduler.schedule(appContext)
        }
    }

    fun unlockPendingEmailAttachment(
        sha256: String,
        password: String,
        onFinished: (Result<UnlockAttachmentResult>) -> Unit = {},
    ) {
        viewModelScope.launch {
            _emailBusy.value = true
            val result = runCatching { emailRepository.unlockPendingAttachment(sha256, password) }
                .getOrElse { Result.failure(it) }
            _emailBusy.value = false
            result.onSuccess { unlocked ->
                _emailNotice.value = buildString {
                    append("已解压并导入「${unlocked.attachmentName}」：新增 ${unlocked.importedEvents} 笔")
                    if (unlocked.skippedExistingEvents > 0) {
                        append("，跳过 ${unlocked.skippedExistingEvents} 笔重复")
                    }
                    append("。")
                }
            }.onFailure { err ->
                _emailNotice.value = err.message ?: "解压失败，请核对解压码"
            }
            onFinished(result)
        }
    }

    fun dismissPendingEmailAttachment(sha256: String) {
        viewModelScope.launch {
            _emailBusy.value = true
            val dismissed = runCatching { emailRepository.dismissPendingAttachment(sha256) }.getOrDefault(false)
            _emailBusy.value = false
            if (dismissed) {
                _emailNotice.value = "已忽略该加密邮件附件，后续检查不会再重复提醒。"
            }
        }
    }

    private val autoRuleUndo = ArrayDeque<List<AutoRule>>()
    private val _autoRuleUndoAvailable = MutableStateFlow(false)
    val autoRuleUndoAvailable: StateFlow<Boolean> = _autoRuleUndoAvailable.asStateFlow()
    private val _customCategories = MutableStateFlow(loadCustomCategories())
    val customCategories: StateFlow<List<CustomCategory>> = _customCategories.asStateFlow()
    private val _sameTransactionRule = MutableStateFlow(readSameTransactionRule())
    val sameTransactionRule: StateFlow<SameTransactionAutoMatchRule> = _sameTransactionRule.asStateFlow()
    private val _refundRule = MutableStateFlow(readRefundRule())
    val refundRule: StateFlow<RefundAutoMatchRule> = _refundRule.asStateFlow()
    private data class ReconciliationRuleSnapshot(val same: SameTransactionAutoMatchRule, val refund: RefundAutoMatchRule)
    private val reconciliationUndo = ArrayDeque<ReconciliationRuleSnapshot>()
    private val _reconciliationUndoAvailable = MutableStateFlow(false)
    val reconciliationUndoAvailable: StateFlow<Boolean> = _reconciliationUndoAvailable.asStateFlow()
    private val merchantUndo = ArrayDeque<List<MerchantAliasGroup>>()
    private val _merchantUndoAvailable = MutableStateFlow(false)
    val merchantUndoAvailable: StateFlow<Boolean> = _merchantUndoAvailable.asStateFlow()
    private val _statisticsFx = MutableStateFlow<FxPanelState?>(null)
    val statisticsFx: StateFlow<FxPanelState?> = _statisticsFx.asStateFlow()
    private var statisticsFxJob: Job? = null
    private val statisticsFxSequence = AtomicLong(0)

    /**
     * 审计 S-0x：统计页的「图表折算」与「合计折算」是两个独立动作 ——
     * 合计卡片折算不应悄悄改写柱状图数字，反之亦然。因此图表单独保存一份结果。
     */
    private val _statisticsChartFx = MutableStateFlow<FxPanelState?>(null)
    val statisticsChartFx: StateFlow<FxPanelState?> = _statisticsChartFx.asStateFlow()
    private var statisticsChartFxJob: Job? = null
    private val statisticsChartFxSequence = AtomicLong(0)

    private fun exclusionPreferenceKey(mode: Boolean) = if (mode) "exclude_self_demo" else "exclude_self_main"
    private fun fxTargetPreferenceKey(mode: Boolean) = if (mode) "fx_target_demo" else "fx_target_main"
    private fun readFxTarget(mode: Boolean): String? = summaryPreferences.getString(fxTargetPreferenceKey(mode), null)
        ?.trim()?.uppercase()?.takeIf { it.isNotEmpty() }
    private fun saveFxTarget(mode: Boolean, target: String) {
        summaryPreferences.edit().putString(fxTargetPreferenceKey(mode), target.trim().uppercase()).apply()
    }
    private fun clearFxTarget(mode: Boolean) {
        summaryPreferences.edit().remove(fxTargetPreferenceKey(mode)).apply()
    }
    private fun readSummaryExclusion(mode: Boolean) = summaryPreferences.getBoolean(exclusionPreferenceKey(mode), true)
    private fun summaryModeKey(demo: Boolean) = if (demo) "summary_mode_demo" else "summary_mode_main"
    private fun readSummaryMode(demo: Boolean) = SummaryMode.entries.firstOrNull { it.name == summaryPreferences.getString(summaryModeKey(demo), null) } ?: SummaryMode.PERSONAL

    private fun viewSelfTransferKey(mode: Boolean) = if (mode) "view_self_transfer_demo" else "view_self_transfer_main"
    private fun viewRefundKey(mode: Boolean) = if (mode) "view_refund_demo" else "view_refund_main"
    private fun viewValidityKey(mode: Boolean) = if (mode) "view_validity_demo" else "view_validity_main"

    /** v0.15：列表可见性（手动隐藏交易）与「隐藏不计入个人收支的交易」显示规则。 */
    private fun viewHiddenKey(mode: Boolean) = if (mode) "view_hidden_demo" else "view_hidden_main"
    private fun viewNonContributingKey(mode: Boolean) =
        if (mode) "view_non_contributing_demo" else "view_non_contributing_main"

    /**
     * 读取显示规则偏好；旧的布尔键（`exclude_self_*` / `exclude_reconciled_refunds_*`）作为迁移来源，
     * 让升级后第一次打开的手感与上一版一致，但之后只写新的枚举键。
     */
    private fun readViewOptions(mode: Boolean): LedgerViewOptions = LedgerViewOptions.restore(
        selfTransferId = summaryPreferences.getString(viewSelfTransferKey(mode), null),
        refundId = summaryPreferences.getString(viewRefundKey(mode), null),
        legacyExcludeSelf = readSummaryExclusion(mode),
        legacyExcludeRefund = readReconciledRefundExclusion(mode),
        validityId = summaryPreferences.getString(viewValidityKey(mode), null),
        hiddenId = summaryPreferences.getString(viewHiddenKey(mode), null),
        hideNonContributing = summaryPreferences.getBoolean(viewNonContributingKey(mode), false),
    )

    private fun saveViewOptions(mode: Boolean, options: LedgerViewOptions) {
        summaryPreferences.edit()
            .putString(viewSelfTransferKey(mode), options.selfTransfer.name)
            .putString(viewRefundKey(mode), options.refund.name)
            .putString(viewValidityKey(mode), options.validity.name)
            .putString(viewHiddenKey(mode), options.hidden.name)
            .putBoolean(viewNonContributingKey(mode), options.hideNonContributing)
            // 继续写旧键：万一回退到旧版本，布尔偏好不会因为新键无效而跳回默认。
            .putBoolean(exclusionPreferenceKey(mode), options.excludeSelfTransfers)
            .putBoolean(refundExclusionPreferenceKey(mode), options.excludeReconciledRefunds)
            .apply()
    }

    private fun applyViewOptions(options: LedgerViewOptions) {
        if (options != _viewOptions.value) {
            _viewOptions.value = options
            saveViewOptions(demoMode.value, options)
            invalidateFxConversion()
            scheduleFxRestore()
        }
        // 镜像始终与唯一来源对齐（包含"没有变化"的重复设置，避免外部改坏后不同步）。
        _excludeSelfTransfers.value = options.excludeSelfTransfers
        _excludeReconciledRefunds.value = options.excludeReconciledRefunds
        val filter = _filters.value
        if (options.selfTransferOnly != filter.selfTransferOnly) {
            _filters.value = filter.copy(selfTransferOnly = options.selfTransferOnly)
        }
    }

    /**
     * v0.15：「隐藏不计入个人收支的交易」这条显示规则的判定结果（`|id|id|`）。
     *
     * 规则关闭时直接返回空串，不产生任何额外查询；开启时用与统计完全同源的行 + 退款关联
     * 交给 [NonContributingRule] 判定（不是按商户名匹配，见规格第 6 条）。
     * 结果只进列表 SQL，不写库、不改任何决定，所以开关这条规则不会改变任何金额。
     */
    private fun nonContributingCsvFlow(mode: Boolean, options: LedgerViewOptions): Flow<String> {
        if (!options.hideNonContributing) return flowOf("")
        val dao = daoFor(mode)
        return combine(
            dao.reconciledSummaryRowsNoSearchFlow(
                providerId = null, categoryId = null, month = null,
                merchant = null, direction = null, dateFrom = null, dateTo = null,
                selfTransferOnly = false,
                excludeSelfTransfers = false,
                refundVisibility = RefundVisibility.RAW_ALL.sqlMode,
                excludeInvalid = VALIDITY_MODE_ALL,
            ).distinctUntilChanged(),
            dao.refundLinkRowsFlow().distinctUntilChanged(),
        ) { rows, refunds ->
            val refundLinked = refunds
                .flatMap { listOf(it.primaryEventId, it.secondaryEventId) }
                .toSet()
            NonContributingRule.csv(
                NonContributingRule.ids(
                    rows = rows,
                    refundLinkedIds = refundLinked,
                    excludeSelfTransfers = options.excludeSelfTransfers,
                ),
            )
        }.flowOn(Dispatchers.IO).distinctUntilChanged()
    }

    /** 本人互转三态：全部 → 仅互转 → 隐藏互转 → 全部（再点一次回到全部）。 */
    fun setSelfTransferVisibility(visibility: SelfTransferVisibility) {
        applyViewOptions(_viewOptions.value.withSelfTransfer(visibility))
    }

    /** 退款三态：原始行 → 净额折叠 → 只看退款 → 原始行。 */
    fun setRefundVisibility(visibility: RefundVisibility) {
        applyViewOptions(_viewOptions.value.withRefund(visibility))
    }

    /**
     * 写入**完整**的显示规则（账单页「交易显示规则」一行用这个入口）。
     *
     * 与 [setSelfTransferVisibility] / [setRefundVisibility] 的效果等价，只是允许一次改两项，
     * 避免两个 setter 连续调用时产生两次 fx 失效与两次列表重查。
     */
    fun setViewOptions(options: LedgerViewOptions) {
        applyViewOptions(options)
    }

    fun cycleSelfTransferVisibility() {
        val next = when (_viewOptions.value.selfTransfer) {
            SelfTransferVisibility.ALL -> SelfTransferVisibility.ONLY
            SelfTransferVisibility.ONLY -> SelfTransferVisibility.HIDE
            SelfTransferVisibility.HIDE -> SelfTransferVisibility.ALL
        }
        applyViewOptions(_viewOptions.value.withSelfTransfer(next))
    }

    fun cycleRefundVisibility() {
        val next = when (_viewOptions.value.refund) {
            RefundVisibility.RAW_ALL -> RefundVisibility.NET_FOLD
            RefundVisibility.NET_FOLD -> RefundVisibility.REFUND_ONLY
            RefundVisibility.REFUND_ONLY -> RefundVisibility.RAW_ALL
        }
        applyViewOptions(_viewOptions.value.withRefund(next))
    }

    /** 只重置「交易显示规则」，不动平台/分类/月份/搜索等基本筛选。 */
    fun resetViewOptions() = applyViewOptions(LedgerViewOptions.DEFAULT)

    private fun readSameTransactionRule() = SameTransactionAutoMatchRule.entries.firstOrNull {
        it.name == reconciliationRulePreferences.getString("same_rule", null)
    } ?: SameTransactionAutoMatchRules.DEFAULT

    private fun readRefundRule() = RefundAutoMatchRule.entries.firstOrNull {
        it.name == reconciliationRulePreferences.getString("refund_rule", null)
    } ?: RefundAutoMatchRules.DEFAULT

    fun setSameTransactionRule(rule: SameTransactionAutoMatchRule) {
        if (rule != _sameTransactionRule.value) pushReconciliationUndo()
        reconciliationRulePreferences.edit().putString("same_rule", rule.name).apply()
        _sameTransactionRule.value = rule
        if (_state.value.tab == FinanceTab.ORGANIZE) refreshSameTransactions()
    }

    fun setRefundRule(rule: RefundAutoMatchRule) {
        if (rule != _refundRule.value) pushReconciliationUndo()
        reconciliationRulePreferences.edit().putString("refund_rule", rule.name).apply()
        _refundRule.value = rule
    }

    fun resetReconciliationRules() {
        if (_sameTransactionRule.value != SameTransactionAutoMatchRules.DEFAULT || _refundRule.value != RefundAutoMatchRules.DEFAULT) pushReconciliationUndo()
        reconciliationRulePreferences.edit().remove("same_rule").remove("refund_rule").apply()
        _sameTransactionRule.value = SameTransactionAutoMatchRules.DEFAULT
        _refundRule.value = RefundAutoMatchRules.DEFAULT
        if (_state.value.tab == FinanceTab.ORGANIZE) refreshSameTransactions()
    }

    private fun pushReconciliationUndo() {
        reconciliationUndo.addLast(ReconciliationRuleSnapshot(_sameTransactionRule.value, _refundRule.value))
        while (reconciliationUndo.size > 10) reconciliationUndo.removeFirst()
        _reconciliationUndoAvailable.value = true
    }

    fun undoReconciliationRules() {
        val previous = reconciliationUndo.removeLastOrNull() ?: return
        reconciliationRulePreferences.edit().putString("same_rule", previous.same.name).putString("refund_rule", previous.refund.name).apply()
        _sameTransactionRule.value = previous.same
        _refundRule.value = previous.refund
        _reconciliationUndoAvailable.value = reconciliationUndo.isNotEmpty()
        if (_state.value.tab == FinanceTab.ORGANIZE) refreshSameTransactions()
    }

    private fun loadCustomCategories(): List<CustomCategory> {
        val raw = categoryPreferences.getString("categories", null) ?: return emptyList()
        return runCatching {
            val array = org.json.JSONArray(raw)
            (0 until array.length()).mapNotNull { index ->
                val item = array.optJSONObject(index) ?: return@mapNotNull null
                val id = item.optString("id").trim()
                val label = item.optString("label").trim()
                if (id.startsWith("CUSTOM_") && label.isNotBlank()) CustomCategory(id, label.take(30)) else null
            }.distinctBy { it.id }
        }.getOrDefault(emptyList())
    }

    private fun saveCustomCategories(categories: List<CustomCategory>) {
        val array = org.json.JSONArray()
        categories.forEach { category ->
            array.put(org.json.JSONObject().apply {
                put("id", category.id)
                put("label", category.label)
            })
        }
        categoryPreferences.edit().putString("categories", array.toString()).apply()
        _customCategories.value = categories
    }

    /** 创建一个可用于账单分类、筛选和统计的本机标签；同名标签直接复用。 */
    fun addCustomCategory(rawLabel: String): CustomCategory? {
        val label = rawLabel.trim().replace(Regex("\\s+"), " ").take(30)
        if (label.isBlank()) return null
        _customCategories.value.firstOrNull { it.label == label }?.let { return it }
        return CustomCategory(
            id = "CUSTOM_" + UUID.randomUUID().toString().replace("-", ""),
            label = label,
        ).also { created -> saveCustomCategories(_customCategories.value + created) }
    }

    // v0.13.18：演示模式已删除，下面四个分派函数恒走主库。保留 `demo` 形参是为了
    // 不改动全部调用点（它们传进来的都是 `demoMode.value`，永远为 false）。
    private fun daoFor(demo: Boolean): FinanceDao = mainDatabase.dao()

    private fun repositoryFor(demo: Boolean): ImportRepository = mainRepository

    private fun transactionsFor(mode: Boolean): TransactionRepository = mainTransactions
    private fun reconciliationFor(mode: Boolean): ReconciliationRepository = mainReconciliation

    @OptIn(FlowPreview::class)
    private val debouncedSearchQuery: Flow<String> = _filters
        .map { it.search.trim() }
        .distinctUntilChanged()
        .debounce { query ->
            // 清空搜索或 Robolectric 测试环境下立即响应；真实设备输入关键词时防抖 250ms 避免拼音过程频繁查库。
            if (query.isEmpty() || android.os.Build.FINGERPRINT.equals("robolectric", ignoreCase = true)) 0L else 250L
        }
        .distinctUntilChanged()

    private val queryFilters: Flow<TransactionFilters> = combine(
        _filters.map { it.copy(search = "") }.distinctUntilChanged(),
        debouncedSearchQuery,
    ) { nonSearch, search -> nonSearch.copy(search = search) }
        .distinctUntilChanged()

    val transactions: StateFlow<TransactionFeed> = combine(demoMode, queryFilters, displayLimit, _viewOptions) { mode, filters, limit, options ->
        TransactionListRequest(mode, filters, limit, options)
    }.combine(_autoRules) { request, _ -> request }
        .combine(_fxPanel) { request, panel -> request.copy(fxResult = panel?.takeIf { it.demoMode == request.demo }?.result) }
        .flatMapLatest { request ->
        val mode = request.demo
        val options = request.options
        // 列表里的 selfTransferOnly 只是 options 的投影，绝不再单独生效（审计 §9.1）。
        val filter = request.filters.copy(selfTransferOnly = options.selfTransferOnly)
        val limit = if ((filter.sort == TransactionSort.AMOUNT_DESC || filter.sort == TransactionSort.AMOUNT_ASC) && request.fxResult != null) 2_000 else request.limit
        val dao = daoFor(mode)
        val repository = transactionsFor(mode)
        // v0.15：「隐藏不计入个人收支的交易」是显示规则，判定结果作为一条文本参数进 SQL，
        // 因此列表分页仍然准确（P0-10）。规则关闭时 csv 恒为空串，这条链路完全不产生查询。
        val csvFlow = nonContributingCsvFlow(mode, options)
        val monthsAndSplitsFlow = combine(dao.availableMonthsFlow(), dao.observeAllSplitsFlow()) { months, splits -> months to splits }
        csvFlow.flatMapLatest { nonContributingCsv ->
        combine(
            repository.observeTransactions(
                filter.providerId, filter.categoryId, filter.month, filter.search.trim(), limit,
                filter.merchant, direction = filter.direction, selfTransferOnly = options.selfTransferOnly,
                dateFrom = filter.dateFrom, dateTo = filter.dateTo,
                // 审计 P0-02 / P0-10：可见性**只**在 SQL 里判定，不再在取到 limit 之后做客户端过滤，
                // 否则「前 200 笔恰好全被隐藏」时列表会空着却仍提示还有更多。
                excludeSelfTransfers = options.excludeSelfTransfers,
                excludeReconciledRefunds = options.excludeReconciledRefunds,
                refundOnly = options.refundOnly,
                excludeInvalid = options.excludeInvalid,
                invalidOnly = options.invalidOnly,
                hidden = options.hidden,
                nonContributingCsv = nonContributingCsv,
                sort = filter.sort.name,
            ),
            repository.observeMatchingCount(
                filter.providerId, filter.categoryId, filter.month, filter.search.trim(),
                filter.merchant, direction = filter.direction, selfTransferOnly = options.selfTransferOnly,
                dateFrom = filter.dateFrom, dateTo = filter.dateTo,
                excludeSelfTransfers = options.excludeSelfTransfers,
                excludeReconciledRefunds = options.excludeReconciledRefunds,
                refundOnly = options.refundOnly,
                excludeInvalid = options.excludeInvalid,
                invalidOnly = options.invalidOnly,
                hidden = options.hidden,
                nonContributingCsv = nonContributingCsv,
            ),
            // 同一套基本筛选、但**不**套显示规则：用于「共 N 笔，当前显示 0 笔」的空态说明。
            // 这里刻意传 SHOW_ALL + 空 csv：它是「隐藏之前一共有多少笔」的锚点，
            // 否则用户一开隐藏，空态提示会跟着变成 0 笔，反而看不出是被规则挡住的。
            repository.observeMatchingCount(
                filter.providerId, filter.categoryId, filter.month, filter.search.trim(),
                filter.merchant, direction = filter.direction, selfTransferOnly = false,
                dateFrom = filter.dateFrom, dateTo = filter.dateTo,
                excludeSelfTransfers = false,
                excludeReconciledRefunds = false,
                hidden = HiddenVisibility.SHOW_ALL,
                nonContributingCsv = "",
            ),
            // v0.13.2：拆分项只用于**显示**（行内多分类标签），不带进任何可见性判定。
            // 月份与拆分先合并成一个源：`combine` 只有 5 个参数的具名重载，多一路就得先配对。
            monthsAndSplitsFlow,
            // v0.15：隐藏标记（全库口径，不随筛选变化）：既给「排除 N」文案，也给详情页判断
            // 当前是「隐藏」还是「恢复显示」。只读显示层，不参与任何金额计算。
            dao.eventDisplayFlagsFlow(),
        ) { events, count, totalCount, monthsAndSplits, displayFlags ->
            val (months, splits) = monthsAndSplits
            // 审计 P0-01 补充：用户在「自动规则」里自建的「本人互转」规则只存在于内存
            // （AutoRuleRegistry），SQL 的自转谓词看不到它们。这类记录命中率极低，
            // 但一旦命中，勾了「排除」却还留在列表里就是明显错误，因此这里对
            // 「仅自动语义且未写库」的行做一次减法；手动标记与内置语义仍完全由 SQL 判定。
            val customRuleSelfIds = if (options.excludeSelfTransfers) {
                events.filter { it.selfTransferDecision.isNullOrEmpty() && SelfTransferProjection.of(it).isSelf }
                    .map { it.eventId }
                    .toSet()
            } else {
                emptySet()
            }
            val visible = if (customRuleSelfIds.isEmpty()) {
                events
            } else {
                events.filterNot { it.eventId in customRuleSelfIds }
            }
            TransactionFeed(
                demoMode = mode,
                filters = filter,
                events = events,
                visibleEvents = visible,
                matchingCount = count,
                allMatchingCount = totalCount,
                customRuleHiddenCount = customRuleSelfIds.size,
                hiddenEventIds = displayFlags.filter { it.hidden }.map { it.eventId }.toSet(),
                hiddenCount = displayFlags.count { it.hidden },
                splitsByEvent = splitPartsOf(visible, splits),
                months = months,
                limit = limit,
                loading = false,
            )
        }
            .flowOn(Dispatchers.Default)
            .onStart { emit(TransactionFeed(demoMode = mode, filters = filter, limit = limit)) }
        }
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(60_000), TransactionFeed())

    /**
     * v0.13.2：把列表里**金额守恒**的拆分整理成 eventId -> 各项，供交易行显示多个分类标签。
     *
     * 只认 [AmountSplitRules.validParts] 认可的拆分（合计等于原金额、至少两项）——金额不守恒的
     * 半成品草稿不参与显示，也不参与统计，两边口径必须一致。金额取自列表里同一行的
     * `amountDecimal`，因此「原币金额」与「折算金额」的差异不会影响这里。
     */
    private fun splitPartsOf(
        events: List<EventWithProvenance>,
        splits: List<EventAmountSplitEntity>,
    ): Map<String, List<AmountSplitPart>> {
        if (splits.isEmpty() || events.isEmpty()) return emptyMap()
        val amountById = events.associate { it.eventId to it.amountDecimal }
        return splits.groupBy { it.eventId }.mapNotNull { (eventId, rows) ->
            val total = amountById[eventId] ?: return@mapNotNull null
            val parts = AmountSplitRules.validParts(total, rows) ?: return@mapNotNull null
            if (parts.size < 2) null else eventId to parts
        }.toMap()
    }

    val summary: StateFlow<SummarySnapshot> = combine(demoMode, queryFilters, _viewOptions, _summaryMode) { demo, filter, options, mode ->
        // 列表专用可见性（hidden / hideNonContributing）不影响金额汇总，归一化后去重避免误触发重算。
        val effectiveOptions = options.copy(hidden = HiddenVisibility.HIDE_HIDDEN, hideNonContributing = false)
        SummarySnapshot(
            demoMode = demo,
            filters = filter.copy(selfTransferOnly = effectiveOptions.selfTransferOnly),
            excludeSelfTransfers = effectiveOptions.excludeSelfTransfers,
            excludeReconciledRefunds = effectiveOptions.excludeReconciledRefunds,
            mode = mode,
            options = effectiveOptions,
        )
    }.combine(_autoRules) { request, rules -> request to rules }
        .distinctUntilChanged()
        .flatMapLatest { (request, _) ->
        val filter = request.filters
        val options = request.options
        transactionsFor(request.demoMode).observeSummary(
            filter.providerId, filter.categoryId, filter.month, filter.search.trim(),
            options.excludeSelfTransfers, mode = request.mode,
            merchant = filter.merchant, direction = filter.direction,
            selfTransferOnly = options.selfTransferOnly,
            dateFrom = filter.dateFrom, dateTo = filter.dateTo,
            excludeReconciledRefunds = options.excludeReconciledRefunds,
            refundOnly = options.refundOnly,
            excludeInvalid = options.excludeInvalid,
            invalidOnly = options.invalidOnly,
        )
            .map { request.copy(value = it, loading = false) }
            .onStart { emit(request) }
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(60_000), SummarySnapshot())

    /**
     * 统计页数据流。
     *
     * - 日期区间在这里解析（`today` 注入，便于纯函数测试固定日期）；
     * - 所有筛选（平台 / 分类 / 商户 / 方向 / 起止日期）都下推 SQL，与列表使用同一段条件；
     * - 自定义区间无效时不下推日期条件并给出中文提示，避免悄悄变成「全部」；
     * - 审计 P0-11：**本人互转 / 退款可见性也来自 [_viewOptions]**，不再只读统计页私有布尔，
     *   否则「账单页隐藏了互转、统计页还算进去」。
     */
    val statistics: StateFlow<StatisticsFeed> = combine(demoMode, _statisticsFilters, _merchantAliases, _autoRules, _viewOptions) { demo, filters, aliases, rules, options ->
        // 列表专用可见性（hidden / hideNonContributing）不影响统计，归一化后去重避免误触发全量重算。
        val effectiveOptions = options.copy(hidden = HiddenVisibility.HIDE_HIDDEN, hideNonContributing = false)
        StatisticsRequest(demo, filters, aliases, rules, effectiveOptions)
    }.distinctUntilChanged().flatMapLatest { request ->
        val demo = request.demo
        val filters = request.filters
        val aliases = request.aliases
        val options = request.options
        val today = LocalDate.now()
        val dateRange = filters.resolvedRange(today)
        val notice = if (filters.range == StatisticsRange.CUSTOM && dateRange == null) {
            "自定义时间段无效（需要 yyyy-MM-dd 且开始不晚于结束），暂不按日期筛选"
        } else {
            null
        }
        transactionsFor(demo).observeStatistics(
            providerId = filters.providerId,
            categoryId = filters.categoryId,
            merchant = filters.merchant,
            direction = filters.direction,
            dateFrom = dateRange?.from,
            dateTo = dateRange?.to,
            excludeSelfTransfers = options.excludeSelfTransfers,
            mode = filters.mode,
            merchantAliases = MerchantAliasStore.toMap(aliases),
            selfTransferOnly = options.selfTransferOnly,
            excludeReconciledRefunds = options.excludeReconciledRefunds,
            refundOnly = options.refundOnly,
            excludeInvalid = options.excludeInvalid,
            invalidOnly = options.invalidOnly,
        )
            .map { StatisticsFeed(demo, filters, dateRange, it, loading = false, rangeNotice = notice) }
            .onStart { emit(StatisticsFeed(demo, filters, dateRange, loading = true, rangeNotice = notice)) }
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(60_000), StatisticsFeed())

    private data class StatisticsRequest(
        val demo: Boolean,
        val filters: StatisticsFilters,
        val aliases: List<MerchantAliasGroup>,
        val autoRules: List<AutoRule>,
        val options: LedgerViewOptions,
    )

    private data class InsightsRequest(
        val mode: SummaryMode,
        val aliases: List<MerchantAliasGroup>,
        val autoRules: List<AutoRule>,
        val options: LedgerViewOptions,
        val budget: BudgetConfig,
    )

    /** 统计页三大洞察（月/年趋势与复盘 + 固定支出/订阅 + 预算进度与异常提醒），共享一次全库读取。 */
    val ledgerInsights: StateFlow<LedgerInsightsSnapshot> = combine(
        _statisticsFilters.map { it.mode }.distinctUntilChanged(),
        _merchantAliases,
        _autoRules,
        _viewOptions.map { it.copy(hidden = HiddenVisibility.HIDE_HIDDEN, hideNonContributing = false) }.distinctUntilChanged(),
        _budgetConfig,
    ) { mode, aliases, rules, options, budget ->
        InsightsRequest(mode, aliases, rules, options, budget)
    }.distinctUntilChanged().flatMapLatest { req ->
        mainTransactions.observeInsightsBase(
            excludeReconciledRefunds = req.options.excludeReconciledRefunds,
            refundOnly = req.options.refundOnly,
            excludeInvalid = req.options.excludeInvalid,
            invalidOnly = req.options.invalidOnly,
        ).map { (rows, refunds, splits) ->
            val aliasMap = MerchantAliasStore.toMap(req.aliases)
            val splitsByEvent = splits.groupBy { it.eventId }
            val today = LocalDate.now()
            val trend = TrendAnalyzer.analyze(
                rows = rows,
                refunds = refunds,
                splitsByEvent = splitsByEvent,
                excludeSelfTransfers = req.options.excludeSelfTransfers,
                mode = req.mode,
                merchantAliases = aliasMap,
            )
            val recurring = RecurringExpenseDetector.detect(
                rows = rows,
                refunds = refunds,
                merchantAliases = aliasMap,
                today = today,
            )
            val budget = BudgetAnalyzer.analyze(
                rows = rows,
                config = req.budget,
                refunds = refunds,
                splitsByEvent = splitsByEvent,
                merchantAliases = aliasMap,
                today = today,
            )
            LedgerInsightsSnapshot(
                trend = trend,
                recurring = recurring,
                budget = budget,
                loading = false,
            )
        }.flowOn(Dispatchers.Default)
            .onStart { emit(LedgerInsightsSnapshot(loading = true)) }
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(60_000), LedgerInsightsSnapshot())

    fun saveBudgetConfig(config: BudgetConfig) {
        BudgetStore.save(budgetPreferences, config)
        _budgetConfig.value = config
        _state.value = _state.value.copy(notice = "月度预算设置已保存")
    }

    fun saveNasBackupUrl(url: String) {
        val cleaned = url.trim().trimEnd('/')
        if (!cleaned.startsWith("http://") && !cleaned.startsWith("https://")) {
            _backupState.value = _backupState.value.copy(notice = "请输入以 http:// 或 https:// 开头的 NAS 地址", isError = true)
            return
        }
        NasBackupClient.saveBaseUrl(getApplication(), cleaned)
        _backupState.value = _backupState.value.copy(nasUrl = cleaned, notice = "NAS 备份地址已保存", isError = false)
        refreshNasBackupMeta()
    }

    fun refreshNasBackupMeta() {
        val url = _backupState.value.nasUrl
        viewModelScope.launch {
            runCatching { NasBackupClient.fetchMeta(url) }
                .onSuccess { meta ->
                    _backupState.value = _backupState.value.copy(nasMeta = meta)
                }
        }
    }

    fun backupToNas(passphrase: String) {
        if (_backupState.value.busy) return
        val url = _backupState.value.nasUrl
        _backupState.value = _backupState.value.copy(busy = true, notice = "正在打包加密并上传到 NAS…", isError = false)
        viewModelScope.launch {
            runCatching {
                val (encrypted, manifest) = BackupRestoreManager.createEncryptedBackup(getApplication(), passphrase)
                val meta = NasBackupClient.uploadLatest(url, encrypted)
                NasBackupClient.saveLastBackupEpochMs(getApplication(), manifest.createdAtEpochMs)
                Triple(manifest, meta, encrypted.size)
            }.onSuccess { (manifest, meta, sizeBytes) ->
                val kb = (sizeBytes / 1024).coerceAtLeast(1)
                _backupState.value = _backupState.value.copy(
                    busy = false,
                    nasMeta = meta,
                    lastBackupEpochMs = manifest.createdAtEpochMs,
                    notice = "已加密备份到 NAS（${manifest.eventCount} 笔交易，${kb} KB，保留最近 ${meta.historyCount} 份历史）",
                    isError = false,
                )
            }.onFailure { err ->
                _backupState.value = _backupState.value.copy(
                    busy = false,
                    notice = err.message ?: "备份到 NAS 失败",
                    isError = true,
                )
            }
        }
    }

    fun restoreFromNas(passphrase: String) {
        if (_backupState.value.busy) return
        val url = _backupState.value.nasUrl
        _backupState.value = _backupState.value.copy(busy = true, notice = "正在从 NAS 拉取并解密恢复…", isError = false)
        viewModelScope.launch {
            runCatching {
                val encrypted = NasBackupClient.downloadLatest(url)
                BackupRestoreManager.restoreEncryptedBackup(getApplication(), encrypted, passphrase)
            }.onSuccess { manifest ->
                _backupState.value = _backupState.value.copy(
                    busy = false,
                    notice = "已恢复 ${manifest.eventCount} 笔交易及全部配置，正在重启界面加载最新数据…",
                    isError = false,
                    restoreCompletedRestartNeeded = true,
                )
            }.onFailure { err ->
                _backupState.value = _backupState.value.copy(
                    busy = false,
                    notice = err.message ?: "从 NAS 恢复失败",
                    isError = true,
                )
            }
        }
    }

    fun exportEncryptedBackupToUri(uri: Uri, passphrase: String) {
        if (_backupState.value.busy) return
        _backupState.value = _backupState.value.copy(busy = true, notice = "正在生成加密备份文件…", isError = false)
        viewModelScope.launch {
            runCatching {
                val (encrypted, manifest) = BackupRestoreManager.createEncryptedBackup(getApplication(), passphrase)
                withContext(Dispatchers.IO) {
                    getApplication<Application>().contentResolver.openOutputStream(uri)?.use { out ->
                        out.write(encrypted)
                        out.flush()
                    } ?: error("无法写入所选文件位置")
                }
                NasBackupClient.saveLastBackupEpochMs(getApplication(), manifest.createdAtEpochMs)
                manifest to encrypted.size
            }.onSuccess { (manifest, sizeBytes) ->
                val kb = (sizeBytes / 1024).coerceAtLeast(1)
                _backupState.value = _backupState.value.copy(
                    busy = false,
                    lastBackupEpochMs = manifest.createdAtEpochMs,
                    notice = "已导出加密备份（${manifest.eventCount} 笔交易，${kb} KB）",
                    isError = false,
                )
            }.onFailure { err ->
                _backupState.value = _backupState.value.copy(
                    busy = false,
                    notice = err.message ?: "导出加密备份失败",
                    isError = true,
                )
            }
        }
    }

    fun restoreEncryptedBackupFromUri(uri: Uri, passphrase: String) {
        if (_backupState.value.busy) return
        _backupState.value = _backupState.value.copy(busy = true, notice = "正在校验并解密恢复备份文件…", isError = false)
        viewModelScope.launch {
            runCatching {
                val encrypted = withContext(Dispatchers.IO) {
                    getApplication<Application>().contentResolver.openInputStream(uri)?.use { it.readBytes() }
                        ?: error("无法读取所选备份文件")
                }
                BackupRestoreManager.restoreEncryptedBackup(getApplication(), encrypted, passphrase)
            }.onSuccess { manifest ->
                _backupState.value = _backupState.value.copy(
                    busy = false,
                    notice = "已恢复 ${manifest.eventCount} 笔交易及全部配置，正在重启界面加载最新数据…",
                    isError = false,
                    restoreCompletedRestartNeeded = true,
                )
            }.onFailure { err ->
                _backupState.value = _backupState.value.copy(
                    busy = false,
                    notice = err.message ?: "恢复备份失败",
                    isError = true,
                )
            }
        }
    }

    fun exportStandardizedCsvToUri(uri: Uri) {
        if (_backupState.value.busy) return
        _backupState.value = _backupState.value.copy(busy = true, notice = "正在导出清洗去重后的标准 CSV…", isError = false)
        viewModelScope.launch {
            runCatching {
                val (rows, refunds, splits) = mainTransactions.loadRowsForCsvExport()
                val csv = withContext(Dispatchers.Default) {
                    LedgerCsvExporter.exportCsv(
                        rows = rows,
                        refunds = refunds,
                        splitsByEvent = splits,
                        merchantAliases = MerchantAliasStore.toMap(_merchantAliases.value),
                        customCategories = _customCategories.value,
                        excludeSelfTransfers = _viewOptions.value.excludeSelfTransfers,
                    )
                }
                withContext(Dispatchers.IO) {
                    getApplication<Application>().contentResolver.openOutputStream(uri)?.use { out ->
                        out.write(csv.toByteArray(Charsets.UTF_8))
                        out.flush()
                    } ?: error("无法写入所选 CSV 文件")
                }
                rows.size
            }.onSuccess { count ->
                _backupState.value = _backupState.value.copy(
                    busy = false,
                    notice = "已导出标准 CSV（共 $count 笔去重规范交易，UTF-8 BOM，Excel 可直接打开）",
                    isError = false,
                )
            }.onFailure { err ->
                _backupState.value = _backupState.value.copy(
                    busy = false,
                    notice = err.message ?: "导出 CSV 失败",
                    isError = true,
                )
            }
        }
    }

    fun consumeRestoreRestartFlag() {
        _backupState.value = _backupState.value.copy(restoreCompletedRestartNeeded = false)
    }

    init {
        AutoRuleRegistry.replace(_autoRules.value, useFallback = !autoRulePreferences.contains("rules"))
        // v17 升级后首次启动自动补刷非常规历史日期的索引列（常规格式已在 SQL 迁移内瞬间完成）。
        viewModelScope.launch(Dispatchers.IO) {
            runCatching { mainTransactions.backfillOccurredDateIsoIfNeeded() }
        }
        enrichTransactions(false)
        // 以前成功折算过的账本，重新打开 App 时默认恢复人民币等目标币种显示。
        scheduleFxRestore(false)
    }

    private fun loadAutoRules(): List<AutoRule> = readStoredAutoRules().first

    private fun loadAutoRuleMigrationNotice(): String? = readStoredAutoRules().second

    /**
     * 读回持久化的规则表并做版本迁移，同时算出「规则页要提示的冲突」。
     *
     * v0.14（规格 §3.2）：`AutoRuleRegistry` 存的是整张表，所以只改 Kotlin 默认值
     * **不会**更新手机里同 id 的旧正则。这里交给 [DefaultLedgerRules.migrateVersioned]：
     * 逐字等于历史默认模板的 → 安全升级；被用户改过的 → 原样保留并进 [conflictNotice]。
     */
    private fun readStoredAutoRules(): Pair<List<AutoRule>, String?> {
        val raw = autoRulePreferences.getString("rules", null)
            ?: return AutoRuleDefaults.rules to null
        return runCatching {
            val array = org.json.JSONArray(raw)
            val parsed = (0 until array.length()).mapNotNull { index ->
                val item = array.optJSONObject(index) ?: return@mapNotNull null
                val id = item.optString("id")
                val action = AutoRuleAction.entries.firstOrNull { it.name == item.optString("action") } ?: AutoRuleAction.SELF_TRANSFER
                val matchType = AutoRuleMatchType.entries.firstOrNull { it.name == item.optString("matchType") } ?: AutoRuleMatchType.CONTAINS
                val oldDirection = AutoRuleDirection.entries.firstOrNull { it.name == item.optString("direction") } ?: AutoRuleDirection.ANY
                val oldPattern = item.optString("pattern")
                val oldEnabled = item.optBoolean("enabled", true)
                val oldField = AutoRuleField.entries.firstOrNull { it.name == item.optString("field") } ?: AutoRuleField.ANY
                // v0.10 修复旧默认收益规则：它们曾限定为 IN，无法纠正平台导出的 OUT/UNKNOWN；
                // 旧正则也无法匹配“余额宝—收益发放”中的分隔符。只迁移仍保持原默认文本的规则，
                // 用户自己改过表达式或禁用规则的配置不被覆盖。
                val migrated = when {
                    id == "income-yuebao" && action == AutoRuleAction.INCOME &&
                        oldDirection == AutoRuleDirection.IN &&
                        oldPattern == "余额宝收益发放|余额宝收益到账|余额宝收益入账|余额宝收益|余额宝利息" ->
                        AutoRuleDefaults.rules.first { it.id == id }.copy(enabled = oldEnabled, field = oldField)
                    id == "income-fund" && action == AutoRuleAction.INCOME &&
                        oldDirection == AutoRuleDirection.IN &&
                        oldPattern == "基金分红|基金派息|理财收益" ->
                        AutoRuleDefaults.rules.first { it.id == id }.copy(enabled = oldEnabled, field = oldField)
                    else -> null
                }
                migrated ?: AutoRule(
                    id = id,
                    enabled = item.optBoolean("enabled", true),
                    field = oldField,
                    matchType = matchType,
                    pattern = oldPattern,
                    action = action,
                    direction = oldDirection,
                    description = item.optString("description"),
                )
            }.filter { it.id.isNotBlank() && it.pattern.isNotBlank() }
            // v0.13.19：老用户手机里存的是旧默认表（6 条），新默认规则必须合并进去，
            // 否则「花呗还款 / 美团还款 / 借呗还款 = 本人互转」对他们永远不生效。
            // v0.14：合并时带规则版本迁移（见 DefaultLedgerRules.versionHistory）。
            val migration = DefaultLedgerRules.migrateVersioned(parsed)
            migration.rules to migration.conflictNotice()
        }.getOrElse { AutoRuleDefaults.rules to null }
    }

    /** 规则冲突提示文案；没有冲突时返回 null（不打扰用户）。 */
    private fun DefaultLedgerRules.RuleMigration.conflictNotice(): String? {
        if (conflicts.isEmpty()) return null
        val names = conflicts.joinToString("、") { it.description.ifBlank { it.id } }
        return "有 ${conflicts.size} 条默认规则被你自己改过，本次口径调整不会覆盖它们：$names。" +
            "如仍按旧口径处理，可到「自动分类规则」里核对。"
    }

    private fun saveAutoRules(rules: List<AutoRule>, recordUndo: Boolean = true) {
        if (recordUndo && rules != _autoRules.value) {
            autoRuleUndo.addLast(_autoRules.value.toList())
            while (autoRuleUndo.size > 10) autoRuleUndo.removeFirst()
            _autoRuleUndoAvailable.value = true
        }
        val array = org.json.JSONArray()
        rules.forEach { rule ->
            array.put(org.json.JSONObject().apply {
                put("id", rule.id); put("enabled", rule.enabled); put("field", rule.field.name)
                put("matchType", rule.matchType.name); put("pattern", rule.pattern)
                put("action", rule.action.name); put("direction", rule.direction.name); put("description", rule.description)
            })
        }
        autoRulePreferences.edit().putString("rules", array.toString()).apply()
        AutoRuleRegistry.replace(rules, useFallback = false)
        _autoRules.value = rules
    }

    fun saveAutoRulesFromUi(rules: List<AutoRule>) = applyAutoRulesFromUi(rules)

    fun resetAutoRules() {
        applyAutoRulesFromUi(AutoRuleDefaults.rules)
        // 「恢复默认」= 用户主动选择新版口径，冲突提示随之消失。
        _autoRuleMigrationNotice.value = null
    }

    /**
     * 规则页保存 / 恢复默认的统一入口。
     *
     * 与 [saveAutoRulesFromUi] 相同，但会清掉「旧配置可能仍按旧口径」的提示：
     * 用户已经亲手确认过规则表，不能再继续挂着一条过期的警告。
     */
    private fun applyAutoRulesFromUi(rules: List<AutoRule>) {
        saveAutoRules(rules)
        _autoRuleMigrationNotice.value = null
    }

    fun undoAutoRules() {
        val previous = autoRuleUndo.removeLastOrNull() ?: return
        saveAutoRules(previous, recordUndo = false)
        _autoRuleUndoAvailable.value = autoRuleUndo.isNotEmpty()
        // 用户自己做的选择：冲突提示只在「刚读到旧配置」时有意义，撤销后不应继续挂着。
        _autoRuleMigrationNotice.value = null
    }

    /**
     * 应用账单页基本筛选。
     *
     * 审计 P0-01：`filters.selfTransferOnly` 不再是一个独立布尔，而是显示规则里
     * 「本人互转 = 仅互转」的投影。这里把它折进 [_viewOptions]，
     * 并保证「仅互转」与「排除互转」**不可能同时为真**（同一枚举的两个值）。
     */
    private fun applyTransactionFilters(filters: TransactionFilters, preserveBackState: Boolean = false) {
        if (!preserveBackState) _transactionBackFilters.value = null
        invalidateFxConversion()
        displayLimit.value = TRANSACTION_PAGE_SIZE
        val current = _viewOptions.value
        val options = if (filters.selfTransferOnly && !current.selfTransferOnly) {
            current.withSelfTransfer(SelfTransferVisibility.ONLY)
        } else if (!filters.selfTransferOnly && current.selfTransferOnly) {
            current.withSelfTransfer(SelfTransferVisibility.ALL)
        } else {
            current
        }
        if (options != current) {
            _viewOptions.value = options
            saveViewOptions(demoMode.value, options)
        }
        _excludeSelfTransfers.value = options.excludeSelfTransfers
        _excludeReconciledRefunds.value = options.excludeReconciledRefunds
        _filters.value = filters.copy(selfTransferOnly = options.selfTransferOnly)
        // 仅在普通浏览（非统计下钻临时筛选）时保存上次选中的月份，方便下次打开回到同一月。
        if (!preserveBackState && _returnTab.value == null) {
            UiPreferenceStore.saveLedgerMonth(uiPreferences, filters.month)
        }
        scheduleFxRestore()
    }

    fun changeFilters(filters: TransactionFilters) = applyTransactionFilters(filters)

    /** v0.8 统计页筛选变更（同时清理统计页的历史汇率结果，避免用旧范围展示折算额）。 */
    fun changeStatisticsFilters(filters: StatisticsFilters) {
        clearStatisticsFx()
        clearStatisticsChartFx()
        // 审计 P0-01：显示规则（交易可见性）只有 _viewOptions 一个来源。
        // 统计页改筛选时**不能**用 filters.excludeSelfTransfers 反推显示规则 ——
        // 那样会把账单页刚选的「仅看本人互转 / 仅看已匹配退款」重置成全部。
        // 这里反向同步：把当前显示规则写进统计筛选，让两页看到同一批记录。
        val options = _viewOptions.value
        val normalized = if (filters.excludeSelfTransfers == options.excludeSelfTransfers) {
            filters
        } else {
            filters.copy(excludeSelfTransfers = options.excludeSelfTransfers)
        }
        _statisticsFilters.value = normalized
        UiPreferenceStore.saveStatisticsFilters(uiPreferences, normalized)
        if (_summaryMode.value != filters.mode) _summaryMode.value = filters.mode
    }

    fun mergeMerchantAliases(canonical: String, aliases: List<String>) {
        val name = canonical.trim()
        val members = aliases.map(String::trim).filter(String::isNotEmpty).distinct()
        if (name.isEmpty() || members.isEmpty()) return
        pushMerchantUndo()
        val relatedGroups = _merchantAliases.value.filter { group ->
            group.canonical == name ||
                name in group.aliases ||
                group.aliases.any { it in members } ||
                group.canonical in members
        }
        val preservedMembers = relatedGroups
            .flatMap { group -> listOf(group.canonical) + group.aliases }
            .filter(String::isNotEmpty)
        val merged = _merchantAliases.value
            .filterNot { it in relatedGroups }
            .toMutableList()
        merged += MerchantAliasGroup(name, (members + preservedMembers + name).distinct())
        MerchantAliasStore.save(merchantAliasPreferences, merged)
        _merchantAliases.value = merged
    }

    fun removeMerchantAlias(canonical: String) {
        if (_merchantAliases.value.none { it.canonical == canonical }) return
        pushMerchantUndo()
        val updated = _merchantAliases.value.filterNot { it.canonical == canonical }
        MerchantAliasStore.save(merchantAliasPreferences, updated)
        _merchantAliases.value = updated
    }

    private fun pushMerchantUndo() {
        merchantUndo.addLast(_merchantAliases.value.toList())
        while (merchantUndo.size > 10) merchantUndo.removeFirst()
        _merchantUndoAvailable.value = true
    }

    fun undoMerchantAlias() {
        val previous = merchantUndo.removeLastOrNull() ?: return
        MerchantAliasStore.save(merchantAliasPreferences, previous)
        _merchantAliases.value = previous
        _merchantUndoAvailable.value = merchantUndo.isNotEmpty()
    }

    /** v0.8 清除统计页全部筛选（保留已保存的「排除本人互转」与口径偏好）。 */
    fun resetStatisticsFilters() {
        val current = _statisticsFilters.value
        changeStatisticsFilters(
            StatisticsFilters(
                excludeSelfTransfers = current.excludeSelfTransfers,
                mode = current.mode,
            ),
        )
    }

    /** v0.8 从一笔交易快速只看该商户（列表筛选，下推 SQL）。 */
    fun filterByMerchant(merchant: String) {
        val trimmed = merchant.trim()
        if (trimmed.isEmpty()) return
        if (_state.value.tab == FinanceTab.TRANSACTIONS && _filters.value.merchant != trimmed) {
            _transactionBackFilters.value = _filters.value
        }
        applyTransactionFilters(_filters.value.copy(merchant = trimmed), preserveBackState = true)
        jumpToTransactionsFrom(_state.value.tab)
    }

    /** v0.8 统计页跳转：带上商户条件打开交易列表（口径保持一致）。 */
    fun openTransactionsForMerchant(merchant: String) {
        val statistics = _statisticsFilters.value
        applyStatisticsDrilldownContext(statistics)
        changeFilters(transactionFiltersFromStatistics(statistics).copy(merchant = merchant.trim().ifBlank { null }))
        jumpToTransactionsFrom(_state.value.tab)
    }

    fun openTransactionsForCategory(category: String) {
        val id = category.trim().ifBlank { return }
        val statistics = _statisticsFilters.value
        applyStatisticsDrilldownContext(statistics)
        changeFilters(transactionFiltersFromStatistics(statistics).copy(categoryId = id))
        jumpToTransactionsFrom(_state.value.tab)
    }

    /** 从统计热力图打开某个自然日的完整账单明细，并保留统计页的来源/方向/分类筛选。 */
    fun openTransactionsForDate(date: String, statisticsFilters: StatisticsFilters = _statisticsFilters.value) {
        val normalized = date.trim().ifBlank { return }
        applyStatisticsDrilldownContext(statisticsFilters)
        changeFilters(transactionFiltersFromStatistics(statisticsFilters).copy(dateFrom = normalized, dateTo = normalized))
        jumpToTransactionsFrom(_state.value.tab)
    }

    /** 从月度趋势图点击柱子跳转该月交易明细，并支持系统返回回到统计页。 */
    fun openTransactionsForMonth(month: String) {
        val normalized = month.trim().ifBlank { return }
        val statistics = _statisticsFilters.value
        applyStatisticsDrilldownContext(statistics)
        changeFilters(TransactionFilters(month = normalized))
        jumpToTransactionsFrom(_state.value.tab)
    }

    /** 将统计页筛选完整带入账单明细，避免下钻后悄悄扩大时间、来源或收支范围。 */
    private fun transactionFiltersFromStatistics(filters: StatisticsFilters): TransactionFilters {
        val range = filters.resolvedRange(LocalDate.now())
        return TransactionFilters(
            providerId = filters.providerId,
            categoryId = filters.categoryId,
            dateFrom = range?.from,
            dateTo = range?.to,
            direction = filters.direction,
            merchant = filters.merchant.trim().ifBlank { null },
        )
    }

    private fun applyStatisticsDrilldownContext(filters: StatisticsFilters) {
        // 审计 S-04：只在首次下钻时记录原显示规则，返回时还原。
        if (drilldownPreviousOptions == null) drilldownPreviousOptions = _viewOptions.value
        _summaryMode.value = filters.mode
        // 互转可见性同样走单一来源：从统计页下钻时按统计页的开关同步总账显示规则。
        val options = _viewOptions.value.withSelfTransfer(
            if (filters.excludeSelfTransfers) SelfTransferVisibility.HIDE else SelfTransferVisibility.ALL,
        )
        if (options != _viewOptions.value) {
            _viewOptions.value = options
            saveViewOptions(demoMode.value, options)
        }
        _excludeSelfTransfers.value = options.excludeSelfTransfers
        _excludeReconciledRefunds.value = options.excludeReconciledRefunds
    }

    /**
     * v0.10 进入「交易明细」页。若非交易页跳入，记录返回目标，使系统返回能回到原标签页。
     * 从交易页自身进入（如点商户）不记录，返回仍按系统默认。
     */
    private fun jumpToTransactionsFrom(from: FinanceTab) {
        if (from != FinanceTab.TRANSACTIONS) _transactionBackFilters.value = null
        _returnTab.value = if (from != FinanceTab.TRANSACTIONS) from else _returnTab.value
        _state.value = _state.value.copy(tab = FinanceTab.TRANSACTIONS)
    }

    /**
     * v0.10 交易明细页的系统返回：回到进入前所在的标签页（当前为统计页），并清除返回标记。
     * 只负责「跨标签页返回」；明细页内的抽屉按期关闭由各 ModalBottomSheet 自行处理。
     */
    fun navigateBackFromTransactions() {
        val target = _returnTab.value
        if (target != null) {
            _returnTab.value = null
            _transactionBackFilters.value = null
            restoreDrilldownOptions()
            _state.value = _state.value.copy(tab = target)
            return
        }
        val previousFilters = _transactionBackFilters.value ?: return
        _transactionBackFilters.value = null
        restoreDrilldownOptions()
        applyTransactionFilters(previousFilters, preserveBackState = true)
    }

    /** 审计 S-04：还原下钻前的显示规则（互转/退款三态），并同步旧布尔镜像。 */
    private fun restoreDrilldownOptions() {
        val previous = drilldownPreviousOptions ?: return
        drilldownPreviousOptions = null
        val current = _viewOptions.value
        if (previous == current) return
        _viewOptions.value = previous
        saveViewOptions(demoMode.value, previous)
        _excludeSelfTransfers.value = previous.excludeSelfTransfers
        _excludeReconciledRefunds.value = previous.excludeReconciledRefunds
        _filters.value = _filters.value.copy(selfTransferOnly = previous.selfTransferOnly)
    }

    /**
     * 继续加载更多交易。
     *
     * v0.13.5：上限从 2 000 提到 20 000。支付宝/微信一年导出就有 2 000~3 000 行，
     * 旧上限会让「1 月的记录」永远加载不出来 —— 用户完全无法在列表里翻到它，
     * 只能在搜索框里精确匹配才有机会看到。个人账本逐条 20 000 条的内存占用仍在可控范围。
     */
    fun loadMoreTransactions() {
        displayLimit.value = (displayLimit.value + TRANSACTION_PAGE_SIZE).coerceAtMost(MAX_TRANSACTION_LIMIT)
    }

    fun clearNotice() { _state.value = _state.value.copy(notice = null) }

    fun explainRecord(event: EventWithProvenance) {
        explanationJob?.cancel()
        val demo = demoMode.value
        _recordExplanation.value = RecordExplanationState(event.eventId)
        explanationJob = viewModelScope.launch {
            val explanation = try { transactionsFor(demo).explainReview(event.eventId) }
            catch (cancelled: CancellationException) { throw cancelled }
            catch (_: Exception) { ReviewExplanation("记录说明暂未加载", listOf("原始记录仍保留，可重新进入详情核对。")) }
            if (demoMode.value == demo) _recordExplanation.value = RecordExplanationState(event.eventId, explanation, false)
        }
    }

    fun setSummaryMode(mode: SummaryMode) {
        invalidateFxConversion()
        _summaryMode.value = mode
        summaryPreferences.edit().putString(summaryModeKey(demoMode.value), mode.name).apply()
        scheduleFxRestore()
    }

    /**
     * v0.13.15：详情页的退款拆解（一笔付款可能分多次部分退款）。
     *
     * 只读，按 eventId 命中才写入；换到别的交易时旧结果不会串台。
     */
    fun loadRefundBreakdown(eventId: String) {
        refundBreakdownJob?.cancel()
        val demo = demoMode.value
        _refundBreakdown.value = RefundBreakdownState(eventId)
        refundBreakdownJob = viewModelScope.launch {
            val breakdown = try { reconciliationFor(demo).refundBreakdown(eventId) }
            catch (cancelled: CancellationException) { throw cancelled }
            catch (_: Exception) { null }
            if (demoMode.value == demo) {
                _refundBreakdown.value = RefundBreakdownState(eventId, breakdown, false)
            }
        }
    }

    /**
     * v0.16（规格 §B4）：为详情页加载一次「规则命中诊断」。
     *
     * 只读：不写库、不改决定、不触发历史重算；只查这一笔，不扫全表。
     */
    fun loadRuleDiagnosis(eventId: String) {
        ruleDiagnosisJob?.cancel()
        val demo = demoMode.value
        _ruleDiagnosis.value = RuleDiagnosisState(eventId)
        ruleDiagnosisJob = viewModelScope.launch {
            val diagnosis = try { RuleDiagnosisRepository(mainDatabase).diagnose(eventId) }
            catch (cancelled: CancellationException) { throw cancelled }
            catch (_: Exception) { null }
            if (demoMode.value == demo) _ruleDiagnosis.value = RuleDiagnosisState(eventId, diagnosis, false)
        }
    }

    fun clearRuleDiagnosis() {
        ruleDiagnosisJob?.cancel()
        _ruleDiagnosis.value = null
    }

    /** 取消某一条退款关联（多笔部分退款时逐笔撤），成功后立刻刷新拆解与汇总。 */
    fun cancelRefundPart(paymentEventId: String, linkId: String) {
        if (linkId.isBlank()) return
        viewModelScope.launch {
            try { reconciliationFor(demoMode.value).unlink(linkId) }
            catch (cancelled: CancellationException) { throw cancelled }
            catch (error: Exception) {
                _state.value = _state.value.copy(notice = error.message ?: "取消退款关联失败，请重试")
                return@launch
            }
            loadRefundBreakdown(paymentEventId)
            _state.value = _state.value.copy(notice = "已取消这条退款关联")
        }
    }

    private fun invalidateFxConversion() {
        fxSequence.incrementAndGet()
        fxJob?.cancel()
        _fxPanel.value = null
    }

    /** 筛选或统计口径变化后，沿用上次成功的目标币种重新计算首页总额。 */
    private fun scheduleFxRestore(mode: Boolean = demoMode.value) {
        val target = readFxTarget(mode) ?: return
        fxRestoreJob?.cancel()
        fxRestoreJob = viewModelScope.launch {
            delay(350)
            if (demoMode.value == mode && readFxTarget(mode) == target) convertCurrency(target)
        }
    }

    /** 用户明确切回原币种，同时关闭下次启动的默认折算。 */
    fun clearFxConversion() {
        fxRestoreJob?.cancel()
        clearFxTarget(demoMode.value)
        invalidateFxConversion()
    }

    private data class FxLedgerInput(val rows: List<TransactionSummaryRow>, val refunds: List<RefundLinkRow>)

    private data class StatisticsFxInput(
        val rows: List<TransactionSummaryRow>,
        val refunds: List<RefundLinkRow>,
        val splits: List<EventAmountSplitEntity>,
    )

    private data class StatisticsFxRow(
        val row: TransactionSummaryRow,
        val contribution: FxContribution,
    )

    fun convertCurrency(target: String = "CNY", forceRefresh: Boolean = false) {
        fxRestoreJob?.cancel()
        invalidateFxConversion()
        val sequence = fxSequence.get()
        val demo = demoMode.value
        val filters = _filters.value
        val exclude = _excludeSelfTransfers.value
        val options = _viewOptions.value
        val mode = _summaryMode.value
        val dao = daoFor(demo)
        _fxPanel.value = FxPanelState(demoMode = demo, targetCurrency = target)
        fxJob = viewModelScope.launch {
            try {
                var refreshRequested = forceRefresh
                combine(
                    dao.reconciledSummaryRowsFlow(
                        filters.providerId, filters.categoryId, filters.month, filters.search.trim(),
                        filters.merchant, filters.direction, filters.dateFrom, filters.dateTo,
                        options.selfTransferOnly, exclude, options.refund.sqlMode,
                        VALIDITY_MODE_ALL,
                    ),
                    dao.refundLinkRowsFlow(),
                ) { rows, refunds -> FxLedgerInput(rows, refunds) }
                    .distinctUntilChanged()
                    .collectLatest { input ->
                        if (fxSequence.get() == sequence) _fxPanel.value = FxPanelState(demo, target)
                        val contributions = withContext(Dispatchers.Default) {
                            val byParent = input.refunds.groupBy { it.primaryEventId }
                            val bySecondary = input.refunds.groupBy { it.secondaryEventId }
                            input.rows.mapIndexedNotNull { index, row ->
                                if (index % 128 == 0) coroutineContext.ensureActive()
                                val relevant = (byParent[row.eventId].orEmpty() + bySecondary[row.eventId].orEmpty()).distinct()
                                val one = TransactionSummaryCalculator.calculate(listOf(row), exclude, refunds = relevant, mode = mode)
                                if (one.includedCount == 0) null else one.currencies.firstOrNull()?.let { totals ->
                                    FxContribution(row.eventId, EventTimeParser.parse(row.occurredAtText)?.date?.toString().orEmpty(), totals.currency, totals.incomeDecimal, totals.expenseDecimal)
                                }
                            }
                        }
                        val result = forexRepository.convert(contributions, target, refreshRequested) { progress ->
                            if (fxSequence.get() == sequence) _fxPanel.value = _fxPanel.value?.copy(progress = progress)
                        }
                        refreshRequested = false
                        if (fxSequence.get() == sequence) {
                            if (result.convertedCount > 0 || result.missingCount == 0) saveFxTarget(demo, result.targetCurrency)
                            _fxPanel.value = FxPanelState(demo, target, loading = false, result = result)
                        }
                    }
            } catch (cancelled: CancellationException) { throw cancelled }
            catch (error: Exception) {
                if (fxSequence.get() == sequence) _fxPanel.value = FxPanelState(demo, target, loading = false, error = "折算未完成：${error.message ?: "请重试"}；仍保留各原币种统计")
            }
        }
    }

    fun clearStatisticsFx() {
        statisticsFxSequence.incrementAndGet()
        statisticsFxJob?.cancel()
        _statisticsFx.value = null
    }

    fun clearStatisticsChartFx() {
        statisticsChartFxSequence.incrementAndGet()
        statisticsChartFxJob?.cancel()
        _statisticsChartFx.value = null
    }

    /**
     * v0.8 统计页的「统一币种（历史汇率）」：**用户点击后才请求**，范围与统计页筛选逐条一致。
     *
     * - 使用与统计页相同的 SQL 筛选（平台/分类/商户/方向/起止日期）与口径/排除开关；
     * - 逐条复用 [TransactionSummaryCalculator] 判定是否计入，金额按交易日折算；
     * - 结果只用于显示折算合计，原币种统计始终保留（不覆盖、不联网上传账本）。
     */
    fun convertStatisticsCurrency(target: String = "CNY", forceRefresh: Boolean = false) {
        convertStatisticsGroup(target, forceRefresh, chart = false)
    }

    /** 柱状图/分组图表的独立折算：结果只写 [statisticsChartFx]，不影响合计卡片。 */
    fun convertStatisticsChartCurrency(target: String = "CNY", forceRefresh: Boolean = false) {
        convertStatisticsGroup(target, forceRefresh, chart = true)
    }

    private fun convertStatisticsGroup(target: String, forceRefresh: Boolean, chart: Boolean) {
        val sequenceCounter = if (chart) statisticsChartFxSequence else statisticsFxSequence
        val stateFlow = if (chart) _statisticsChartFx else _statisticsFx
        if (chart) statisticsChartFxJob?.cancel() else statisticsFxJob?.cancel()
        sequenceCounter.incrementAndGet()
        val sequence = sequenceCounter.get()
        val demo = demoMode.value
        val filters = _statisticsFilters.value
        val options = _viewOptions.value
        val dateRange = filters.resolvedRange(LocalDate.now())
        val dao = daoFor(demo)
        stateFlow.value = FxPanelState(demoMode = demo, targetCurrency = target)
        val job = viewModelScope.launch {
            try {
                var refreshRequested = forceRefresh
                combine(
                    dao.reconciledSummaryRowsFlow(
                        filters.providerId, filters.categoryId, null, "",
                        filters.merchant.trim().ifBlank { null },
                        filters.direction, dateRange?.from, dateRange?.to,
                        options.selfTransferOnly, options.excludeSelfTransfers, options.refund.sqlMode,
                        VALIDITY_MODE_ALL,
                    ),
                    dao.refundLinkRowsFlow(),
                    dao.observeAllSplitsFlow(),
                ) { rows, refunds, splits -> StatisticsFxInput(rows, refunds, splits) }
                    .distinctUntilChanged()
                    .collectLatest { input ->
                        if (sequenceCounter.get() == sequence) {
                            stateFlow.value = FxPanelState(demo, target)
                        }
                        val prepared = withContext(Dispatchers.Default) {
                            val byParent = input.refunds.groupBy { it.primaryEventId }
                            val bySecondary = input.refunds.groupBy { it.secondaryEventId }
                            input.rows.mapIndexedNotNull { index, row ->
                                if (index % 128 == 0) coroutineContext.ensureActive()
                                val relevant = (byParent[row.eventId].orEmpty() + bySecondary[row.eventId].orEmpty()).distinct()
                                val one = TransactionSummaryCalculator.calculate(
                                    listOf(row),
                                    options.excludeSelfTransfers,
                                    refunds = relevant,
                                    mode = filters.mode,
                                    selfTransferOnly = options.selfTransferOnly,
                                )
                                if (one.includedCount == 0) null else one.currencies.firstOrNull()?.let { totals ->
                                    StatisticsFxRow(
                                        row = row,
                                        contribution = FxContribution(
                                            row.eventId,
                                            EventTimeParser.parse(row.occurredAtText)?.date?.toString().orEmpty(),
                                            totals.currency,
                                            totals.incomeDecimal,
                                            totals.expenseDecimal,
                                        ),
                                    )
                                }
                            }
                        }
                        val result = forexRepository.convert(prepared.map { it.contribution }, target, refreshRequested) { progress ->
                            if (sequenceCounter.get() == sequence) {
                                stateFlow.value = stateFlow.value?.copy(progress = progress)
                            }
                        }
                        refreshRequested = false
                        if (sequenceCounter.get() == sequence) {
                            stateFlow.value = FxPanelState(
                                demo,
                                target,
                                loading = false,
                                result = addStatisticsGroupAmounts(
                                    result,
                                    prepared,
                                    input.splits,
                                    MerchantAliasStore.toMap(_merchantAliases.value),
                                ),
                            )
                        }
                    }
            } catch (cancelled: CancellationException) { throw cancelled }
            catch (error: Exception) {
                if (sequenceCounter.get() == sequence) {
                    stateFlow.value = FxPanelState(
                        demo, target, loading = false,
                        error = "折算未完成：${error.message ?: "请重试"}；仍保留各原币种统计",
                    )
                }
            }
        }
        if (chart) statisticsChartFxJob = job else statisticsFxJob = job
    }

    /**
     * 历史汇率结果除了总计，还要按统计页的三个分组维度重新聚合；否则换算只会显示在
     * 弹窗/汇总卡，柱状图仍然读取原币种的第一行。每个分组都只累加已成功折算的交易。
     */
    private fun addStatisticsGroupAmounts(
        result: FxConversionResult,
        rows: List<StatisticsFxRow>,
        splits: List<EventAmountSplitEntity>,
        merchantAliases: Map<String, String>,
    ): FxConversionResult {
        val splitsByEvent = splits.groupBy { it.eventId }
        val categories = LinkedHashMap<String, BigDecimalArray>()
        val merchants = LinkedHashMap<String, BigDecimalArray>()
        val channels = LinkedHashMap<String, BigDecimalArray>()

        fun add(map: MutableMap<String, BigDecimalArray>, key: String, income: BigDecimal, expense: BigDecimal) {
            if (income.signum() == 0 && expense.signum() == 0) return
            val slot = map.getOrPut(key) { BigDecimalArray() }
            slot.income = slot.income.add(income)
            slot.expense = slot.expense.add(expense)
        }

        rows.forEach { prepared ->
            val eventId = prepared.row.eventId
            val income = BigDecimal(result.convertedIncomeByEvent[eventId] ?: "0")
            val expense = BigDecimal(result.convertedExpenseByEvent[eventId] ?: "0")
            if (income.signum() == 0 && expense.signum() == 0) return@forEach
            val total = AmountSplitRules.parse(prepared.row.amountDecimal)?.abs()
            val validParts = total?.let { splitsByEvent[eventId]?.let { parts -> AmountSplitRules.validParts(prepared.row.amountDecimal, parts) } }
            if (validParts != null && total.signum() > 0) {
                validParts.forEach { part ->
                    val ratio = part.amount.divide(total, java.math.MathContext.DECIMAL128)
                    add(categories, part.categoryId.trim(), income.multiply(ratio), expense.multiply(ratio))
                }
            } else {
                add(categories, prepared.row.effectiveCategory.trim().ifBlank { "UNCATEGORIZED" }, income, expense)
            }
            val rawMerchant = prepared.row.merchant.trim()
            val merchant = merchantAliases[rawMerchant.lowercase()] ?: rawMerchant
            add(merchants, merchant.ifBlank { "（未提供商户）" }, income, expense)
            val providerLabel = ProviderKey.entries.firstOrNull { it.name == prepared.row.providerId }?.label ?: prepared.row.providerId
            val paymentLabel = prepared.row.paymentMethod.trim().ifBlank { "未标注支付方式" }
            add(channels, "$providerLabel · $paymentLabel", income, expense)
        }

        fun convert(map: Map<String, BigDecimalArray>): Map<String, FxGroupAmount> = map.mapValues { (_, amount) ->
            FxGroupAmount(result.targetCurrency, fxMoney(amount.income), fxMoney(amount.expense))
        }
        return result.copy(
            convertedCategoryAmounts = convert(categories),
            convertedMerchantAmounts = convert(merchants),
            convertedChannelAmounts = convert(channels),
        )
    }

    private class BigDecimalArray(
        var income: BigDecimal = BigDecimal.ZERO,
        var expense: BigDecimal = BigDecimal.ZERO,
    )

    private fun fxMoney(value: BigDecimal): String = value.setScale(2, RoundingMode.HALF_UP).toPlainString()

    fun refreshRefundSuggestions(message: String? = null) {
        if (_refundReview.value.busyKey != null || _refundReview.value.autoMatching) return
        refundReviewJob?.cancel()
        val mode = demoMode.value
        _refundReview.value = RefundReviewFeed(demoMode = mode, loading = true, message = message)
        refundReviewJob = viewModelScope.launch {
            try {
                val review = reconciliationFor(mode).refundReview()
                val invalidCount = transactionsFor(mode).countInvalidTransactions()
                if (demoMode.value == mode) {
                    _refundReview.value = RefundReviewFeed(
                        demoMode = mode,
                        suggestions = review.suggestions,
                        loading = false,
                        message = message,
                        matches = review.matches,
                        unmatched = review.unmatched,
                        invalidCount = invalidCount,
                    )
                }
            } catch (cancelled: CancellationException) { throw cancelled }
            catch (error: Exception) {
                if (demoMode.value == mode) {
                    _refundReview.value = RefundReviewFeed(
                        demoMode = mode,
                        loading = false,
                        error = error.message ?: "退款候选加载失败，请重试",
                    )
                }
            }
        }
    }

    /**
     * v0.13.6：账本概况（只读）。
     *
     * 「996 搜不到」有两种完全不同的原因：数据没导进来、或导进来了没配上。
     * 这个方法给出总笔数与逐月笔数，先把前者排除掉。
     */
    fun refreshLedgerOverview() {
        val mode = demoMode.value
        viewModelScope.launch {
            runCatching { reconciliationFor(mode).ledgerOverview() }
                .onSuccess { if (demoMode.value == mode) _ledgerOverview.value = it }
                .onFailure { if (demoMode.value == mode) _ledgerOverview.value = null }
        }
    }

    /** Loads v2 table counts for the Settings/workbench diagnostics card. */
    fun refreshLedgerDiagnostics() {
        viewModelScope.launch {
            runCatching { ledgerDiagnosticsRepository.snapshot() }
                .onSuccess { _ledgerDiagnostics.value = it }
                .onFailure { _ledgerDiagnostics.value = null }
        }
    }

    /**
     * v0.13.6：单笔退款/消费诊断。
     *
     * 用户指着一笔具体的 996 退款问「它为什么没匹配上」，只给总数没用 ——
     * 这里接受金额 / 商户 / 订单号片段，返回命中行的完整字段与一句话结论。
     */
    fun diagnoseRefundRows(query: String) {
        if (query.isBlank()) {
            _refundDiagnosis.value = emptyList()
            return
        }
        val mode = demoMode.value
        viewModelScope.launch {
            runCatching { reconciliationFor(mode).diagnoseRows(query) }
                .onSuccess { if (demoMode.value == mode) _refundDiagnosis.value = it }
                .onFailure { _refundDiagnosis.value = emptyList() }
        }
    }

    /**
     * v0.13.5：退款数据只读自检。
     *
     * 用户反馈「重新导入后仍然显示 1986 条已有、没有新订单」，怀疑历史数据被旧版本写坏。
     * 重导不会更新已存在的行（重复行直接跳过），所以这里给一个**不写库**的诊断：
     * 能对上原消费却没关联的说明只要点一次自动匹配；方向未知的才说明数据形态有问题。
     */
    fun auditRefundData() {
        val feed = _refundReview.value
        val mode = demoMode.value
        if (feed.auditing) return
        _refundReview.value = feed.copy(auditing = true, audit = null, auditError = null)
        viewModelScope.launch {
            try {
                val audit = reconciliationFor(mode).auditRefundData()
                if (demoMode.value == mode) {
                    _refundReview.value = _refundReview.value.copy(auditing = false, audit = audit, auditError = null)
                }
            } catch (cancelled: CancellationException) { throw cancelled }
            catch (error: Exception) {
                if (demoMode.value == mode) {
                    _refundReview.value = _refundReview.value.copy(
                        auditing = false,
                        auditError = error.message ?: "自检失败，请重试",
                    )
                }
            }
        }
    }

    /**
     * v0.13.4：一键识别无效交易。
     *
     * 放在「退款匹配」页是刻意的：只有**状态未成交且确实没有匹配到退款**的记录才算没花钱，
     * 所以必须让用户先跑完退款匹配（或至少确认当前没有可配对的退款），再做这一步。
     *
     * 用户显式标为 `VALID` 的记录永远跳过 —— 规则不能推翻用户的判断。
     */
    fun detectInvalidTransactions() {
        val feed = _refundReview.value
        val mode = demoMode.value
        if (feed.loading || feed.autoMatching || feed.busyKey != null || feed.detectingInvalid) return
        if (feed.demoMode != mode) return
        _refundReview.value = feed.copy(detectingInvalid = true, error = null, message = null)
        viewModelScope.launch {
            try {
                val result = withContext(Dispatchers.IO) {
                    transactionsFor(mode).autoDetectInvalidTransactions()
                }
                if (demoMode.value == mode) {
                    _refundReview.value = _refundReview.value.copy(
                        detectingInvalid = false,
                        message = result.summary(),
                        invalidCount = transactionsFor(mode).countInvalidTransactions(),
                    )
                    recordMaintenance("无效交易", result.summary())
                    // 列表/汇总/统计都吃 _viewOptions，不需要额外失效：只要数据变了，
                    // Room 的 Flow 会自动重算（无效交易对「全部」模式也改变汇总口径）。
                }
            } catch (cancelled: CancellationException) { throw cancelled }
            catch (error: Exception) {
                if (demoMode.value == mode) {
                    _refundReview.value = _refundReview.value.copy(
                        detectingInvalid = false,
                        error = error.message ?: "识别无效交易失败，请重试",
                    )
                }
            }
        }
    }

    /**
     * 退款整理页的批量自动匹配。
     *
     * v0.13.12：一个动作同时完成「退款匹配」和「无效订单清理」。
     * 顺序是有意的、不能反：先匹配退款，再判定无效 —— 因为「交易关闭」有两种，
     * 只有**确实没匹配到退款**的那种才算没花钱。反过来先清理，会把「已全额退款」
     * 的原单也标成无效，导致净额口径重复扣减。
     *
     * 候选不唯一/金额不同/额度冲突保留待核对，没有候选的退款单独显示。
     * 写入走与手动确认相同的完整校验。
     */
    fun autoMatchRefunds(rule: RefundAutoMatchRule = _refundRule.value) {
        val feed = _refundReview.value
        val mode = demoMode.value
        if (feed.loading || feed.autoMatching || feed.busyKey != null || feed.demoMode != mode) return
        _refundReview.value = feed.copy(autoMatching = true, error = null, message = null)
        viewModelScope.launch {
            try {
                val result = withContext(Dispatchers.IO) {
                    reconciliationFor(mode).autoMatchRefunds(rule)
                }
                // 退款确认完之后再清理：此时「已匹配到退款」的关闭单已经被排除在候选之外。
                val invalid = withContext(Dispatchers.IO) {
                    val detected = transactionsFor(mode).autoDetectInvalidTransactions()
                    detected to transactionsFor(mode).countInvalidTransactions()
                }
                if (demoMode.value == mode) {
                    val message = buildString {
                        append("已自动匹配 ${result.matchedPairs} 组退款")
                        if (result.ambiguousRefunds > 0) append("；${result.ambiguousRefunds} 笔候选不唯一/金额不同/额度冲突，保留待核对")
                        if (result.unmatchedRefunds > 0) append("；${result.unmatchedRefunds} 笔没有可匹配付款")
                        if (result.skippedConflicts > 0) append("；${result.skippedConflicts} 笔与已有关系冲突")
                        if (invalid.first.markedCount > 0) {
                            append("。同时把 ${invalid.first.markedCount} 笔未成交且没有匹配到退款的记录标为无效交易")
                            if (invalid.first.skippedValidCount > 0) append("（另有 ${invalid.first.skippedValidCount} 笔你标过有效，已跳过）")
                        } else {
                            append("。没有新的无效交易需要清理")
                        }
                    }
                    _refundReview.value = _refundReview.value.copy(
                        autoMatching = false,
                        invalidCount = invalid.second,
                    )
                    refreshRefundSuggestions(message)
                    refreshSameTransactions()
                    recordMaintenance("退款匹配 + 无效清理", message)
                }
            } catch (cancelled: CancellationException) { throw cancelled }
            catch (error: Exception) {
                if (demoMode.value == mode) {
                    _refundReview.value = _refundReview.value.copy(
                        autoMatching = false,
                        error = error.message ?: "退款自动匹配失败，请重试",
                    )
                }
            }
        }
    }

    /**
     * v0.13.13：重建退款关联 —— 先清掉已有退款关联，再按当前规则重配，然后清理无效订单。
     *
     * 与 [autoMatchRefunds] 的区别：那个只处理「还没关联」的退款；如果旧版本把某笔退款
     * 配到了错误的原消费，它永远不会再被处理（用户看到的就是「点了还是没匹配到」）。
     */
    fun rebuildRefundLinks(rule: RefundAutoMatchRule = _refundRule.value) {
        val feed = _refundReview.value
        val mode = demoMode.value
        if (feed.loading || feed.autoMatching || feed.busyKey != null || feed.demoMode != mode) return
        _refundReview.value = feed.copy(autoMatching = true, error = null, message = null)
        viewModelScope.launch {
            try {
                val result = withContext(Dispatchers.IO) {
                    reconciliationFor(mode).rebuildRefundLinks(rule)
                }
                val invalid = withContext(Dispatchers.IO) {
                    val detected = transactionsFor(mode).autoDetectInvalidTransactions()
                    detected to transactionsFor(mode).countInvalidTransactions()
                }
                if (demoMode.value == mode) {
                    val message = buildString {
                        append("已清掉 ${result.removedLinks} 条旧退款关联，重新匹配上 ${result.matched.matchedPairs} 组")
                        if (result.matched.ambiguousRefunds > 0) append("；${result.matched.ambiguousRefunds} 笔候选不唯一/金额不同/额度冲突，保留待核对")
                        if (result.matched.unmatchedRefunds > 0) append("；${result.matched.unmatchedRefunds} 笔没有可匹配付款")
                        if (invalid.first.markedCount > 0) {
                            append("。同时把 ${invalid.first.markedCount} 笔未成交且没有匹配到退款的记录标为无效交易")
                        }
                    }
                    _refundReview.value = _refundReview.value.copy(
                        autoMatching = false,
                        invalidCount = invalid.second,
                    )
                    refreshRefundSuggestions(message)
                    refreshSameTransactions()
                    recordMaintenance("重建退款关联", message)
                }
            } catch (cancelled: CancellationException) { throw cancelled }
            catch (error: Exception) {
                if (demoMode.value == mode) {
                    _refundReview.value = _refundReview.value.copy(
                        autoMatching = false,
                        error = error.message ?: "重建退款关联失败，请重试",
                    )
                }
            }
        }
    }

    /** 一键确认退款整理页中已经有明确候选的待核对项；每项独立校验，失败不影响其他项。 */
    fun confirmAllRefundSuggestions() {
        val feed = _refundReview.value
        val mode = demoMode.value
        if (feed.loading || feed.autoMatching || feed.busyKey != null || feed.demoMode != mode || feed.suggestions.isEmpty()) return
        _refundReview.value = feed.copy(autoMatching = true, error = null, message = null)
        viewModelScope.launch {
            var confirmed = 0
            var skipped = 0
            val safe = feed.suggestions.groupBy { it.refund.eventId }
                .filterValues { it.size == 1 }
                .values
                .flatten()
            skipped += feed.suggestions.size - safe.size
            safe.forEach { suggestion ->
                try {
                    reconciliationFor(mode).confirm(LinkKind.REFUND, suggestion.payment.eventId, suggestion.refund.eventId)
                    confirmed++
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: Exception) {
                    skipped++
                }
            }
            if (demoMode.value == mode) {
                _refundReview.value = _refundReview.value.copy(autoMatching = false)
                refreshRefundSuggestions("一键确认退款完成：成功 $confirmed 组，跳过 $skipped 组；真正不唯一的候选仍待核对")
                refreshSameTransactions()
            }
        }
    }

    /**
     * 整理页「跨来源同笔」：读取已匹配对与候选不唯一的待核对组。只读，不写库。
     */
    fun refreshSameTransactions(message: String? = null) {
        if (_sameTransactions.value.busy) return
        sameTransactionJob?.cancel()
        val mode = demoMode.value
        _sameTransactions.value = SameTransactionFeed(demoMode = mode, loading = true, message = message)
        sameTransactionJob = viewModelScope.launch {
            try {
                val review = reconciliationFor(mode).sameTransactionReview(rule = _sameTransactionRule.value)
                if (demoMode.value == mode) {
                    _sameTransactions.value = SameTransactionFeed(
                        demoMode = mode,
                        loading = false,
                        pairs = review.pairs,
                        pending = review.pending,
                        ambiguous = review.ambiguous,
                        unmatchedWallets = review.unmatchedWallets,
                        unmatchedWalletCount = review.unmatchedWalletCount,
                        message = message,
                    )
                }
            } catch (cancelled: CancellationException) { throw cancelled }
            catch (error: Exception) {
                if (demoMode.value == mode) {
                    _sameTransactions.value = SameTransactionFeed(
                        demoMode = mode,
                        loading = false,
                        error = error.message ?: "跨来源记录加载失败，请重试",
                    )
                }
            }
        }
    }

    /**
     * 整理页的显式「自动匹配」：只写入双向唯一、支付语义可核对的配对；
     * 候选不唯一的记录保持未匹配，等待用户手动核对。
     */
    /**
     * v0.13.30：重建跨来源关联（清空 SAME_TRANSACTION 后重配）。
     *
     * 与「重建退款关联」对称：只删跨来源关联，不动交易/退款关联/分类/拆分。
     */
    fun rebuildSameTransactionLinks(rule: SameTransactionAutoMatchRule = _sameTransactionRule.value) {
        val feed = _sameTransactions.value
        val mode = demoMode.value
        if (feed.loading || feed.busy || feed.demoMode != mode) return
        _sameTransactions.value = feed.copy(busy = true, error = null, message = null)
        viewModelScope.launch {
            try {
                val result = withContext(Dispatchers.IO) {
                    reconciliationFor(mode).rebuildSameTransactionLinks(rule = rule)
                }
                if (demoMode.value == mode) {
                    val message = buildString {
                        append("已清掉 ${result.removedLinks} 条旧跨来源关联，重新匹配 ${result.matched.matchedPairs} 组")
                        if (result.matched.ambiguousWallets > 0) {
                            append("；${result.matched.ambiguousWallets} 组候选不唯一，保留未匹配")
                        }
                        if (result.matched.unmatchedWallets > 0) {
                            append("；${result.matched.unmatchedWallets} 笔没有可核对的招行候选")
                        }
                    }
                    _sameTransactions.value = _sameTransactions.value.copy(busy = false)
                    refreshSameTransactions(message)
                    refreshRefundSuggestions()
                    recordMaintenance("重建跨来源关联", message)
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                if (demoMode.value == mode) {
                    _sameTransactions.value = _sameTransactions.value.copy(
                        busy = false,
                        error = error.message ?: "重建跨来源关联失败，请重试",
                    )
                }
            }
        }
    }

    fun autoMatchSameTransactions(rule: SameTransactionAutoMatchRule = _sameTransactionRule.value) {
        val feed = _sameTransactions.value
        val mode = demoMode.value
        if (feed.loading || feed.busy || feed.demoMode != mode) return
        _sameTransactions.value = feed.copy(busy = true, error = null, message = null)
        viewModelScope.launch {
            try {
                val result = withContext(Dispatchers.IO) {
                    reconciliationFor(mode).autoMatchSameTransactions(rule = rule)
                }
                if (demoMode.value == mode) {
                    val message = buildString {
                        append("已按「${rule.label}」自动匹配 ${result.matchedPairs} 组跨来源同笔")
                        if (result.ambiguousWallets > 0) append("；${result.ambiguousWallets} 组候选不唯一，保留未匹配")
                        if (result.unmatchedWallets > 0) append("；${result.unmatchedWallets} 笔没有可核对的招行候选")
                        if (result.skippedConflicts > 0) append("；${result.skippedConflicts} 组与已有关系冲突")
                    }
                    _sameTransactions.value = _sameTransactions.value.copy(busy = false)
                    refreshSameTransactions(message)
                    refreshRefundSuggestions()
                }
            } catch (cancelled: CancellationException) { throw cancelled }
            catch (error: Exception) {
                if (demoMode.value == mode) {
                    _sameTransactions.value = _sameTransactions.value.copy(
                        busy = false,
                        error = error.message ?: "自动匹配失败，请重试",
                    )
                }
            }
        }
    }

    /** 一键确认跨来源页中候选唯一的待匹配项；候选不唯一不会被选中。 */
    fun confirmAllSamePending() {
        val feed = _sameTransactions.value
        val mode = demoMode.value
        if (feed.loading || feed.busy || feed.demoMode != mode || feed.pending.isEmpty()) return
        _sameTransactions.value = feed.copy(busy = true, error = null, message = null)
        viewModelScope.launch {
            var confirmed = 0
            var skipped = 0
            val groupedByBank = feed.pending.groupBy { it.bank.eventId }
            groupedByBank.forEach { (bankId, group) ->
                try {
                    if (group.size == 1) {
                        val pending = group.single()
                        reconciliationFor(mode).confirm(
                            LinkKind.SAME_TRANSACTION,
                            pending.wallet.eventId,
                            pending.bank.eventId,
                        )
                        confirmed++
                    } else {
                        reconciliationFor(mode).confirmSameTransactionGroup(
                            walletEventIds = group.map { it.wallet.eventId },
                            bankEventId = bankId,
                        )
                        confirmed += group.size
                    }
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: Exception) {
                    skipped += group.size
                }
            }
            if (demoMode.value == mode) {
                _sameTransactions.value = _sameTransactions.value.copy(busy = false)
                refreshSameTransactions("一键确认跨来源同笔完成：成功 $confirmed 组，跳过 $skipped 组；真正不唯一的候选仍待核对")
                refreshRefundSuggestions()
            }
        }
    }

    /** 取消整理页里的跨来源关联；只删关联行，原始记录与金额不变。 */
    fun unlinkSameTransaction(linkId: String) {
        val feed = _sameTransactions.value
        val mode = demoMode.value
        if (linkId.isBlank() || feed.loading || feed.busy || feed.demoMode != mode) return
        _sameTransactions.value = feed.copy(busy = true, error = null, message = null)
        viewModelScope.launch {
            try {
                reconciliationFor(mode).unlink(linkId)
                if (demoMode.value == mode) {
                    _sameTransactions.value = _sameTransactions.value.copy(busy = false)
                    refreshSameTransactions("已取消关联，恢复两条原始记录与原始统计")
                    refreshRefundSuggestions()
                    if (_reconciliation.value != null) reloadReconciliation()
                }
            } catch (cancelled: CancellationException) { throw cancelled }
            catch (error: Exception) {
                if (demoMode.value == mode) {
                    _sameTransactions.value = _sameTransactions.value.copy(
                        busy = false,
                        error = error.message ?: "取消关联失败，请重试",
                    )
                }
            }
        }
    }

    fun confirmRefundSuggestion(suggestion: RefundSuggestion) {
        val feed = _refundReview.value
        val mode = demoMode.value
        if (feed.loading || feed.autoMatching || feed.busyKey != null || feed.demoMode != mode || suggestion !in feed.suggestions) return
        val key = "${suggestion.payment.eventId}/${suggestion.refund.eventId}"
        _refundReview.value = feed.copy(busyKey = key, error = null, message = null)
        viewModelScope.launch {
            try {
                reconciliationFor(mode).confirm(LinkKind.REFUND, suggestion.payment.eventId, suggestion.refund.eventId)
                if (demoMode.value == mode) {
                    _refundReview.value = _refundReview.value.copy(busyKey = null)
                    refreshRefundSuggestions("已确认这组退款，消费收支已重新计算")
                }
            } catch (cancelled: CancellationException) { throw cancelled }
            catch (error: Exception) {
                if (demoMode.value == mode) _refundReview.value = _refundReview.value.copy(busyKey = null, error = error.message ?: "关联未保存，请重试")
            }
        }
    }

    fun openReconciliation(
        event: EventWithProvenance,
        kind: LinkKind = LinkKind.REFUND,
    ) {
        _reconciliation.value = ReconciliationUiState(demoMode.value, event, kind = kind)
        reloadReconciliation()
    }

    fun closeReconciliation() {
        if (_reconciliation.value?.busy == true) return
        reconciliationJob?.cancel()
        _reconciliation.value = null
    }

    fun setReconciliationKind(kind: LinkKind) {
        val current = _reconciliation.value ?: return
        if (current.busy) return
        _reconciliation.value = current.copy(kind = kind, search = "", message = null)
        reloadReconciliation()
    }

    fun searchReconciliation(search: String) {
        val current = _reconciliation.value ?: return
        if (current.busy) return
        _reconciliation.value = current.copy(search = search, message = null)
        reloadReconciliation()
    }

    fun sortReconciliation(sort: ReconciliationCandidateSort) {
        _reconciliation.value = _reconciliation.value?.copy(sort = sort)
    }

    private fun reloadReconciliation() {
        reconciliationJob?.cancel()
        val request = _reconciliation.value ?: return
        _reconciliation.value = request.copy(loading = true, error = null)
        reconciliationJob = viewModelScope.launch {
            try {
                reconciliationFor(request.demoMode).observeLinks(request.anchor.eventId).collect { links ->
                    val candidates = reconciliationFor(request.demoMode).candidates(request.anchor.eventId, request.kind, request.search.trim())
                    if (demoMode.value == request.demoMode) {
                        _reconciliation.value?.let { current ->
                            _reconciliation.value = current.copy(links = links, candidates = candidates, loading = false, error = null)
                        }
                    }
                }
            } catch (cancelled: CancellationException) { throw cancelled }
            catch (error: Exception) {
                _reconciliation.value = _reconciliation.value?.copy(loading = false, error = error.message ?: "候选加载失败，请重试")
            }
        }
    }

    fun confirmReconciliation(candidate: EventWithProvenance) {
        val request = _reconciliation.value ?: return
        if (request.busy || request.loading) return
        val anchor = request.anchor
        val (primary, secondary) = when (request.kind) {
            LinkKind.REFUND -> if (anchor.direction == "OUT") anchor to candidate else candidate to anchor
            LinkKind.SAME_TRANSACTION -> if (anchor.providerId == ProviderKey.CMB.name) candidate to anchor else anchor to candidate
        }
        mutateReconciliation(request, "已确认关联，统计已更新") {
            reconciliationFor(request.demoMode).confirm(request.kind, primary.eventId, secondary.eventId)
        }
    }

    /**
     * v0.13.16：1 对多确认 —— 一次把几笔退款都抵扣到这同一笔付款。
     *
     * 与 [confirmReconciliation] 同一个事务入口，差别只是 secondary 有多条；
     * 失败时整组都不写入（部分写入会让净支出变成错的中间态）。
     */
    fun confirmReconciliationGroup(candidate: LinkCandidate) {
        val request = _reconciliation.value ?: return
        if (request.busy || request.loading) return
        val parts = candidate.groupParts
        if (request.kind != LinkKind.REFUND || parts.size < 2) {
            confirmReconciliation(candidate.event)
            return
        }
        val anchor = request.anchor
        if (anchor.direction != "OUT") {
            // 从退款一侧点进来时不做批量：语义上「这笔退款抵哪种原消费」是单选的。
            confirmReconciliation(candidate.event)
            return
        }
        mutateReconciliation(request, "已确认 ${parts.size} 笔退款抵扣，统计已更新") {
            reconciliationFor(request.demoMode).confirmRefundGroup(anchor.eventId, parts.map { it.eventId })
        }
    }

    fun unlinkReconciliation(linkId: String) {
        val request = _reconciliation.value ?: return
        if (request.busy || request.links.none { it.link.linkId == linkId }) return
        mutateReconciliation(request, "已取消关联，恢复原记录统计") { reconciliationFor(request.demoMode).unlink(linkId) }
    }

    private fun mutateReconciliation(request: ReconciliationUiState, message: String, mutation: suspend () -> Unit) {
        _reconciliation.value = request.copy(busy = true, error = null, message = null)
        viewModelScope.launch {
            try {
                mutation()
                if (demoMode.value == request.demoMode) {
                    _reconciliation.value = _reconciliation.value?.copy(busy = false, message = message)
                    reloadReconciliation()
                    if (_state.value.tab == FinanceTab.ORGANIZE) {
                        refreshRefundSuggestions()
                        refreshSameTransactions()
                    }
                }
            } catch (cancelled: CancellationException) { throw cancelled }
            catch (error: Exception) {
                if (demoMode.value == request.demoMode) _reconciliation.value = _reconciliation.value?.copy(busy = false, error = error.message ?: "未能保存关联")
            }
        }
    }

    /**
     * 兼容入口（旧界面/测试）：勾选 = 隐藏本人互转，取消 = 显示全部。
     *
     * 审计 P0-01：布尔无法表达三态，因此这里**不留破坏性写入** ——
     * 取消勾选只在当前确实处于「隐藏本人互转」时才回到「显示全部」，
     * 若用户选的是「只显示本人互转」，保持原值（否则第三个状态会被抹掉）。
     */
    fun setExcludeSelfTransfers(enabled: Boolean) {
        val current = _viewOptions.value
        val next = when {
            enabled -> current.withSelfTransfer(SelfTransferVisibility.HIDE)
            current.selfTransfer == SelfTransferVisibility.HIDE -> current.withSelfTransfer(SelfTransferVisibility.ALL)
            else -> current
        }
        if (next != current) applyViewOptions(next)
    }

    /** 兼容入口（旧界面/测试）：勾选 = 按净额折叠退款，取消 = 显示原始退款行。 */
    fun setExcludeReconciledRefunds(enabled: Boolean) {
        val current = _viewOptions.value
        val next = when {
            enabled -> current.withRefund(RefundVisibility.NET_FOLD)
            current.refund == RefundVisibility.NET_FOLD -> current.withRefund(RefundVisibility.RAW_ALL)
            else -> current
        }
        if (next != current) applyViewOptions(next)
    }

    fun setSelfTransfer(eventId: String, decision: SelfTransferDecision?) {
        if (_state.value.transferSavingId != null) return
        val mode = demoMode.value
        _state.value = _state.value.copy(transferSavingId = eventId)
        viewModelScope.launch {
            try {
                transactionsFor(mode).setSelfTransfer(eventId, decision)
                if (demoMode.value == mode) _state.value = _state.value.copy(notice = when (decision) {
                    SelfTransferDecision.SELF -> "已标记本人账户互转"
                    SelfTransferDecision.NOT_SELF -> "已确认为非本人互转"
                    null -> "已恢复自动提示"
                })
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                if (demoMode.value == mode) _state.value = _state.value.copy(notice = "标记未保存：${error.message ?: "请重试"}")
            } finally {
                _state.value = _state.value.copy(transferSavingId = null)
            }
        }
    }

    fun setSelfTransferForMerchant(merchant: String, decision: SelfTransferDecision?) {
        val exactMerchant = merchant.trim()
        if (_state.value.transferSavingId != null || exactMerchant.isEmpty()) return
        val mode = demoMode.value
        _state.value = _state.value.copy(transferSavingId = "merchant:$exactMerchant")
        viewModelScope.launch {
            try {
                transactionsFor(mode).setSelfTransferForMerchant(exactMerchant, decision)
                if (demoMode.value == mode) _state.value = _state.value.copy(
                    notice = when (decision) {
                        SelfTransferDecision.SELF -> "已将本人互转标记应用到商户「$exactMerchant」的全部记录"
                        SelfTransferDecision.NOT_SELF -> "已将非本人互转标记应用到商户「$exactMerchant」的全部记录"
                        null -> "已恢复商户「$exactMerchant」全部记录的自动提示"
                    },
                )
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                if (demoMode.value == mode) _state.value = _state.value.copy(notice = "批量本人互转标记未保存：${error.message ?: "请重试"}")
            } finally {
                if (demoMode.value == mode) _state.value = _state.value.copy(transferSavingId = null)
            }
        }
    }

    fun setCategory(eventId: String, category: TransactionCategory?) {
        setCategoryId(eventId, category?.name)
    }

    /** 与内置枚举相同的保存路径，供用户自定义标签使用。 */
    fun setCategoryId(eventId: String, categoryId: String?) {
        if (_state.value.categorySavingId != null) return
        val mode = demoMode.value
        _state.value = _state.value.copy(categorySavingId = eventId)
        markEditLoading()
        viewModelScope.launch {
            try {
                transactionsFor(mode).setCategoryId(eventId, categoryId)
                // v0.16.2：单笔分类**不**写商户规则，也不回填同商户的其它记录。
                // 只有用户把「应用范围」选成「同商户全部交易」时才记住（见 setCategoryForMerchantId）——
                // 否则「只改这一笔」会悄悄改掉同商户旧记录和以后所有导入，用户根本看不出来。
                val message = if (categoryId == null) "已恢复账单 / 自动分类" else "已归类为${categoryLabelOf(categoryId, _customCategories.value)}"
                if (demoMode.value == mode) _state.value = _state.value.copy(notice = message)
                markEditSuccess(message)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                val message = "分类未保存：${error.message ?: "请重试"}"
                _state.value = _state.value.copy(notice = message)
                markEditError(message)
            } finally {
                _state.value = _state.value.copy(categorySavingId = null)
            }
        }
    }

    fun setCategoryForMerchant(merchant: String, category: TransactionCategory?) {
        setCategoryForMerchantId(merchant, category?.name)
    }

    /**
     * v0.16.2：把「商户 → 分类」写进记忆。**只由「同商户全部交易」这个范围调用。**
     *
     * 用户的原话是「勾选了应用到所有商户才会记住未来的转账自动分类，没勾选就不」：
     * 单笔修改（[setCategoryId]）绝不写规则；只有用户明确把「应用范围」选成同商户全部交易，
     * 才记住，以后导入的同商户记录才会自动落到这个分类。
     *
     * `categoryId` 为空表示**撤销**这条记忆 —— 否则用户把该商户恢复成自动分类后，
     * 下次导入又被旧规则改回去。
     *
     * @return 是否真的写入了记忆（总开关关闭时返回 false，界面据此说明「以后不会自动套用」）。
     */
    private fun rememberMerchantCategory(merchant: String, categoryId: String?): Boolean {
        if (!_merchantCategoryLearning.value) return false
        MerchantCategoryRules.remember(merchantCategoryPreferences, merchant, categoryId)
        _merchantCategoryRuleCount.value = MerchantCategoryRules.load(merchantCategoryPreferences).size
        return true
    }

    /** v0.13.29：导入完成后把已记住的商户规则补给新记录（只补没有手动分类的行）。 */
    private suspend fun applyLearnedMerchantCategories(mode: Boolean) {
        if (!_merchantCategoryLearning.value) return
        val rules = MerchantCategoryRules.load(merchantCategoryPreferences)
        if (rules.isEmpty()) return
        rules.forEach { (merchant, categoryId) ->
            runCatching { transactionsFor(mode).applyMerchantCategoryRule(merchant, categoryId) }
        }
    }

    fun setCategoryForMerchantId(merchant: String, categoryId: String?) {
        val exactMerchant = merchant.trim()
        if (_state.value.categorySavingId != null || exactMerchant.isEmpty()) return
        val mode = demoMode.value
        _state.value = _state.value.copy(categorySavingId = "merchant:$exactMerchant")
        markEditLoading()
        viewModelScope.launch {
            try {
                transactionsFor(mode).setCategoryForMerchantId(exactMerchant, categoryId)
                // v0.16.2：只有这个范围才写「商户 → 分类」记忆（用户勾选「同商户全部交易」= 应用到所有商户）。
                val remembered = rememberMerchantCategory(exactMerchant, categoryId)
                val base = if (categoryId == null) "已恢复商户「$exactMerchant」全部记录的自动分类" else "已将分类应用到商户「$exactMerchant」的全部记录"
                val message = when {
                    categoryId == null -> if (remembered) "$base · 已取消「$exactMerchant」的记住分类" else base
                    remembered -> "$base · 已记住「$exactMerchant」以后都用这个分类"
                    else -> "$base · 「按商户记住分类」已关闭，以后不会自动套用"
                }
                if (demoMode.value == mode) _state.value = _state.value.copy(notice = message)
                markEditSuccess(message)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                val message = "批量分类未保存：${error.message ?: "请重试"}"
                if (demoMode.value == mode) _state.value = _state.value.copy(notice = message)
                markEditError(message)
            } finally {
                if (demoMode.value == mode) _state.value = _state.value.copy(categorySavingId = null)
            }
        }
    }

    fun setCategoryForCategory(sourceCategory: TransactionCategory, category: TransactionCategory?) {
        setCategoryForCategoryId(sourceCategory.name, category?.name)
    }

    fun setCategoryForCategoryId(sourceCategoryId: String, categoryId: String?) {
        if (_state.value.categorySavingId != null) return
        val mode = demoMode.value
        _state.value = _state.value.copy(categorySavingId = "category:$sourceCategoryId")
        markEditLoading()
        viewModelScope.launch {
            try {
                transactionsFor(mode).setCategoryForCategoryId(sourceCategoryId, categoryId)
                val message = if (categoryId == null) "已恢复分类「${categoryLabelOf(sourceCategoryId, _customCategories.value)}」全部记录的自动分类" else "已将分类应用到「${categoryLabelOf(sourceCategoryId, _customCategories.value)}」全部记录"
                if (demoMode.value == mode) _state.value = _state.value.copy(notice = message)
                markEditSuccess(message)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                val message = "批量分类未保存：${error.message ?: "请重试"}"
                if (demoMode.value == mode) _state.value = _state.value.copy(notice = message)
                markEditError(message)
            } finally {
                if (demoMode.value == mode) _state.value = _state.value.copy(categorySavingId = null)
            }
        }
    }

    /** v0.6 观察某笔交易的已保存拆分项（随演示模式切换切换数据库）。 */
    fun observeEventSplits(eventId: String): Flow<List<EventAmountSplitEntity>> =
        demoMode.flatMapLatest { transactionsFor(it).observeSplits(eventId) }

    /** 审计 D-05：批量分类前查询影响面。 */
    suspend fun categoryBulkPreview(scope: String, merchant: String?, categoryId: String?): CategoryBulkPreview =
        transactionsFor(demoMode.value).previewCategoryBulk(scope, merchant, categoryId)

    /** 审计 D-07：批量标记本人互转前的影响面（笔数 / 已有手动标记数）。 */
    suspend fun selfTransferBulkPreview(merchant: String): CategoryBulkPreview =
        transactionsFor(demoMode.value).selfTransferBulkPreview(merchant)

    /** 编辑结果被 UI 消费后回到 idle，避免重复触发关闭/提示。 */
    fun clearTransactionEdit() {
        if (_transactionEdit.value !is EditResult.Loading) _transactionEdit.value = EditResult.Idle
    }

    /**
     * v0.13.4：用户手工切换一笔交易的「无效交易」标记。
     *
     * 与一键识别共用同一条写入路径（`TransactionRepository.setValidity`），
     * 结果经 [transactionEdit] 回给 UI（成功才关闭弹窗，失败保留原地 —— 审计 P0-07/D-12）。
     */
    fun setValidity(eventId: String, decision: InvalidTransactionDecision?) {
        if (_transactionEdit.value is EditResult.Loading) return
        val mode = demoMode.value
        markEditLoading()
        viewModelScope.launch {
            try {
                val repository = transactionsFor(mode)
                withContext(Dispatchers.IO) { repository.setValidity(eventId, decision) }
                markEditSuccess(
                    when (decision) {
                        InvalidTransactionDecision.INVALID -> "已标为无效交易，不再计入收支"
                        InvalidTransactionDecision.VALID -> "已确认为有效交易，照常计入收支"
                        null -> "已恢复为按账单状态计入"
                    },
                )
            } catch (cancelled: CancellationException) { throw cancelled }
            catch (error: Exception) {
                markEditError(error.message ?: "保存失败，请重试")
            }
        }
    }

    /**
     * v0.15：隐藏 / 恢复显示一笔交易（规格「列表可见性」第 1–4、9 条）。
     *
     * 只写 `event_display_flags`：不改原始数据、有效性、本人互转、分类、退款或跨来源关联，
     * 也不影响任何统计金额。结果通过 [transactionEdit] 回给 UI，成功后列表按当前
     * 「列表可见性」规则自动刷新；隐藏前的状态存进 [lastHiddenToggle] 供撤销。
     */
    fun setHidden(eventId: String, hidden: Boolean) {
        if (_transactionEdit.value is EditResult.Loading) return
        val mode = demoMode.value
        markEditLoading()
        viewModelScope.launch {
            try {
                val repository = transactionsFor(mode)
                val wasHidden = withContext(Dispatchers.IO) { repository.setHidden(eventId, hidden) }
                _lastHiddenToggle.value = HiddenToggle(eventId = eventId, hidden = hidden, demoMode = mode)
                markEditSuccess(if (hidden) "已隐藏这笔交易，账单列表不再显示（统计金额不变）" else "已恢复显示")
            } catch (cancelled: CancellationException) { throw cancelled }
            catch (error: Exception) {
                markEditError(error.message ?: "保存失败，请重试")
            }
        }
    }

    /** v0.15：撤销最近一次隐藏 / 恢复显示（规格第 9 条）。 */
    fun undoLastHiddenToggle() {
        val toggle = _lastHiddenToggle.value ?: return
        if (_transactionEdit.value is EditResult.Loading) return
        markEditLoading()
        viewModelScope.launch {
            try {
                val repository = transactionsFor(toggle.demoMode)
                withContext(Dispatchers.IO) { repository.setHidden(toggle.eventId, !toggle.hidden) }
                _lastHiddenToggle.value = null
                markEditSuccess(if (toggle.hidden) "已撤销隐藏，这笔交易重新出现在列表里" else "已撤销恢复，这笔交易重新隐藏")
            } catch (cancelled: CancellationException) { throw cancelled }
            catch (error: Exception) {
                markEditError(error.message ?: "撤销失败，请重试")
            }
        }
    }

    /** v0.15：消费掉撤销提示（弹窗关闭后不再重复出现）。 */
    fun clearHiddenUndo() {
        _lastHiddenToggle.value = null
    }

    private fun markEditLoading() {
        _transactionEdit.value = EditResult.Loading
    }

    private fun markEditSuccess(message: String) {
        _transactionEdit.value = EditResult.Success(message, editSequence.incrementAndGet())
    }

    private fun markEditError(message: String) {
        _transactionEdit.value = EditResult.Error(message)
    }

    /**
     * v0.6 多分类金额拆分：原子保存拆分项。
     * [splits] 为空 = 恢复整笔单分类；否则按金额守恒校验后替换保存。
     */
    fun saveTransactionSplits(eventId: String, splits: List<EventAmountSplitEntity>) {
        if (_state.value.categorySavingId != null) return
        val mode = demoMode.value
        _state.value = _state.value.copy(categorySavingId = "splits:$eventId")
        markEditLoading()
        viewModelScope.launch {
            try {
                val saved = transactionsFor(mode).saveSplits(eventId, splits)
                val message = when {
                    splits.isEmpty() -> "已恢复整笔单分类"
                    saved -> "已保存分类拆分"
                    else -> "拆分未保存：金额合计必须等于原金额"
                }
                if (demoMode.value == mode) _state.value = _state.value.copy(notice = message)
                if (saved) markEditSuccess(message) else markEditError(message)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                val message = "拆分未保存：${error.message ?: "请重试"}"
                if (demoMode.value == mode) _state.value = _state.value.copy(notice = message)
                markEditError(message)
            } finally {
                if (demoMode.value == mode) _state.value = _state.value.copy(categorySavingId = null)
            }
        }
    }

    private fun enrichTransactions(mode: Boolean) {
        if (!enrichingModes.add(mode)) return
        if (demoMode.value == mode) _state.value = _state.value.copy(enrichmentBusy = true, enrichmentNotice = null)
        viewModelScope.launch {
            try {
                val (result, repairedDirections, repairedCreditCardDates) = withContext(Dispatchers.IO) {
                    val repairedDates = transactionsFor(mode).repairCmbCreditCardYears()
                    val enrichment = transactionsFor(mode).enrichStoredTransactions()
                    val directions = transactionsFor(mode).repairKnownDirections()
                    Triple(enrichment, directions, repairedDates)
                }
                if (demoMode.value == mode) {
                    val message = buildString {
                        val d = repairedCreditCardDates
                        if (d.repairedEvents > 0) {
                            append("已修复 ${d.repairedEvents} 笔招行信用卡交易的年份；原始账单和关联保持不变。")
                        }
                        if (d.repairedEvents == 0 && repairedDirections > 0) {
                            append("已按新版语义修复 $repairedDirections 笔旧记录的收支方向。")
                        }
                        if (d.repairedEvents == 0 && repairedDirections == 0 && result.unresolvedEvents > 0) {
                            append("${result.unresolvedEvents} 笔交易暂未补全说明，已有记录仍保留。")
                        }
                        if (d.repairedEvents == 0 && repairedDirections == 0 && result.unresolvedEvents == 0 && result.updatedEvents > 0) {
                            append("已从原账单补全 ${result.updatedEvents} 笔交易说明。")
                        }
                        if (d.hasDiagnostics) {
                            append("招行年份复查：${d.documentsUnreadable} 个账单不可读，${d.documentsParseFailed} 个解析失败，${d.documentsNotCreditCard} 个非信用卡账单，${d.eventsNoSourceRow} 笔无源行，${d.eventsUnmatched} 笔无法匹配，${d.eventsFieldMismatch} 笔语义不符。")
                        }
                    }.ifBlank { null }
                    _state.value = _state.value.copy(enrichmentNotice = message)
                    recordMaintenance("补全与修复", message ?: "本次检查完成：没有需要修复或补全的记录。")
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                if (demoMode.value == mode) {
                    _state.value = _state.value.copy(enrichmentNotice = "部分交易说明暂未补全，已有账单不受影响。")
                    recordMaintenance("补全与修复", "执行失败：部分交易说明暂未补全，已有账单不受影响。")
                }
            } finally {
                enrichingModes.remove(mode)
                if (demoMode.value == mode) _state.value = _state.value.copy(enrichmentBusy = false)
            }
        }
    }

    /** 审计 U-16：维护/诊断动作由用户在「数据维护与诊断」里主动触发，也能回看历史结果。 */
    fun runMaintenance() {
        recordMaintenance("手动检查", "已手动触发：重新补全交易说明、复查招行信用卡年份、修复收支方向。")
        enrichTransactions(demoMode.value)
    }

    // ------------------------------------- v0.14 历史账单重算（规格 §5）

    private val reanalysisRepository by lazy {
        HistoricalReanalysisRepository(application, mainDatabase)
    }

    /** 当前预览中的重算计划；null 表示还没扫描过。 */
    val reanalysisPlan: StateFlow<ReanalysisPlan?> = _reanalysisPlan.asStateFlow()
    val reanalysisBusy: StateFlow<Boolean> = _reanalysisBusy.asStateFlow()

    /** 用户逐项勾选的可应用项（默认一条都不勾：保护性结论必须显式确认）。 */
    val reanalysisSelection: StateFlow<Set<String>> = _reanalysisSelection.asStateFlow()

    val reanalysisResult: StateFlow<ReanalysisResult?> = _reanalysisResult.asStateFlow()

    /** 规格 §5.4-6：按当前勾选集合重算出来的预计金额（null = 还没算过）。 */
    val reanalysisSelectionSummary: StateFlow<ReanalysisSummary?> = _reanalysisSelectionSummary.asStateFlow()

    /**
     * 历史账单重算预览（规格 §5）：**只读**扫描，不写库、不改任何决定，
     * 把「哪里会变、变成什么、为什么」列出来交给用户逐项确认。
     */
    fun previewHistoricalReanalysis() {
        if (_reanalysisBusy.value) return
        _reanalysisBusy.value = true
        viewModelScope.launch {
            try {
                val plan = reanalysisRepository.preview(ReanalysisRequest(modules = ReanalysisModule.ALL))
                _reanalysisPlan.value = plan
                _reanalysisSelection.value = plan.safeAutomatic.map { it.changeId }.toSet()
                _reanalysisSelectionSummary.value = plan.summaryAfterPreview
                recordMaintenance(
                    "历史账单重算预览",
                    "扫描 ${plan.scannedEvents} 笔：可安全应用 ${plan.safeAutomatic.size} 项，" +
                        "需你确认 ${plan.needsReview.size} 项，无需修改 ${plan.noChange.size} 项。",
                )
            } catch (error: Exception) {
                recordMaintenance("历史账单重算预览", "预览失败：${error.message ?: "无法读取历史数据"}。已导入账单不受影响。")
            } finally {
                _reanalysisBusy.value = false
            }
        }
    }

    fun toggleReanalysisSelection(changeId: String) {
        val plan = _reanalysisPlan.value ?: return
        val change = plan.changes.firstOrNull { it.changeId == changeId } ?: return
        if (change.tier == ReanalysisTier.NO_CHANGE || change.tier == ReanalysisTier.BLOCKED) return
        val current = _reanalysisSelection.value
        _reanalysisSelection.value = if (changeId in current) current - changeId else current + changeId
        refreshReanalysisSelectionSummary()
    }

    /** 把「需你确认」的项一次全勾上（仍然在对话框里二次确认后才写库）。 */
    fun selectAllReviewableReanalysis() {
        val plan = _reanalysisPlan.value ?: return
        _reanalysisSelection.value = plan.applicable.map { it.changeId }.toSet()
        refreshReanalysisSelectionSummary()
    }

    fun clearReanalysisSelection() {
        _reanalysisSelection.value = emptySet()
        refreshReanalysisSelectionSummary()
    }

    /**
     * 规格 §5.4-6：勾选变化后按**当前勾选集合**重算预计金额。
     *
     * 界面上的「预计」必须跟着勾选走，不能一直显示「全部候选都生效」的假设结果。
     */
    private fun refreshReanalysisSelectionSummary() {
        val plan = _reanalysisPlan.value ?: return
        val selected = _reanalysisSelection.value
        viewModelScope.launch {
            runCatching { reanalysisRepository.previewSummary(plan.planId, selected) }
                .onSuccess { _reanalysisSelectionSummary.value = it }
        }
    }

    fun dismissReanalysisPlan() {
        _reanalysisPlan.value = null
        _reanalysisSelection.value = emptySet()
        _reanalysisSelectionSummary.value = null
    }

    /** 应用已勾选项：备份 → 单事务写入 → 永久运行记录（可撤销）。 */
    fun applyHistoricalReanalysis() {
        val plan = _reanalysisPlan.value ?: return
        if (_reanalysisBusy.value) return
        val selected = _reanalysisSelection.value
        if (selected.isEmpty()) return
        _reanalysisBusy.value = true
        viewModelScope.launch {
            try {
                // 规格 §5.2：走契约签名 apply(planId, approvedChangeIds) ——
                // 仓库只认自己预览出来并登记过的计划，界面无法伪造/裁剪清单。
                val result = reanalysisRepository.apply(plan.planId, selected)
                _reanalysisResult.value = result
                _reanalysisPlan.value = null
                _reanalysisSelection.value = emptySet()
                recordMaintenance("历史账单重算", result.message)
            } catch (error: ReanalysisException) {
                recordMaintenance("历史账单重算", "已中止：${error.message}")
            } catch (error: Exception) {
                recordMaintenance("历史账单重算", "已中止：${error.message ?: "无法写入修复结果"}。没有修改任何数据。")
            } finally {
                _reanalysisBusy.value = false
            }
        }
    }

    /**
     * 撤销最近一次历史重算（规格 §5.5-6 / §5.6「撤销本次操作（可用时）」）。
     *
     * 只撤销**这一次**操作写下的内容；如果某项在本次修复之后又被人工改过，
     * 仓库会整组拒绝回滚（`RESTORE_CONFLICT`），绝不盲目覆盖。
     */
    fun restoreHistoricalReanalysis() {
        val operationId = _reanalysisResult.value?.operationId ?: return
        // 已经撤销过一次：仓库会再返回 SameResult，但这里先省掉一次往返。
        if (_reanalysisResult.value?.message?.startsWith("已撤销") == true) return
        if (_reanalysisBusy.value) return
        _reanalysisBusy.value = true
        viewModelScope.launch {
            try {
                val restored = reanalysisRepository.restore(operationId)
                val previous = _reanalysisResult.value
                _reanalysisResult.value = previous?.copy(message = restored.message)
                recordMaintenance("撤销历史账单重算", restored.message)
            } catch (error: ReanalysisException) {
                recordMaintenance("撤销历史账单重算", "已停止：${error.message}")
            } catch (error: Exception) {
                recordMaintenance("撤销历史账单重算", "已停止：${error.message ?: "未知错误"}")
            } finally {
                _reanalysisBusy.value = false
            }
        }
    }

    // -------------------------------------
    fun recordReanalysisNotice(text: String) {
        recordMaintenance("历史账单重算", text)
    }

    /**
     * 规格 §4.2：导出「只读源记录溯源」诊断 JSON，写到 `cacheDir/diagnostics/source-provenance.json`。
     *
     * 为什么是导出而不是在界面里修：现在还证明不了「同一张 PDF 的同一行」，
     * 任何自动去重都可能删掉两笔真实扣款（规格 §4.3）。先让用户能把证据带走，
     * 再由人判断，比先写一条不可逆的合并规则安全。
     *
     * 安全边界：**只读**（不发任何写查询）、不联网、不读绝对路径；
     * 写入位置是应用私有缓存目录，用户可随时清理。
     */
    fun exportSourceProvenanceDiagnostics() {
        val month = _filters.value.month?.takeIf { it.isNotBlank() }
        viewModelScope.launch {
            try {
                val written = withContext(Dispatchers.IO) {
                    val dao = daoFor(demoMode.value)
                    // 有月份筛选就按筛选导出；没有就取最近 200 条 —— 不扫全库，导出体积可控。
                    val ids = if (month == null) {
                        dao.eventsPage(SOURCE_PROVENANCE_PAGE, 0).map { it.eventId }
                    } else {
                        dao.transactionsForProvenance(month, SOURCE_PROVENANCE_PAGE)
                    }
                    val items = sourceProvenanceRepository.inspect(ids)
                    val payload = sourceProvenanceRepository.exportJson(items)
                    val directory = File(appContext.cacheDir, "diagnostics")
                    if (!directory.exists() && !directory.mkdirs()) {
                        error("无法创建诊断目录")
                    }
                    val file = File(directory, "source-provenance.json")
                    file.writeText(payload)
                    Triple(file, items.size, payload)
                }
                // 规格 §4.2：导出结果必须**用户能拿到**。应用没有配置 FileProvider，
                // 因此把文件路径与内容放进状态，界面据此提供「复制路径 / 查看内容」，
                // 用户可以直接贴到聊天或邮件里，而不必依赖 adb 或文件管理器。
                _provenanceExport.value = ProvenanceExport(
                    path = written.first.absolutePath,
                    count = written.second,
                    payload = written.third,
                )
                recordMaintenance(
                    "源记录溯源",
                    "已导出 ${written.second} 条${if (month.isNullOrBlank()) "（最近）" else "（$month）"}到 ${written.first.name}",
                )
            } catch (cancelled: CancellationException) { throw cancelled }
            catch (error: Exception) {
                recordMaintenance("源记录溯源", "导出失败：${error.message ?: "未知错误"}")
            }
        }
    }

    /**
     * 记录一次维护动作，并**永久保留**（规格 §5.6「永久保留、不再重启即丢」）。
     *
     * 写入 SharedPreferences（JSON 数组），启动时由 [loadMaintenanceLog] 读回；
     * 只保留最近 [MAINTENANCE_LOG_LIMIT] 条，避免无限增长，但不随进程退出清空。
     */
    private fun recordMaintenance(title: String, detail: String) {
        val record = MaintenanceRecord(System.currentTimeMillis(), title, detail)
        val records: List<MaintenanceRecord> = _maintenanceLog.value
        val next = (listOf(record) + records).take(MAINTENANCE_LOG_LIMIT)
        _maintenanceLog.value = next
        persistMaintenanceLog(next)
    }

    private fun persistMaintenanceLog(records: List<MaintenanceRecord>) {
        runCatching {
            val array = JSONArray()
            records.forEach { record ->
                array.put(
                    JSONObject()
                        .put("at", record.atEpochMs)
                        .put("title", record.title)
                        .put("detail", record.detail),
                )
            }
            maintenancePreferences.edit().putString(MAINTENANCE_LOG_KEY, array.toString()).apply()
        }
    }

    /** 启动时读回永久维护记录（解析失败视为没有记录，不影响任何业务数据）。 */
    private fun loadMaintenanceLog(): List<MaintenanceRecord> = runCatching {
        val raw = maintenancePreferences.getString(MAINTENANCE_LOG_KEY, null) ?: return emptyList()
        val array = JSONArray(raw)
        (0 until array.length()).mapNotNull { index ->
            val item = array.optJSONObject(index) ?: return@mapNotNull null
            MaintenanceRecord(
                atEpochMs = item.optLong("at"),
                title = item.optString("title"),
                detail = item.optString("detail"),
            )
        }.take(MAINTENANCE_LOG_LIMIT)
    }.getOrDefault(emptyList())

    /**
     * 审计 L-09：补全结果是一段说明，不是常驻横幅 —— 用户可以主动收起，
     * 收起后本次会话不再重复弹出（下一次补全完成时会重新给出）。
     */
    fun clearEnrichmentNotice() {
        if (_state.value.enrichmentNotice == null) return
        _state.value = _state.value.copy(enrichmentNotice = null)
    }

    val ledger: StateFlow<LedgerSnapshot> = demoMode
        .flatMapLatest { mode ->
            val repository = repositoryFor(mode)
            combine(repository.attemptsFlow(), repository.recentEventsFlow(), countsFlow(daoFor(mode))) { attempts, events, counts ->
                LedgerSnapshot(mode, attempts, events, counts)
            }
        }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), LedgerSnapshot())

    private fun countsFlow(dao: FinanceDao): Flow<DatabaseCounts> =
        combine(dao.eventCountFlow(), dao.documentCountFlow(), dao.attemptCountFlow()) { events, documents, attempts ->
            DatabaseCounts(events = events, documents = documents, attempts = attempts)
        }

    fun selectTab(tab: FinanceTab) {
        val changed = _state.value.tab != tab
        _state.value = _state.value.copy(tab = tab)
        // 用户主动点底部导航切换：清掉「返回统计页」的挂起目标，后续系统返回按常规处理。
        _returnTab.value = null
        _transactionBackFilters.value = null
        // 审计 S-04：下钻上下文随切换结束，恢复下钻前的显示规则。
        if (changed) restoreDrilldownOptions()
        if (tab == FinanceTab.ORGANIZE && changed) {
            refreshRefundSuggestions()
            refreshSameTransactions()
        }
    }

    fun selectProvider(provider: ProviderKey) {
        if (_state.value.busy || _state.value.preview != null) {
            _state.value = _state.value.copy(statusMessage = "请先确认或取消当前预览，再切换平台")
            return
        }
        _state.value = _state.value.copy(provider = provider)
    }

    // ---------------------------------------------- v0.13.23 批量导入

    /**
     * v0.13.24：扫一个目录，把里面的账单文件摊出来给用户勾选。
     *
     * 用户原话「还是得一个个选」——`OpenMultipleDocuments` 仍要逐一点文件名。
     * 选目录后这里一次性列出全部候选（默认全选），用户只需取消不想要的那几份。
     */
    fun scanFolder(provider: ProviderKey, treeUri: Uri) {
        if (demoMode.value) return
        if (_state.value.busy || _state.value.preview != null) {
            _state.value = _state.value.copy(statusMessage = "请先确认或取消当前预览，再批量导入文件夹")
            return
        }
        folderPickProvider = provider
        _folderPick.value = FolderPickState(folderName = "正在扫描…")
        viewModelScope.launch {
            val result = FolderScanner.scan(appContext.contentResolver, treeUri)
            val files = result.getOrNull()
            if (files == null) {
                _folderPick.value = FolderPickState(
                    folderName = "",
                    error = result.exceptionOrNull()?.message ?: "无法读取这个文件夹，请换一个目录试试",
                )
                return@launch
            }
            val folderName = runCatching {
                DocumentsContract.getTreeDocumentId(treeUri).substringAfterLast(':').substringAfterLast('/')
            }.getOrNull().orEmpty().ifBlank { "所选文件夹" }
            _folderPick.value = FolderPickState(
                folderName = folderName,
                files = files,
                // 默认全选：账单目录里的 csv/pdf 基本都是要导的。
                selected = files.map { it.uri.toString() }.toSet(),
                truncated = files.size >= FolderScanner.MAX_SCAN,
            )
        }
    }

    fun toggleFolderFile(uri: String) {
        _folderPick.value = _folderPick.value?.toggle(uri)
    }

    fun selectAllFolderFiles(select: Boolean) {
        _folderPick.value = _folderPick.value?.selectAll(select)
    }

    fun dismissFolderPick() {
        _folderPick.value = null
    }

    /** 勾完点「导入选中的 N 份」：关掉勾选面板，转入常规批量解析流程。 */
    fun importSelectedFolderFiles() {
        val pick = _folderPick.value ?: return
        val uris = pick.files.filter { it.uri.toString() in pick.selected }.map { it.uri }
        if (uris.isEmpty()) return
        _folderPick.value = null
        prepareBulkImport(folderPickProvider, uris)
    }

    /**
     * 批量导入：一次选中多个文件，逐个解析成预览，等用户确认后再写入。
     *
     * 为什么不是「选完直接全导」：审计 §10 的「同一文件重复导入」与
     * 「删除一整份账单」两行都要求用户在写入前看到影响面。这里把每份文件的
     * 识别笔数 / 将跳过的重复 / 解析失败原因先摆出来，用户可逐份确认或一次性
     * 确认全部**已就绪**的条目；失败的条目留在列表里，不会悄悄消失。
     *
     * [provider] 是用户在界面上选的平台；同一批文件可以混着不同平台，
     * 但平台信息来自界面选择（账单文件本身通常不含可靠的平台标识）。
     */
    fun prepareBulkImport(provider: ProviderKey, uris: List<Uri>) {
        if (uris.isEmpty() || demoMode.value) return
        if (_state.value.busy || _state.value.preview != null) {
            _state.value = _state.value.copy(statusMessage = "请先确认或取消当前预览，再开始批量导入")
            return
        }
        val mode = demoMode.value
        // v0.13.25：追加语义。部分 ROM 的文件选择器根本不支持多选（长按进了多选、
        // 点第二个第一个就跳掉），所以「选一个 → 回来 → 再点一次入口 → 再加一个」
        // 必须能累加，而不是把上一份冲掉。已在队列里的同一文件按文件名 + 大小去重。
        val existing = _bulkImport.value?.items.orEmpty()
        val existingNames = existing.map { it.fileName }.toSet()
        val startIndex = existing.size
        val queued = existing + uris.mapIndexed { index, _ ->
            BulkImportItem(queueId = "bulk-${startIndex + index}-${startIndex + uris.size}", fileName = "", provider = provider)
        }
        _bulkImport.value = BulkImportSession(items = queued, parsing = true, parsedCount = startIndex)
        viewModelScope.launch {
            val repository = repositoryFor(mode)
            val items = queued.toMutableList()
            uris.forEachIndexed { offset, uri ->
                val index = startIndex + offset
                // 逐份推进进度，用户能看到「第几份 / 共几份」。
                _bulkImport.value = _bulkImport.value?.copy(
                    items = items.toList(),
                    parsing = true,
                    parsedCount = index,
                )
                items[index] = items[index].copy(state = BulkImportState.PARSING)
                _bulkImport.value = _bulkImport.value?.copy(items = items.toList(), parsedCount = index + 1)

                // 单份读取失败不能中断整个队列：记失败原因，继续解析下一份。
                val input = readSafOrRecordFailure(uri) { failedName, reason ->
                    items[index] = items[index].copy(
                        fileName = failedName,
                        state = BulkImportState.FAILED,
                        message = reason,
                    )
                } ?: return@forEachIndexed

                val fileName = input.fileName ?: "（未命名文件）"
                // 同一份文件被追加两次时直接说明，不重复解析、也不静默覆盖。
                if (fileName in existingNames) {
                    items[index] = items[index].copy(
                        fileName = fileName,
                        state = BulkImportState.FAILED,
                        message = "这份文件已经在队列里了，不会重复导入",
                    )
                    return@forEachIndexed
                }
                when (val outcome = repository.prepare(provider, input)) {
                    is PrepareOutcome.Ready -> items[index] = items[index].copy(
                        fileName = fileName,
                        state = BulkImportState.READY,
                        preview = outcome.preview,
                        message = null,
                    )
                    is PrepareOutcome.Failed -> items[index] = items[index].copy(
                        fileName = fileName,
                        state = BulkImportState.FAILED,
                        message = outcome.message,
                    )
                }
            }
            _bulkImport.value = BulkImportSession(
                items = items.toList(),
                parsing = false,
                parsedCount = items.size,
            )
        }
    }

    /** 提交批量导入队列里的一份（逐份确认用）。 */
    fun commitBulkItem(queueId: String) {
        val session = _bulkImport.value ?: return
        if (session.committing) return
        val item = session.items.firstOrNull { it.queueId == queueId }
        if (item == null || !item.isReady) return
        val mode = demoMode.value
        val attemptId = item.preview?.attemptId ?: return
        viewModelScope.launch {
            updateBulkItem(queueId) { it.copy(state = BulkImportState.COMMITTING) }
            _bulkImport.value = _bulkImport.value?.copy(committing = true)
            val outcome = runCatching { repositoryFor(mode).confirm(attemptId) }
            _bulkImport.value = _bulkImport.value?.copy(committing = false)
            val error = outcome.exceptionOrNull()
            when (val result = outcome.getOrNull()) {
                is ConfirmOutcome.Committed -> {
                    updateBulkItem(queueId) {
                        it.copy(
                            state = BulkImportState.IMPORTED,
                            insertedEvents = result.insertedEvents,
                            skippedExisting = result.skippedExisting,
                            message = null,
                        )
                    }
                    afterBulkCommit(mode, result.documentId)
                }
                is ConfirmOutcome.AlreadyCommitted -> updateBulkItem(queueId) {
                    it.copy(
                        state = BulkImportState.IMPORTED,
                        insertedEvents = 0,
                        message = "这条导入已经确认过（${result.committedEvents} 条），不会重复写入",
                    )
                }
                is ConfirmOutcome.Failed -> updateBulkItem(queueId) {
                    it.copy(state = BulkImportState.FAILED, message = result.message)
                }
                null -> updateBulkItem(queueId) {
                    it.copy(state = BulkImportState.FAILED, message = error?.message ?: "写入失败，未写入任何账本数据")
                }
            }
            finishBulkIfDone()
        }
    }

    /** 一次性提交队列里所有「待确认」的条目；失败的留在列表里继续可见。 */
    fun commitAllBulkReady() {
        val session = _bulkImport.value ?: return
        if (session.committing) return
        val ready = session.items.filter { it.isReady }
        if (ready.isEmpty()) return
        viewModelScope.launch {
            val mode = demoMode.value
            _bulkImport.value = _bulkImport.value?.copy(committing = true)
            var succeeded = 0
            var failed = 0
            var inserted = 0
            var skipped = 0
            ready.forEach { item ->
                val attemptId = item.preview?.attemptId ?: return@forEach
                updateBulkItem(item.queueId) { it.copy(state = BulkImportState.COMMITTING) }
                val outcome = runCatching { repositoryFor(mode).confirm(attemptId) }
                when (val result = outcome.getOrNull()) {
                    is ConfirmOutcome.Committed -> {
                        succeeded++
                        inserted += result.insertedEvents
                        skipped += result.skippedExisting
                        updateBulkItem(item.queueId) {
                            it.copy(
                                state = BulkImportState.IMPORTED,
                                insertedEvents = result.insertedEvents,
                                skippedExisting = result.skippedExisting,
                                message = null,
                            )
                        }
                        afterBulkCommit(mode, result.documentId)
                    }
                    is ConfirmOutcome.AlreadyCommitted -> {
                        succeeded++
                        updateBulkItem(item.queueId) {
                            it.copy(
                                state = BulkImportState.IMPORTED,
                                insertedEvents = 0,
                                message = "这条导入已经确认过，不会重复写入",
                            )
                        }
                    }
                    is ConfirmOutcome.Failed -> {
                        failed++
                        updateBulkItem(item.queueId) {
                            it.copy(state = BulkImportState.FAILED, message = result.message)
                        }
                    }
                    null -> {
                        failed++
                        updateBulkItem(item.queueId) {
                            it.copy(
                                state = BulkImportState.FAILED,
                                message = outcome.exceptionOrNull()?.message ?: "写入失败，未写入任何账本数据",
                            )
                        }
                    }
                }
            }
            _bulkImport.value = _bulkImport.value?.copy(committing = false)
            _state.value = _state.value.copy(
                statusMessage = buildString {
                    append("批量导入：成功 $succeeded 份")
                    if (failed > 0) append("，$failed 份未导入")
                    if (inserted > 0) append("，新增 $inserted 条")
                    if (skipped > 0) append("，跳过 $skipped 条已存在记录")
                },
            )
            finishBulkIfDone()
        }
    }

    /** 放弃队列里某一份「待确认」的预览（已取消的记账尝试不会写账本）。 */
    fun cancelBulkItem(queueId: String) {
        val session = _bulkImport.value ?: return
        if (session.committing) return
        val item = session.items.firstOrNull { it.queueId == queueId } ?: return
        val attemptId = item.preview?.attemptId
        if (attemptId == null) {
            removeBulkItem(queueId)
            return
        }
        viewModelScope.launch {
            runCatching { repositoryFor(demoMode.value).cancel(attemptId) }
            removeBulkItem(queueId)
        }
    }

    /** 关闭整个批量导入面板；仍在等待解析的条目由解析协程自行收尾后忽略。 */
    fun dismissBulkImport() {
        val session = _bulkImport.value ?: return
        if (session.committing) return
        val pendingAttempts = session.items
            .filter { it.isReady }
            .mapNotNull { it.preview?.attemptId }
        _bulkImport.value = null
        if (pendingAttempts.isNotEmpty()) {
            viewModelScope.launch {
                pendingAttempts.forEach { attemptId ->
                    runCatching { repositoryFor(demoMode.value).cancel(attemptId) }
                }
            }
        }
    }

    /** 从队列里移除一份（解析失败或已导入后清理）。 */
    fun removeBulkItem(queueId: String) {
        _bulkImport.value = _bulkImport.value?.let { session ->
            session.copy(items = session.items.filterNot { it.queueId == queueId })
        }?.takeIf { it.items.isNotEmpty() }
        finishBulkIfDone()
    }

    /**
     * 读取一个 SAF 文件；失败时把原因交给 [onFailure] 并返回 null。
     *
     * 批量导入必须「单份失败不中断队列」，所以这里不用异常穿透，而是让调用方
     * 决定这份失败要怎么记（文件名 + 原因都要留在队列里，不能凭空消失）。
     */
    private suspend fun readSafOrRecordFailure(
        uri: Uri,
        knownName: String? = null,
        onFailure: (fileName: String, reason: String) -> Unit,
    ): StatementInput? = try {
        // v0.13.24：把「已知文件名」传下去。文件夹扫描出来的名字比 provider 可靠 ——
        // 有些 provider 不返回 DISPLAY_NAME，文件会被误判成「无法确定文件类型」。
        withContext(Dispatchers.IO) { safReader.read(uri, knownName) }
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (readError: StatementReadException) {
        onFailure(readError.fileName ?: knownName ?: "（无法读取文件名）", readError.message ?: "读取文件失败")
        null
    } catch (error: Throwable) {
        onFailure(knownName ?: "（无法读取文件名）", error.message ?: "无法读取所选文件")
        null
    }

    private fun updateBulkItem(queueId: String, transform: (BulkImportItem) -> BulkImportItem) {
        _bulkImport.value = _bulkImport.value?.let { session ->
            session.copy(items = session.items.map { if (it.queueId == queueId) transform(it) else it })
        }
    }

    /** 每份写入成功后都跑一次跨来源自动匹配（与单文件导入一致）。 */
    private suspend fun afterBulkCommit(mode: Boolean, documentId: String) {
        runCatching {
            withContext(Dispatchers.IO) {
                reconciliationFor(mode).autoMatchSameTransactions(
                    documentId = documentId,
                    rule = _sameTransactionRule.value,
                )
            }
        }
    }

    /** 队列全部处理完（没有待确认/解析中的条目）时收尾：刷新账本并切到账单页。 */
    private fun finishBulkIfDone() {
        val session = _bulkImport.value ?: return
        if (!session.finished) return
        if (session.importedCount > 0) {
            _state.value = _state.value.copy(tab = FinanceTab.TRANSACTIONS)
            changeFilters(TransactionFilters())
            enrichTransactions(demoMode.value)
        }
    }

    /** 准备阶段：读取 SAF 文件 → 保存原始字节 + 解析 + 预览，不写账本。 */
    fun prepareImport(provider: ProviderKey, uri: Uri) {
        if (_state.value.busy || _state.value.preview != null || demoMode.value) return
        viewModelScope.launch {
            _state.value = _state.value.copy(provider = provider, busy = true, statusMessage = "正在保存原始文件并解析…", preview = null)
            val input = try {
                withContext(Dispatchers.IO) { safReader.read(uri) }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (readError: StatementReadException) {
                // 读文件就失败（例如超过大小上限）也必须留审计记录，而不是只弹一条瞬时消息。
                val attemptId = runCatching {
                    withContext(Dispatchers.IO) {
                        repositoryFor(demoMode.value).recordFailure(
                            provider = provider,
                            fileName = readError.fileName,
                            sha256 = null,
                            localPath = null,
                            message = readError.message ?: "读取文件失败",
                        )
                    }
                }.getOrNull()
                _state.value = _state.value.copy(
                    busy = false,
                    preview = null,
                    tab = FinanceTab.HISTORY,
                    statusMessage = buildString {
                        append("未写入账本：${readError.message ?: "读取文件失败"}")
                        if (attemptId != null) append("（已记录为失败导入，可在导入历史查看）")
                    },
                )
                return@launch
            } catch (error: Throwable) {
                val message = error.message ?: "无法读取所选文件"
                runCatching {
                    withContext(Dispatchers.IO) {
                        repositoryFor(demoMode.value).recordFailure(provider, null, null, null, message)
                    }
                }
                _state.value = _state.value.copy(
                    busy = false,
                    preview = null,
                    tab = FinanceTab.HISTORY,
                    statusMessage = "未写入账本：$message（已记录为失败导入，可在导入历史查看）",
                )
                return@launch
            }
            when (val outcome = repositoryFor(demoMode.value).prepare(provider, input)) {
                is PrepareOutcome.Ready -> _state.value = _state.value.copy(
                    busy = false,
                    preview = outcome.preview,
                    statusMessage = "预览已生成：尚未写入账本，请确认或取消",
                )
                is PrepareOutcome.Failed -> _state.value = _state.value.copy(
                    busy = false,
                    preview = null,
                    tab = FinanceTab.HISTORY,
                    statusMessage = "未写入账本：${outcome.message}（已记录为失败导入）",
                )
            }
        }
    }

    fun confirmImport() {
        val preview = _state.value.preview ?: return
        if (_state.value.busy) return
        viewModelScope.launch {
            val mode = demoMode.value
            _state.value = _state.value.copy(busy = true, statusMessage = "正在写入账本…")
            try {
                val outcome = repositoryFor(mode).confirm(preview.attemptId)
                // v0.7：本次导入成功后，只对「至少一侧来自本次文档」的记录自动匹配，
                // 避免把用户已经取消的旧配对在下次导入时又写回去。
                var autoMatched = 0
                var autoAmbiguous = 0
                var autoUnmatched = 0
                var autoError: String? = null
                if (outcome is ConfirmOutcome.Committed) {
                    // v0.13.29：先把已记住的商户分类补给新记录，再做跨来源匹配 ——
                    // 分类只影响展示，先做完可以让用户点开列表时就看到正确的分类。
                    runCatching { applyLearnedMerchantCategories(mode) }
                    try {
                        val auto = withContext(Dispatchers.IO) {
                            reconciliationFor(mode).autoMatchSameTransactions(
                                documentId = outcome.documentId,
                                rule = _sameTransactionRule.value,
                            )
                        }
                        autoMatched = auto.matchedPairs
                        autoAmbiguous = auto.ambiguousWallets
                        autoUnmatched = auto.unmatchedWallets
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (error: Throwable) {
                        autoError = error.message ?: "未知错误"
                    }
                }
                val autoMessage = when {
                    autoError != null -> "；跨来源自动匹配未完成：$autoError"
                    autoMatched == 0 && autoAmbiguous == 0 && autoUnmatched == 0 -> ""
                    else -> buildString {
                        append("；跨来源自动匹配 $autoMatched 组")
                        if (autoAmbiguous > 0) append("，$autoAmbiguous 组候选不唯一保留未匹配")
                        if (autoUnmatched > 0) append("，$autoUnmatched 笔无可核对招行候选")
                    }
                }
                _state.value = when (outcome) {
                    is ConfirmOutcome.Committed -> _state.value.copy(
                        busy = false,
                        preview = null,
                        tab = FinanceTab.TRANSACTIONS,
                        statusMessage = "已确认导入：新增 ${outcome.insertedEvents} 条候选事件" +
                            (if (outcome.skippedExisting > 0) "，跳过 ${outcome.skippedExisting} 条已存在记录" else "") +
                            autoMessage,
                    )
                    is ConfirmOutcome.AlreadyCommitted -> _state.value.copy(
                        busy = false,
                        preview = null,
                        tab = FinanceTab.TRANSACTIONS,
                        statusMessage = "这条导入已经确认过（${outcome.committedEvents} 条），不会重复写入",
                    )
                    is ConfirmOutcome.Failed -> _state.value.copy(
                        busy = false,
                        preview = null,
                        tab = FinanceTab.HISTORY,
                        statusMessage = "确认失败，未写入任何账本数据：${outcome.message}",
                    )
                }
                if (outcome is ConfirmOutcome.Committed || outcome is ConfirmOutcome.AlreadyCommitted) {
                    changeFilters(TransactionFilters())
                    enrichTransactions(demoMode.value)
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Throwable) {
                _state.value = _state.value.copy(
                    busy = false,
                    statusMessage = "确认失败，未写入任何账本数据：${error.message ?: "未知错误"}",
                )
            }
        }
    }

    fun cancelImport() {
        val preview = _state.value.preview ?: return
        if (_state.value.busy) return
        viewModelScope.launch {
            _state.value = _state.value.copy(busy = true)
            val outcome = try {
                repositoryFor(demoMode.value).cancel(preview.attemptId)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Throwable) {
                CancelOutcome.Failed(preview.attemptId, error.message ?: "未知错误")
            }
            _state.value = when (outcome) {
                is CancelOutcome.Cancelled -> _state.value.copy(
                    busy = false,
                    preview = null,
                    statusMessage = "已取消导入：原始文件与审计记录保留，未写入任何事件",
                )
                is CancelOutcome.Failed -> _state.value.copy(
                    busy = false,
                    preview = null,
                    statusMessage = "取消导入失败：${outcome.message}",
                )
            }
        }
    }

    // ---- 导入历史删除：先给只读影响预览，再二次确认（审计 I-05/I-06）----

    /**
     * 打开删除确认。**只读**：先读出这次导入影响到多少交易/关联/拆分、
     * 原始文件是否与其它导入记录共用，然后由界面展示后再决定删什么。
     */
    fun requestImportDelete(attemptId: String) {
        if (_state.value.deletingImportAttemptId != null) return
        val mode = demoMode.value
        viewModelScope.launch {
            val preview = runCatching { repositoryFor(mode).previewImportDelete(attemptId) }.getOrNull()
            if (demoMode.value != mode) return@launch
            _state.value = if (preview == null) {
                _state.value.copy(statusMessage = "找不到这条导入记录，可能已被删除")
            } else {
                _state.value.copy(
                    importDeletePreview = preview,
                    importDeleteMode = if (preview.documentId == null) {
                        ImportDeleteMode.RECORD_ONLY
                    } else {
                        ImportDeleteMode.BILL_AND_TRANSACTIONS
                    },
                )
            }
        }
    }

    fun setImportDeleteMode(mode: ImportDeleteMode) {
        val preview = _state.value.importDeletePreview ?: return
        // 没写入过交易的导入记录，没有「连账单一起删」这个选项。
        if (preview.documentId == null && mode == ImportDeleteMode.BILL_AND_TRANSACTIONS) return
        _state.value = _state.value.copy(importDeleteMode = mode)
    }

    fun dismissImportDelete() {
        if (_state.value.deletingImportAttemptId != null) return
        _state.value = _state.value.copy(importDeletePreview = null)
    }

    fun confirmImportDelete() {
        val preview = _state.value.importDeletePreview ?: return
        if (_state.value.deletingImportAttemptId != null) return
        val mode = demoMode.value
        val deleteMode = _state.value.importDeleteMode
        _state.value = _state.value.copy(deletingImportAttemptId = preview.attemptId)
        viewModelScope.launch {
            val result = try {
                withContext(Dispatchers.IO) {
                    repositoryFor(mode).deleteImportAttempt(preview.attemptId, deleteMode)
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Throwable) {
                if (demoMode.value == mode) {
                    _state.value = _state.value.copy(
                        deletingImportAttemptId = null,
                        statusMessage = "删除失败：${error.message ?: "未知错误"}；已有账本不受影响",
                    )
                }
                return@launch
            }
            if (demoMode.value != mode) return@launch
            _state.value = _state.value.copy(
                deletingImportAttemptId = null,
                importDeletePreview = null,
                statusMessage = when {
                    !result.deleted -> "没有删除任何记录（可能已被删除）"
                    deleteMode == ImportDeleteMode.RECORD_ONLY -> "已删除导入记录；交易仍保留在账本中"
                    result.preservedSharedDocument ->
                        "已删除该次导入的交易；同一个账单文件仍被其它导入记录引用，原始文件已保留"
                    else -> "已删除导入记录、原始文件与 ${result.deletedEvents} 笔交易"
                },
            )
        }
    }

    // ------------------------------------------------- v0.13.29 多选删除导入任务

    /**
     * 多选删除的会话状态。
     *
     * 为什么不复用单条的 `importDeletePreview`：单条删除是「点开一条 → 看影响面 → 选范围」，
     * 批量删除要先看**合计**影响面（N 份账单、M 笔交易、多少条关联），
     * 否则用户点「删除 7 份」时根本不知道自己删掉的是 30 笔还是 3000 笔。
     */
    data class BatchImportDeleteState(
        val attemptIds: List<String> = emptyList(),
        val mode: ImportDeleteMode = ImportDeleteMode.RECORD_ONLY,
        val previews: List<ImportDeletePreview> = emptyList(),
        val loading: Boolean = true,
        val running: Boolean = false,
    ) {
        val transactionCount: Int get() = previews.sumOf { it.transactionCount }
        val rawRecordCount: Int get() = previews.sumOf { it.rawRecordCount }
        val linkedCount: Int get() = previews.sumOf { it.linkedCount }
        val splitCount: Int get() = previews.sumOf { it.splitCount }
        val sharedCount: Int get() = previews.count { it.sharedDocument }
        val hasDeletableBill: Boolean get() = previews.any { it.documentId != null }
    }

    private val _historySelectionMode = MutableStateFlow(false)
    val historySelectionMode: StateFlow<Boolean> = _historySelectionMode.asStateFlow()
    private val _historySelection = MutableStateFlow<Set<String>>(emptySet())
    val historySelection: StateFlow<Set<String>> = _historySelection.asStateFlow()
    private val _batchImportDelete = MutableStateFlow<BatchImportDeleteState?>(null)
    val batchImportDelete: StateFlow<BatchImportDeleteState?> = _batchImportDelete.asStateFlow()

    fun startHistorySelection() {
        _historySelectionMode.value = true
    }

    fun stopHistorySelection() {
        _historySelectionMode.value = false
        _historySelection.value = emptySet()
    }

    fun toggleHistorySelection(attemptId: String) {
        val current = _historySelection.value
        _historySelection.value = if (attemptId in current) current - attemptId else current + attemptId
    }

    fun selectAllHistory(attemptIds: List<String>, selected: Boolean) {
        _historySelection.value = if (selected) attemptIds.toSet() else emptySet()
    }

    /** 打开批量删除确认框：先逐条取影响面，合计后展示。 */
    fun requestBatchImportDelete() {
        val ids = _historySelection.value.toList()
        if (ids.isEmpty()) return
        if (_batchImportDelete.value?.running == true) return
        val mode = demoMode.value
        _batchImportDelete.value = BatchImportDeleteState(attemptIds = ids)
        viewModelScope.launch {
            val previews = withContext(Dispatchers.IO) {
                ids.mapNotNull { id -> runCatching { repositoryFor(mode).previewImportDelete(id) }.getOrNull() }
            }
            if (demoMode.value != mode) return@launch
            _batchImportDelete.value = BatchImportDeleteState(
                attemptIds = ids,
                mode = if (previews.any { it.documentId != null }) {
                    ImportDeleteMode.BILL_AND_TRANSACTIONS
                } else {
                    ImportDeleteMode.RECORD_ONLY
                },
                previews = previews,
                loading = false,
            )
        }
    }

    fun setBatchImportDeleteMode(mode: ImportDeleteMode) {
        val current = _batchImportDelete.value ?: return
        if (current.running) return
        if (mode == ImportDeleteMode.BILL_AND_TRANSACTIONS && !current.hasDeletableBill) return
        _batchImportDelete.value = current.copy(mode = mode)
    }

    fun dismissBatchImportDelete() {
        if (_batchImportDelete.value?.running == true) return
        _batchImportDelete.value = null
    }

    fun confirmBatchImportDelete() {
        val current = _batchImportDelete.value ?: return
        if (current.running) return
        val mode = demoMode.value
        val deleteMode = current.mode
        _batchImportDelete.value = current.copy(running = true)
        viewModelScope.launch {
            var deleted = 0
            var events = 0
            var failed = 0
            withContext(Dispatchers.IO) {
                current.attemptIds.forEach { id ->
                    val result = runCatching { repositoryFor(mode).deleteImportAttempt(id, deleteMode) }.getOrNull()
                    when {
                        result == null || !result.deleted -> failed++
                        else -> {
                            deleted++
                            events += result.deletedEvents
                        }
                    }
                }
            }
            if (demoMode.value != mode) return@launch
            _batchImportDelete.value = null
            _historySelection.value = emptySet()
            _historySelectionMode.value = false
            val message = buildString {
                append("已删除 $deleted 个导入任务")
                when (deleteMode) {
                    ImportDeleteMode.RECORD_ONLY -> append("；交易仍保留在账本中")
                    ImportDeleteMode.BILL_AND_TRANSACTIONS -> append("，共移除 $events 笔交易")
                }
                if (failed > 0) append("；$failed 个未能删除（可能已被删除）")
            }
            _state.value = _state.value.copy(statusMessage = message)
        }
    }

    override fun onCleared() {
        super.onCleared()
    }
}
