package com.relos.personalfinance

import android.app.Application
import android.net.Uri
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.relos.personalfinance.data.EventWithProvenance
import com.relos.personalfinance.data.FinanceDao
import com.relos.personalfinance.data.FinanceDatabase
import com.relos.personalfinance.data.ImportAttemptEntity
import com.relos.personalfinance.data.ProviderKey
import com.relos.personalfinance.data.TransactionCategory
import com.relos.personalfinance.data.TransactionRepository
import com.relos.personalfinance.data.SelfTransferDecision
import com.relos.personalfinance.data.TransactionSummary
import com.relos.personalfinance.data.LinkKind
import com.relos.personalfinance.data.ReconciliationRepository
import com.relos.personalfinance.demo.DemoRepository
import com.relos.personalfinance.importer.CancelOutcome
import com.relos.personalfinance.importer.ConfirmOutcome
import com.relos.personalfinance.importer.ImportPreview
import com.relos.personalfinance.importer.ImportRepository
import com.relos.personalfinance.importer.PrepareOutcome
import com.relos.personalfinance.importer.SafStatementReader
import com.relos.personalfinance.importer.StatementReadException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.onStart
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

enum class FinanceTab(val label: String) {
    TRANSACTIONS("账单"),
    IMPORT("导入"),
    HISTORY("记录"),
}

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
)

data class TransactionFilters(
    val providerId: String? = null,
    val categoryId: String? = null,
    val month: String? = null,
    val search: String = "",
)

data class TransactionFeed(
    val demoMode: Boolean = false,
    val filters: TransactionFilters = TransactionFilters(),
    val events: List<EventWithProvenance> = emptyList(),
    val matchingCount: Int = 0,
    val months: List<String> = emptyList(),
    val limit: Int = 200,
    val loading: Boolean = true,
)

data class SummarySnapshot(
    val demoMode: Boolean = false,
    val filters: TransactionFilters = TransactionFilters(),
    val excludeSelfTransfers: Boolean = true,
    val value: TransactionSummary? = null,
    val loading: Boolean = true,
)

data class DatabaseCounts(val events: Int = 0, val documents: Int = 0, val attempts: Int = 0)

/** 给整个数据库快照加上模式，切换时不展示另一数据库缓存的数据。 */
data class LedgerSnapshot(
    val demoMode: Boolean = false,
    val attempts: List<ImportAttemptEntity> = emptyList(),
    val events: List<EventWithProvenance> = emptyList(),
    val counts: DatabaseCounts = DatabaseCounts(),
)

@OptIn(ExperimentalCoroutinesApi::class)
class MainViewModel(application: Application) : AndroidViewModel(application) {
    private val mainDatabase: FinanceDatabase = FinanceDatabase.get(application)
    private val mainRepository = ImportRepository(
        database = mainDatabase,
        sourceDirectory = File(application.filesDir, "source_documents"),
    )
    private val safReader = SafStatementReader(application.contentResolver)
    private val mainTransactions = TransactionRepository(mainDatabase)
    private val mainReconciliation = ReconciliationRepository(mainDatabase)
    private val _reconciliation = MutableStateFlow<ReconciliationUiState?>(null)
    val reconciliation: StateFlow<ReconciliationUiState?> = _reconciliation.asStateFlow()
    private var reconciliationJob: Job? = null
    private val summaryPreferences = application.getSharedPreferences("summary_preferences", android.content.Context.MODE_PRIVATE)
    private var demoRepository: DemoRepository? = null
    private val enrichingModes = mutableSetOf<Boolean>()

    private val _state = MutableStateFlow(MainUiState())
    val state: StateFlow<MainUiState> = _state.asStateFlow()

    private val demoMode = MutableStateFlow(false)
    private val _filters = MutableStateFlow(TransactionFilters())
    val filters: StateFlow<TransactionFilters> = _filters.asStateFlow()
    private val displayLimit = MutableStateFlow(200)
    private val _excludeSelfTransfers = MutableStateFlow(readSummaryExclusion(false))
    val excludeSelfTransfers: StateFlow<Boolean> = _excludeSelfTransfers.asStateFlow()

    private fun exclusionPreferenceKey(mode: Boolean) = if (mode) "exclude_self_demo" else "exclude_self_main"
    private fun readSummaryExclusion(mode: Boolean) = summaryPreferences.getBoolean(exclusionPreferenceKey(mode), true)

    private fun demo(): DemoRepository =
        demoRepository ?: DemoRepository(getApplication()).also { demoRepository = it }

    private fun daoFor(demo: Boolean): FinanceDao = if (demo) demo().dao() else mainDatabase.dao()

    private fun repositoryFor(demo: Boolean): ImportRepository =
        if (demo) demo().importer else mainRepository

    private fun transactionsFor(mode: Boolean): TransactionRepository = if (mode) demo().transactions else mainTransactions
    private fun reconciliationFor(mode: Boolean): ReconciliationRepository = if (mode) demo().reconciliation else mainReconciliation

    val transactions: StateFlow<TransactionFeed> = combine(demoMode, _filters, displayLimit) { mode, filters, limit ->
        Triple(mode, filters, limit)
    }.flatMapLatest { (mode, filter, limit) ->
        val dao = daoFor(mode)
        combine(
            transactionsFor(mode).observeTransactions(filter.providerId, filter.categoryId, filter.month, filter.search.trim(), limit),
            transactionsFor(mode).observeMatchingCount(filter.providerId, filter.categoryId, filter.month, filter.search.trim()),
            dao.availableMonthsFlow(),
        ) { events, count, months -> TransactionFeed(mode, filter, events, count, months, limit, false) }
            .onStart { emit(TransactionFeed(demoMode = mode, filters = filter, limit = limit)) }
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), TransactionFeed())

    val summary: StateFlow<SummarySnapshot> = combine(demoMode, _filters, _excludeSelfTransfers) { mode, filter, exclude ->
        Triple(mode, filter, exclude)
    }.flatMapLatest { (mode, filter, exclude) ->
        transactionsFor(mode).observeSummary(filter.providerId, filter.categoryId, filter.month, filter.search.trim(), exclude)
            .map { SummarySnapshot(mode, filter, exclude, it, false) }
            .onStart { emit(SummarySnapshot(mode, filter, exclude)) }
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), SummarySnapshot())

    init {
        enrichTransactions(false)
    }

    fun changeFilters(filters: TransactionFilters) {
        displayLimit.value = 200
        _filters.value = filters
    }

    fun loadMoreTransactions() {
        displayLimit.value = (displayLimit.value + 200).coerceAtMost(2_000)
    }

    fun clearNotice() { _state.value = _state.value.copy(notice = null) }

    fun openReconciliation(event: EventWithProvenance) {
        _reconciliation.value = ReconciliationUiState(demoMode.value, event)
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
                }
            } catch (cancelled: CancellationException) { throw cancelled }
            catch (error: Exception) {
                if (demoMode.value == request.demoMode) _reconciliation.value = _reconciliation.value?.copy(busy = false, error = error.message ?: "未能保存关联")
            }
        }
    }

    fun setExcludeSelfTransfers(enabled: Boolean) {
        _excludeSelfTransfers.value = enabled
        summaryPreferences.edit().putBoolean(exclusionPreferenceKey(demoMode.value), enabled).apply()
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

    fun setCategory(eventId: String, category: TransactionCategory?) {
        if (_state.value.categorySavingId != null) return
        val mode = demoMode.value
        _state.value = _state.value.copy(categorySavingId = eventId)
        viewModelScope.launch {
            try {
                transactionsFor(mode).setCategory(eventId, category)
                if (demoMode.value == mode) _state.value = _state.value.copy(notice = if (category == null) "已恢复账单 / 自动分类" else "已归类为${category.label}")
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                _state.value = _state.value.copy(notice = "分类未保存：${error.message ?: "请重试"}")
            } finally {
                _state.value = _state.value.copy(categorySavingId = null)
            }
        }
    }

    private fun enrichTransactions(mode: Boolean) {
        if (!enrichingModes.add(mode)) return
        if (demoMode.value == mode) _state.value = _state.value.copy(enrichmentBusy = true, enrichmentNotice = null)
        viewModelScope.launch {
            try {
                val result = withContext(Dispatchers.IO) { transactionsFor(mode).enrichStoredTransactions() }
                if (demoMode.value == mode) _state.value = _state.value.copy(
                    enrichmentNotice = when {
                        result.unresolvedEvents > 0 -> "${result.unresolvedEvents} 笔交易暂未补全说明，已有记录仍保留。"
                        result.updatedEvents > 0 -> "已从原账单补全 ${result.updatedEvents} 笔交易说明。"
                        else -> null
                    },
                )
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                if (demoMode.value == mode) _state.value = _state.value.copy(enrichmentNotice = "部分交易说明暂未补全，已有账单不受影响。")
            } finally {
                enrichingModes.remove(mode)
                if (demoMode.value == mode) _state.value = _state.value.copy(enrichmentBusy = false)
            }
        }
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
        _state.value = _state.value.copy(tab = tab)
    }

    fun selectProvider(provider: ProviderKey) {
        if (_state.value.busy || _state.value.preview != null) {
            _state.value = _state.value.copy(statusMessage = "请先确认或取消当前预览，再切换平台")
            return
        }
        _state.value = _state.value.copy(provider = provider)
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
            _state.value = _state.value.copy(busy = true, statusMessage = "正在写入账本…")
            try {
                val outcome = repositoryFor(demoMode.value).confirm(preview.attemptId)
                _state.value = when (outcome) {
                    is ConfirmOutcome.Committed -> _state.value.copy(
                        busy = false,
                        preview = null,
                        tab = FinanceTab.TRANSACTIONS,
                        statusMessage = "已确认导入：新增 ${outcome.insertedEvents} 条候选事件" +
                            if (outcome.skippedExisting > 0) "，跳过 ${outcome.skippedExisting} 条已存在记录" else "",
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

    /** 仅 Debug 构建可见：进入完全隔离的虚构演示库。 */
    fun enterDemoMode() {
        if (!BuildConfig.DEBUG || _state.value.busy || _state.value.preview != null) return
        viewModelScope.launch {
            _state.value = _state.value.copy(busy = true, demoNotice = "正在准备演示数据…")
            try {
                val result = withContext(Dispatchers.IO) { demo().seedIfEmpty() }
                closeReconciliation()
                demoMode.value = true
                _excludeSelfTransfers.value = readSummaryExclusion(true)
                changeFilters(TransactionFilters())
                _state.value = _state.value.copy(
                    busy = false,
                    demoMode = true,
                    preview = null,
                    tab = FinanceTab.TRANSACTIONS,
                    demoNotice = "演示账本已有 ${result.events} 条虚构交易，个人账本单独保存。",
                    enrichmentBusy = false,
                    enrichmentNotice = null,
                    statusMessage = "演示模式已开启（虚构数据）",
                )
                enrichTransactions(true)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Throwable) {
                _state.value = _state.value.copy(
                    busy = false,
                    demoNotice = "演示模式启动失败：${error.message ?: "未知错误"}",
                )
            }
        }
    }

    fun exitDemoMode() {
        if (_state.value.busy || _state.value.preview != null || _reconciliation.value?.busy == true) return
        closeReconciliation()
        demoMode.value = false
        _excludeSelfTransfers.value = readSummaryExclusion(false)
        changeFilters(TransactionFilters())
        _state.value = _state.value.copy(
            demoMode = false,
            demoNotice = null,
            preview = null,
            tab = FinanceTab.TRANSACTIONS,
            enrichmentBusy = enrichingModes.contains(false),
            enrichmentNotice = null,
            statusMessage = "已退出演示模式，回到真实账本",
        )
    }

    override fun onCleared() {
        demoRepository?.close()
        demoRepository = null
        super.onCleared()
    }
}
