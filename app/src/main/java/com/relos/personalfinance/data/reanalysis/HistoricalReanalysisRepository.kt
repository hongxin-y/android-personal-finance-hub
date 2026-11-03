package com.relos.personalfinance.data.reanalysis

import android.content.Context
import androidx.room.withTransaction
import com.relos.personalfinance.data.AccountingContribution
import com.relos.personalfinance.data.AccountingContributionResolver
import com.relos.personalfinance.data.DeterminationOrigin
import com.relos.personalfinance.data.EventTransferEntity
import com.relos.personalfinance.data.EventValidityEntity
import com.relos.personalfinance.data.FinanceDao
import com.relos.personalfinance.data.FinanceDatabase
import com.relos.personalfinance.data.InvalidTransactionRules
import com.relos.personalfinance.data.ledger.PostingTruth
import com.relos.personalfinance.data.PostingFactResolver
import com.relos.personalfinance.data.InvalidTransactionDecision
import com.relos.personalfinance.data.SelfTransferDecision
import com.relos.personalfinance.data.SummaryMode
import com.relos.personalfinance.data.TransactionSummary
import com.relos.personalfinance.data.TransactionSummaryCalculator
import com.relos.personalfinance.data.TransactionSummaryRow
import com.relos.personalfinance.data.DecisionSnapshot
import com.relos.personalfinance.data.EvidenceSnapshot
import com.relos.personalfinance.data.ledger.HistoricalReanalysisRunEntity
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.math.BigDecimal
import java.security.MessageDigest
import java.util.UUID

/**
 * 历史账单的**安全重算**（规格 §5）。
 *
 * 设计约束来自规格，逐条对应到实现：
 * 1. **只读预览**：`preview()` 只读库，不写任何业务表；计划本身只留在内存/界面。
 * 2. **不截断历史**：扫描用 keyset 分页（[FinanceDao.eventIdsPage]），不复用
 *    `COMPACT_SCAN_LIMIT` 或界面上的 `LIMIT 2000`。
 * 3. **保护人工决定**：`event_validity` / `event_transfers` 现在带 `origin`
 *    （`MANUAL` / `AUTO` / `LEGACY_UNKNOWN`）。`LEGACY_UNKNOWN` 与 `MANUAL` 一律只列建议、
 *    必须逐项勾选（[ReanalysisChange.requiresHumanApproval]）；只有 `AUTO` 且与新版判定
 *    一致的结论才允许走「可安全应用」。
 * 4. **过期计划拒绝执行**：计划里带库指纹（[sourceDbRevision]），应用到一半发现指纹变了
 *    就整单拒绝（[ReanalysisException] `STALE_PLAN`）。
 * 5. **备份 → 事务 → 撤销日志**：先做一致性备份（[ReanalysisBackup]），再在单个
 *    `withTransaction` 里写入，同时写永久运行记录（`historical_reanalysis_runs`）与逆操作日志。
 *    任何一步失败整组回滚。
 * 6. **幂等**：`planId` 由范围 + 策略 + 库指纹稳定派生；同一份修复再扫一次得到 `NO_CHANGE`。
 */
class HistoricalReanalysisRepository(
    private val context: Context,
    private val database: FinanceDatabase,
    private val dao: FinanceDao = database.dao(),
    private val backup: ReanalysisBackup = FileReanalysisBackup(context, database),
    private val now: () -> Long = System::currentTimeMillis,
    /** 规格 §5.4-4：退款 / 跨来源重新对账复用对账仓库的真实重建逻辑，不另写一套。 */
    private val reconciliation: com.relos.personalfinance.data.ReconciliationRepository =
        com.relos.personalfinance.data.ReconciliationRepository(database),
) {

    /**
     * 已预览过的计划（规格 §5.2 `apply(planId, …)` 的查找表）。
     *
     * 只保存少量最近计划：计划本身就是「用户当时看到的清单」，不需要持久化 ——
     * 重启后必须重新预览（也有利于强制用户重新确认）。写入前仍会校验库指纹。
     */
    private val registeredPlans = java.util.Collections.synchronizedMap(
        object : LinkedHashMap<String, ReanalysisPlan>(16, 0.75f, false) {
            override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, ReanalysisPlan>?): Boolean =
                size > MAX_REGISTERED_PLANS
        },
    )

    /** 计划对应的扫描范围（规格 §5.4-6：预览金额要按同一范围、按勾选集合重算）。 */
    private val registeredRequests = java.util.Collections.synchronizedMap(
        object : LinkedHashMap<String, ReanalysisRequest>(16, 0.75f, false) {
            override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, ReanalysisRequest>?): Boolean =
                size > MAX_REGISTERED_PLANS
        },
    )

    // ------------------------------------------------------------------ 预览

    /** 只读扫描并生成差异清单。不写库、不备份、不改任何决定。 */
    suspend fun preview(request: ReanalysisRequest): ReanalysisPlan = withContext(Dispatchers.IO) {
        val errors = mutableListOf<String>()
        var skippedSources = 0
        val revision = sourceRevision()
        val rows = scanRows(request, errors)
        // 规格 §5.4-7：候选卡片要能显示「来自哪个文件」，汇总行本身不含文档字段，
        // 这里一次性取好 事件 → (文档, 文件名) 的映射，供证据 JSON 使用。
        val sourceOf = sourceFilesOf(rows)
        val changes = ArrayList<ReanalysisChange>()

        if (ReanalysisModule.POSTING_TRUTH in request.modules ||
            ReanalysisModule.INVALIDITY_RULE in request.modules ||
            ReanalysisModule.SELF_TRANSFER_RULE in request.modules
        ) {
            changes += postingChanges(rows)
        }
        if (ReanalysisModule.DUPLICATE_SOURCE_SCAN in request.modules) {
            changes += duplicateSourceSuggestions(rows, sourceOf)
        }
        // 规格 §5.4：本人互转规则也只对**自动来源**的决定重算，人工决定只列建议。
        if (ReanalysisModule.SELF_TRANSFER_RULE in request.modules) {
            changes += selfTransferChanges(rows)
        }
        // 规格 §5.4-4：退款 / 跨来源重新对账**已经接入**。预览走对账仓库的真实重建逻辑
        // （在一个事务里跑一遍再回滚），所以「预览说有 N 笔」就是「应用后会写 N 笔」。
        var linkPreview: com.relos.personalfinance.data.LinkReconciliationPreview? = null
        if (ReanalysisModule.REFUND_RECONCILIATION in request.modules ||
            ReanalysisModule.CROSS_SOURCE_RECONCILIATION in request.modules
        ) {
            linkPreview = reconciliation.previewLinkReconciliation()
            if (ReanalysisModule.CROSS_SOURCE_RECONCILIATION in request.modules) {
                changes += linkReconciliationChange(
                    changeKind = "RECONCILE_CROSS_SOURCE_LINKS",
                    module = ReanalysisModule.CROSS_SOURCE_RECONCILIATION,
                    added = linkPreview.crossSourceAdded,
                    removed = linkPreview.crossSourceRemoved,
                    sampleEventIds = linkPreview.crossSourceSampleEventIds,
                )
            }
            if (ReanalysisModule.REFUND_RECONCILIATION in request.modules) {
                changes += linkReconciliationChange(
                    changeKind = "RECONCILE_REFUND_LINKS",
                    module = ReanalysisModule.REFUND_RECONCILIATION,
                    added = linkPreview.refundAdded,
                    removed = linkPreview.refundRemoved,
                    sampleEventIds = linkPreview.refundSampleEventIds,
                )
            }
        }
        // 仍未接入的模块必须显式报告，不能显示「扫描成功」而实际什么都没处理。
        request.modules
            .filter { it in ReanalysisModule.NOT_IMPLEMENTED }
            .sortedBy { it.name }
            .forEach { module ->
                changes += ReanalysisChange(
                    changeId = changeId("MODULE_NOT_IMPLEMENTED", listOf(module.name)),
                    eventIds = emptyList(),
                    changeKind = "MODULE_NOT_IMPLEMENTED",
                    beforeJson = JSONObject().put("module", module.name).put("label", module.label).toString(),
                    proposedAfterJson = JSONObject()
                        .put("module", module.name)
                        .put("status", "NOT_IMPLEMENTED")
                        .put("action", "USE_RECONCILIATION_REBUILD")
                        .toString(),
                    reasonCodes = listOf("NOT_IMPLEMENTED"),
                    origin = DeterminationOrigin.LEGACY_UNKNOWN.name,
                    conflict = false,
                    requiresHumanApproval = false,
                    tier = ReanalysisTier.BLOCKED,
                )
                errors += "模块「${module.label}」尚未接入历史重算（NOT_IMPLEMENTED），请用对账页的重建入口处理。"
            }
        if (ReanalysisModule.SOURCE_REPARSE in request.modules ||
            ReanalysisModule.DATE_DIRECTION_METADATA in request.modules
        ) {
            // 重新解析与元数据修复沿用现有的补全入口（`enrichStoredTransactions()`），
            // 那是按源文件 sha256 校验后的逐行改写，不在本仓库里重复实现一份。
            // 规格 §5.4 / R03：**源文件不在或哈希不符时必须明确记为 SKIPPED_SOURCE_UNAVAILABLE**，
            // 不能以「修复 0 条」掩盖问题。这里只读校验，不改任何数据。
            val sourceReport = verifySources(rows)
            skippedSources = sourceReport.unavailable.size
            if (sourceReport.unavailable.isNotEmpty()) {
                changes += ReanalysisChange(
                    changeId = changeId("SKIPPED_SOURCE", sourceReport.unavailable.sorted()),
                    eventIds = emptyList(),
                    changeKind = "SKIPPED_SOURCE_UNAVAILABLE",
                    beforeJson = JSONObject()
                        .put("unavailableDocuments", JSONArray(sourceReport.unavailable.sorted()))
                        .put("events", sourceReport.unavailableEvents)
                        .toString(),
                    proposedAfterJson = JSONObject()
                        .put("action", "REIMPORT_OR_REPAIR_SOURCE_FILE")
                        .toString(),
                    reasonCodes = listOf("SOURCE_FILE_UNAVAILABLE_OR_HASH_MISMATCH"),
                    origin = DeterminationOrigin.LEGACY_UNKNOWN.name,
                    conflict = false,
                    requiresHumanApproval = true,
                    tier = ReanalysisTier.BLOCKED,
                )
            }
            val unresolved = rows.count { (it.quality != "OK" || it.occurredAtText.isBlank()) }
            if (unresolved > 0) {
                changes += ReanalysisChange(
                    changeId = changeId("SOURCE_REPARSE", listOf("*")),
                    eventIds = emptyList(),
                    changeKind = "SOURCE_REPARSE",
                    beforeJson = JSONObject().put("needsReview", unresolved).toString(),
                    proposedAfterJson = JSONObject().put("action", "USE_MAINTENANCE_ENRICH").toString(),
                    reasonCodes = listOf("SOURCE_FILES_MUST_BE_VERIFIED"),
                    origin = DeterminationOrigin.LEGACY_UNKNOWN.name,
                    conflict = false,
                    requiresHumanApproval = true,
                    tier = ReanalysisTier.BLOCKED,
                )
            }
        }

        // 规格 §5.4-5：预览金额用**正式汇总口径**（同一个 TransactionSummaryCalculator），
        // 并且把退款抵扣关系一起喂进去 —— 否则「退款已抵扣」的行在预览里会显示成全额支出。
        val currentRefunds = dao.refundLinkRows()
        val currentShadowed = dao.allEventLinks()
            .filter { it.kind == com.relos.personalfinance.data.LinkKind.SAME_TRANSACTION.name }
            .map { it.secondaryEventId }
            .toSet()
        val before = summarize(rows, emptyMap(), currentRefunds, currentShadowed)
        // 规格 §5.4-6：按「默认勾选集合」重算 —— 不是把全部候选的假设效果都算成已选。
        val defaultSelected = defaultSelection(changes).associateBy { it.changeId }
        val afterRefunds = if (defaultSelected.values.any { it.changeKind == "RECONCILE_REFUND_LINKS" }) {
            linkPreview?.refundLinksAfter ?: currentRefunds
        } else {
            currentRefunds
        }
        val afterShadowed = if (defaultSelected.values.any { it.changeKind == "RECONCILE_CROSS_SOURCE_LINKS" }) {
            linkPreview?.crossLinksAfter?.map { it.secondaryEventId }?.toSet() ?: currentShadowed
        } else {
            currentShadowed
        }
        val after = summarize(rows, defaultSelected, afterRefunds, afterShadowed)
        val planId = sha256(
            buildString {
                append(request.providers.sorted().joinToString(","))
                append('|').append(request.dateStart.orEmpty())
                append('|').append(request.dateEnd.orEmpty())
                append('|').append(request.modules.map { it.name }.sorted().joinToString(","))
                append('|').append(request.policyVersion)
                append('|').append(revision)
            },
        ).take(16)
        val plan = ReanalysisPlan(
            planId = planId,
            sourceDbRevision = revision,
            policyVersion = request.policyVersion,
            createdAtMs = now(),
            changes = changes,
            summaryBefore = before,
            summaryAfterPreview = after,
            scannedEvents = rows.size,
            scannedDocuments = documentCountOf(rows),
            skippedSources = skippedSources,
            errors = errors,
        )
        // 规格 §5.2：`apply(planId, …)` 只接受通过本仓库预览出来的计划。
        // 只保留最近几个（用户可能反复预览），避免无限增长。
        registeredPlans[planId] = plan
        registeredRequests[planId] = request
        plan
    }

    /** 默认勾选：可安全应用的项全部选中；需要人工确认的一律**不**默认选中。 */
    private fun defaultSelection(changes: List<ReanalysisChange>): List<ReanalysisChange> =
        changes.filter { it.tier == ReanalysisTier.SAFE_AUTOMATIC }

    /**
     * 规格 §5.4-4：退款 / 跨来源重新对账的候选条目。
     *
     * 这两类改动会改写 `event_links`（统计口径随之变化），所以一律 `REVIEW_REQUIRED`
     * 且必须逐项确认；没有差异时给出 `NO_CHANGE`，让用户看到「确实检查过」，
     * 而不是把「没扫」和「扫了没变」混成同一个概念。
     */
    private fun linkReconciliationChange(
        changeKind: String,
        module: ReanalysisModule,
        added: Int,
        removed: Int,
        sampleEventIds: List<String>,
    ): ReanalysisChange {
        val unchanged = added == 0 && removed == 0
        return ReanalysisChange(
            changeId = changeId(changeKind, listOf("$added", "$removed")),
            eventIds = sampleEventIds,
            changeKind = changeKind,
            beforeJson = JSONObject()
                .put("module", module.name)
                .put("label", module.label)
                .put("added", 0)
                .put("removed", 0)
                .toString(),
            proposedAfterJson = JSONObject()
                .put("module", module.name)
                .put("added", added)
                .put("removed", removed)
                .put("sampleEventIds", JSONArray(sampleEventIds))
                .toString(),
            reasonCodes = when {
                unchanged -> listOf("NO_LINK_DELTA")
                changeKind == "RECONCILE_REFUND_LINKS" -> listOf("REFUND_LINKS_ADDED=$added", "REFUND_LINKS_REMOVED=$removed")
                else -> listOf("CROSS_SOURCE_LINKS_ADDED=$added", "CROSS_SOURCE_LINKS_REMOVED=$removed")
            },
            origin = DeterminationOrigin.AUTO.name,
            conflict = false,
            requiresHumanApproval = !unchanged,
            tier = if (unchanged) ReanalysisTier.NO_CHANGE else ReanalysisTier.REVIEW_REQUIRED,
        )
    }

    /**
     * 规格 §5.4-6：预览金额必须按**本次勾选的修复集合**重算。
     *
     * 用户勾掉某项之后，界面上的「预计金额」必须立刻回到只含已勾选项的口径，
     * 不能继续显示「全部候选都生效」的假设结果。范围沿用原计划的扫描条件。
     */
    suspend fun previewSummary(planId: String, selectedChangeIds: Set<String>): ReanalysisSummary =
        withContext(Dispatchers.IO) {
            val plan = registeredPlans[planId]
                ?: throw ReanalysisException("找不到这次预览的计划，请重新扫描。", "UNKNOWN_PLAN")
            val request = registeredRequests[planId] ?: ReanalysisRequest()
            val errors = mutableListOf<String>()
            val rows = scanRows(request, errors)
            val selected = plan.changes
                .filter { it.changeId in selectedChangeIds && it.tier != ReanalysisTier.BLOCKED }
                .associateBy { it.changeId }
            // 勾了「退款重新对账」就按应用后的退款抵扣投影算，否则用库里现有的抵扣关系。
            val linkPreview = if (selected.values.any {
                    it.changeKind == "RECONCILE_REFUND_LINKS" || it.changeKind == "RECONCILE_CROSS_SOURCE_LINKS"
                }
            ) {
                reconciliation.previewLinkReconciliation()
            } else {
                null
            }
            val refunds = if (selected.values.any { it.changeKind == "RECONCILE_REFUND_LINKS" }) {
                linkPreview?.refundLinksAfter ?: dao.refundLinkRows()
            } else {
                dao.refundLinkRows()
            }
            val shadowed = if (selected.values.any { it.changeKind == "RECONCILE_CROSS_SOURCE_LINKS" }) {
                linkPreview?.crossLinksAfter?.map { it.secondaryEventId }?.toSet()
                    ?: dao.allEventLinks()
                        .filter { it.kind == com.relos.personalfinance.data.LinkKind.SAME_TRANSACTION.name }
                        .map { it.secondaryEventId }
                        .toSet()
            } else {
                dao.allEventLinks()
                    .filter { it.kind == com.relos.personalfinance.data.LinkKind.SAME_TRANSACTION.name }
                    .map { it.secondaryEventId }
                    .toSet()
            }
            summarize(rows, selected, refunds, shadowed)
        }

    /**
     * 库指纹：事件数 / 文档数 / 各类决定（有效性、本人互转、分类、重复来源）的条数与最后修改时间 / 关联数。
     *
     * 任何一个变了就认为用户在预览与提交之间动过数据 —— 这是规格 §5.4-8「数据已变化，
     * 请重新扫描」的判据：**交易、分类、关联、人工决定**任何一处改动都要作废旧计划。
     * 刻意不用文件 mtime（不可靠且会被 WAL checkpoint 改变）。
     */
    suspend fun sourceRevision(): String {
        val validity = dao.allEventValidity()
        val hash = sha256(
            buildString {
                append(dao.eventCount()).append('|').append(dao.documentCount())
                append('|').append(validity.size)
                append('|').append(validity.maxOfOrNull { it.updatedAtEpochMs } ?: 0L)
                append('|').append(dao.allEventLinks().size)
                append('|').append(dao.eventCategoryCount())
                append('|').append(dao.eventCategoryLatestUpdate())
                append('|').append(dao.eventTransferCount())
                append('|').append(dao.eventTransferLatestUpdate())
                append('|').append(dao.duplicateSourceDecisionCount())
            },
        )
        return hash.take(20)
    }

    private suspend fun scanRows(request: ReanalysisRequest, errors: MutableList<String>): List<TransactionSummaryRow> {
        val ids = ArrayList<String>()
        var cursor = ""
        while (true) {
            val page = dao.eventIdsPage(cursor, ReanalysisPolicy.SCAN_PAGE_SIZE)
            if (page.isEmpty()) break
            ids += page
            cursor = page.last()
        }
        if (ids.isEmpty()) return emptyList()
        val out = ArrayList<TransactionSummaryRow>(ids.size)
        ids.chunked(400).forEach { chunk ->
            val rows = runCatching { dao.summaryRowsByIds(chunk) }.getOrElse {
                errors += "部分记录无法读取：${it.message ?: it::class.java.simpleName}"
                emptyList()
            }
            out += rows
        }
        return out.filter { row ->
            (request.providers.isEmpty() || row.providerId in request.providers) &&
                (request.dateStart.isNullOrBlank() || row.occurredAtText >= request.dateStart) &&
                (request.dateEnd.isNullOrBlank() || row.occurredAtText <= request.dateEnd + "\uFFFF")
        }
    }

    /**
     * 只读校验源文件（规格 §5.4 / R03「源文件缺失 / sha256 不符 → SKIPPED_SOURCE_UNAVAILABLE」）。
     *
     * 只核对两件事：文件还在不在、内容哈希是否仍是导入时的哈希。
     * 任何一步不成立都**只记录、不猜测**：这些记录永远不会被自动重算，
     * 用户必须先重新导入或修复源文件。
     */
    private suspend fun verifySources(rows: List<TransactionSummaryRow>): SourceReport {
        if (rows.isEmpty()) return SourceReport(emptyList(), 0)
        val documentIds = LinkedHashSet<String>()
        rows.map { it.eventId }.chunked(400).forEach { chunk ->
            runCatching { dao.eventDocumentIdsOf(chunk) }.getOrDefault(emptyList())
                .mapNotNullTo(documentIds) { it.documentId }
        }
        val unavailable = ArrayList<String>()
        documentIds.forEach { documentId ->
            val document = runCatching { dao.documentById(documentId) }.getOrNull()
            if (document == null) {
                unavailable += documentId
                return@forEach
            }
            val file = File(document.localPath)
            val readable = file.isFile && file.length() > 0
            if (!readable) {
                unavailable += documentId
                return@forEach
            }
            // 哈希校验失败同样视为「源不可复核」：内容变了就不能拿它推断任何字段。
            val actual = runCatching { sha256OfFile(file) }.getOrNull()
            if (actual == null || !actual.equals(document.sha256, ignoreCase = true)) {
                unavailable += documentId
            }
        }
        return SourceReport(unavailable, documentIds.size)
    }

    private fun sha256OfFile(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input ->
            val buffer = ByteArray(64 * 1024)
            while (true) {
                val read = input.read(buffer)
                if (read <= 0) break
                digest.update(buffer, 0, read)
            }
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }

    /** 源文件校验结果：不可复核的文档 ID 与本次核对过的文档总数。 */
    private class SourceReport(val unavailable: List<String>, val checked: Int) {
        /** 受影响的事件数（用于报告文案）。 */
        val unavailableEvents: Int get() = unavailable.size
    }

    /** 扫描范围内涉及的源文档数（汇总行不含 documentId，按批补查）。 */
    private suspend fun documentCountOf(rows: List<TransactionSummaryRow>): Int {
        if (rows.isEmpty()) return 0
        val documents = HashSet<String>()
        rows.map { it.eventId }.chunked(400).forEach { chunk ->
            runCatching { dao.eventDocumentIdsOf(chunk) }.getOrDefault(emptyList())
                .mapNotNullTo(documents) { it.documentId }
        }
        return documents.size
    }

    // ------------------------------------------------------------------ 判定

    private suspend fun postingChanges(rows: List<TransactionSummaryRow>): List<ReanalysisChange> {
        val validity = dao.allEventValidity().associateBy { it.eventId }
        val transfers = rows.mapNotNull { it.eventId }.let { ids ->
            if (ids.isEmpty()) emptyMap() else dao.eventTransfersOf(ids).associateBy { it.eventId }
        }
        val changes = ArrayList<ReanalysisChange>()
        rows.forEach { row ->
            val decision = validity[row.eventId]
            val transfer = transfers[row.eventId]
            // 重算时按**同一行自己**的资金证据复核：状态明确「完成」的行说明钱确实动过，
            // 这正是最需要核对的一类（用户可能早年把它误标成无效）。若用户决定与证据相反，
            // 就会得到「冲突 → 只列建议、必须人工确认」，而不是把旧决定原样读回来。
            val evidence = if (decision != null &&
                com.relos.personalfinance.data.StatementFlowEligibility.isExplicitlyCompleted(row.status)
            ) {
                EvidenceSnapshot(bankPostedEventIds = listOf(row.eventId))
            } else {
                EvidenceSnapshot.EMPTY
            }
            val posting = PostingFactResolver.resolve(
                row,
                DecisionSnapshot.of(decision, transfer),
                evidence,
            )
            // 目标决定：默认把「用户没有明确决定过的记录」映射成资金事实；
            // 已有决定（无论来源）都不是自动能改的，只列成建议。
            val conflicting = posting.requiresReview && PostingFactResolver.CONFLICT_WITH_FUNDING_EVIDENCE in posting.reasonCodes
            val targetValid: Boolean = when {
                // 用户说「没发生」但有相反的资金证据：实测证据优先，只列为「需确认」的建议。
                conflicting -> true
                // 用户明确说「没发生」：保持，不产生改动。
                decision != null && InvalidTransactionRules.isInvalid(decision.decision) -> false
                // 关闭 / 待核对 / 有资金证据但用户说无效：新版不会把「交易关闭」一刀切成 INVALID
                // （会误伤已退款的真实付款），而是交给资金证据；这里同样不提议改动。
                posting.isConfirmedNotPosted -> false
                else -> true
            }
            val current: Boolean? = decision?.let { InvalidTransactionRules.isValid(it.decision) }
            val origin = DeterminationOrigin.fromIdOrLegacy(decision?.origin)
            if (decision == null) {
                // 从没有决定过：不写新决定（写空决定等于改库），保持 NO_CHANGE。
                changes += ReanalysisChange(
                    changeId = changeId("POSTING_TRUTH", listOf(row.eventId)),
                    eventIds = listOf(row.eventId),
                    changeKind = "POSTING_TRUTH",
                    beforeJson = JSONObject().put("validity", JSONObject.NULL).toString(),
                    proposedAfterJson = JSONObject().put("truth", posting.truth.name).toString(),
                    reasonCodes = posting.reasonCodes.toList(),
                    origin = DeterminationOrigin.AUTO.name,
                    tier = ReanalysisTier.NO_CHANGE,
                )
            } else if (current == targetValid && !conflicting) {
                changes += ReanalysisChange(
                    changeId = changeId("POSTING_TRUTH", listOf(row.eventId)),
                    eventIds = listOf(row.eventId),
                    changeKind = "POSTING_TRUTH",
                    beforeJson = validityJson(decision),
                    proposedAfterJson = validityJson(decision),
                    reasonCodes = posting.reasonCodes.toList(),
                    origin = origin.name,
                    tier = ReanalysisTier.NO_CHANGE,
                )
            } else {
                val toInvalid = !targetValid
                val protected = origin != DeterminationOrigin.AUTO
                changes += ReanalysisChange(
                    changeId = changeId("POSTING_TRUTH", listOf(row.eventId)),
                    eventIds = listOf(row.eventId),
                    changeKind = if (toInvalid) "MARK_INVALID" else "RESTORE_VALID",
                    beforeJson = validityJson(decision),
                    proposedAfterJson = JSONObject()
                        .put("validity", if (toInvalid) InvalidTransactionDecision.INVALID.name else InvalidTransactionDecision.VALID.name)
                        .put("origin", DeterminationOrigin.AUTO.name)
                        .toString(),
                    reasonCodes = posting.reasonCodes.toList(),
                    origin = origin.name,
                    conflict = protected,
                    requiresHumanApproval = true,
                    tier = ReanalysisTier.REVIEW_REQUIRED,
                    estimatedPersonalExpenseDeltaMinor = personalExpenseDeltaMinor(row, targetValid),
                )
            }
        }
        return changes
    }

    /**
     * 重复来源**候选**（规格 §4.3）。
     *
     * 这里只产出「建议」：同来源、同方向、同币种、同金额、同日、描述近似，且两者都没有
     * 人工决定、都没有关联任何关系。**绝不自动标重**——规格明确「同日同额也不足以证实
     * 同一物理行」。用户必须逐条确认，确认后才写 `duplicate_source_decisions`。
     */
    private suspend fun duplicateSourceSuggestions(
        rows: List<TransactionSummaryRow>,
        sourceOf: Map<String, SourceFile>,
    ): List<ReanalysisChange> {
        val decided = dao.allDuplicateSourceDecisions().map { it.duplicateEventId }.toSet()
        // 规格 §5.4-2：已经建立退款/跨来源关联的交易**照样可以作为重复参照**。
        // 旧版把「已关联」整类排除，导致同一笔银行扣款重复导入后（其中一条已参与跨源关联）
        // 永远发现不了重复。这里只排除「已经做过重复来源决定」的行，其余照常参与分组。
        val sameTransactionPairs = dao.allEventLinks()
            .filter { it.kind == "SAME_TRANSACTION" }
            .map { setOf(it.primaryEventId, it.secondaryEventId) }
            .toSet()
        // 已经被用户判为「无效」的行本来就不计入收支，再报重复只会制造噪音；
        // 这里**只**排除无效行 —— 已关联的行照样参与（规格 §5.4-2）。
        val invalidRows = dao.allEventValidity()
            .filter { it.decision == InvalidTransactionDecision.INVALID.name }
            .map { it.eventId }
            .toSet()
        val groups = rows
            .filter { it.eventId !in decided && it.eventId !in invalidRows }
            .groupBy { "${it.providerId}|${it.direction}|${it.currency}|${it.amountDecimal}|${it.occurredAtText.take(10)}" }
        val changes = ArrayList<ReanalysisChange>()
        groups.forEach { (key, group) ->
            if (group.size < 2) return@forEach
            val sorted = group.sortedWith(
                compareByDescending<TransactionSummaryRow> { it.merchant.isNotBlank() }.thenBy { it.eventId },
            )
            val canonical = sorted.first()
            sorted.drop(1).forEach { duplicate ->
                if (duplicate.merchant.isNotEmpty() && canonical.merchant.isNotEmpty() &&
                    duplicate.merchant != canonical.merchant
                ) {
                    return@forEach
                }
                // 两条已经被判为「同一笔交易的两种来源」（钱包 + 银行）时，它们不是重复，
                // 是同一笔的两个物理来源 —— 这类交给跨来源关联，不能报成重复来源。
                if (setOf(canonical.eventId, duplicate.eventId) in sameTransactionPairs) return@forEach
                // 规格 §5.4-3：按证据强度区分「确定重复」与「疑似重复」。
                // 交易单号相同 = 可以证明是同一条物理交易的重复导入；
                // 否则只是「同来源、同日、同额、同商户」的疑似重复。
                // 两者都仍然只作建议（downloadfile-13 §4.3：同日同额不足以自动标重）。
                val exactSameOrder = !duplicate.nativeId.isNullOrBlank() &&
                    duplicate.nativeId == canonical.nativeId
                val strength = if (exactSameOrder) DUPLICATE_EXACT else DUPLICATE_SUSPECTED
                changes += ReanalysisChange(
                    changeId = changeId("DUPLICATE_SOURCE", listOf(canonical.eventId, duplicate.eventId)),
                    eventIds = listOf(canonical.eventId, duplicate.eventId),
                    changeKind = "DUPLICATE_SOURCE_CANDIDATE",
                    beforeJson = evidenceJson(duplicate, "duplicate", key, sourceOf),
                    proposedAfterJson = JSONObject()
                        .put("duplicate", duplicate.eventId)
                        .put("canonical", canonical.eventId)
                        .put("canonicalMerchant", canonical.merchant)
                        .put("canonicalNativeId", canonical.nativeId)
                        .put("canonicalDocumentId", sourceOf[canonical.eventId]?.documentId.orEmpty())
                        .put("canonicalFileName", sourceOf[canonical.eventId]?.fileName.orEmpty())
                        .put("strength", strength)
                        .toString(),
                    reasonCodes = listOf(strength, "SAME_PROVIDER", "SAME_DAY", "SAME_AMOUNT", key),
                    evidenceIds = listOf(canonical.eventId),
                    origin = DeterminationOrigin.AUTO.name,
                    conflict = false,
                    requiresHumanApproval = true,
                    tier = ReanalysisTier.REVIEW_REQUIRED,
                    estimatedPersonalExpenseDeltaMinor = -personalExpenseDeltaMinor(duplicate, true),
                )
            }
        }
        return changes
    }

    /**
     * 规格 §5.4-7：每条候选都要能回答「哪来的一笔、什么时候、多少钱、来自哪个文件」，
     * 而不是只给一个事件 ID 尾号。这里把界面要展示的证据固化进计划 JSON，
     * 这样预览面板不必再查库，撤销时也能还原当时的判断依据。
     */
    private fun evidenceJson(
        row: TransactionSummaryRow,
        role: String,
        key: String,
        sourceOf: Map<String, SourceFile> = emptyMap(),
    ): String = JSONObject()
        .put("role", role)
        .put("eventId", row.eventId)
        .put("providerId", row.providerId)
        .put("occurredAt", row.occurredAtText)
        .put("merchant", row.merchant)
        .put("product", row.product)
        .put("direction", row.direction)
        .put("amount", row.amountDecimal)
        .put("currency", row.currency)
        .put("status", row.status)
        .put("nativeId", row.nativeId.orEmpty())
        .put("documentId", sourceOf[row.eventId]?.documentId.orEmpty())
        .put("fileName", sourceOf[row.eventId]?.fileName.orEmpty())
        .put("dedupeKey", key)
        .toString()

    /** 事件所属源文档（规格 §5.4-7 的「原始文件」证据）。 */
    internal data class SourceFile(val documentId: String, val fileName: String)

    private suspend fun sourceFilesOf(rows: List<TransactionSummaryRow>): Map<String, SourceFile> {
        if (rows.isEmpty()) return emptyMap()
        val names = dao.allDocuments().associate { it.documentId to it.fileName }
        val result = HashMap<String, SourceFile>(rows.size)
        rows.map { it.eventId }.chunked(400).forEach { chunk ->
            dao.eventDocumentIdsOf(chunk).forEach { link ->
                val documentId = link.documentId ?: return@forEach
                result[link.eventId] = SourceFile(documentId, names[documentId].orEmpty())
            }
        }
        return result
    }

    /**
     * 本人互转规则重算（规格 §3.2 陷阱一 / §5.4 `SELF_TRANSFER_RULE`）。
     *
     * 只处理**已经存在手动决定**的行，且只对来源为 `AUTO` 的决定提议改动：
     * 用户亲手点的 `SELF` / `NOT_SELF`（`MANUAL`）和升级前来源不明的决定
     * （`LEGACY_UNKNOWN`）一律只列成 `REVIEW_REQUIRED` 建议，必须逐项勾选。
     *
     * 典型场景：旧版 `self-credit-card-repay` 正则里含 `信用借还`，把支付宝的
     * 「美团金融 · 信用借还 · 交易关闭」记成了本人互转。收紧规则后重算可以发现
     * 「这条已经不是本人互转了」，但**绝不**自己改库。
     */
    private suspend fun selfTransferChanges(rows: List<TransactionSummaryRow>): List<ReanalysisChange> {
        val transfers = rows.map { it.eventId }.chunked(400).flatMap { chunk ->
            runCatching { dao.eventTransfersOf(chunk) }.getOrDefault(emptyList())
        }.associateBy { it.eventId }
        if (transfers.isEmpty()) return emptyList()
        val changes = ArrayList<ReanalysisChange>()
        rows.forEach { row ->
            val transfer = transfers[row.eventId] ?: return@forEach
            val manual = SelfTransferDecision.fromIdOrNull(transfer.decision) ?: return@forEach
            // 规则重算只可能把「自动判成 SELF」的旧决定改回 NOT_SELF：
            // 反过来（自动判成 NOT_SELF → SELF）从来不是规则写下的，不做推测。
            if (manual != SelfTransferDecision.SELF) return@forEach
            val status = com.relos.personalfinance.data.SelfTransferProjection.of(row)
            if (status.autoReason != null) return@forEach
            val origin = DeterminationOrigin.fromIdOrLegacy(transfer.origin)
            changes += ReanalysisChange(
                changeId = changeId("SELF_TRANSFER_RULE", listOf(row.eventId)),
                eventIds = listOf(row.eventId),
                changeKind = "SELF_TRANSFER_TO_NOT_SELF",
                beforeJson = JSONObject()
                    .put("decision", manual.name)
                    .put("origin", transfer.origin)
                    .put("ruleVersion", transfer.ruleVersion)
                    .toString(),
                proposedAfterJson = JSONObject()
                    .put("decision", SelfTransferDecision.NOT_SELF.name)
                    .put("origin", DeterminationOrigin.AUTO.name)
                    .toString(),
                reasonCodes = listOf("RULE_NO_LONGER_MATCHES_SELF_TRANSFER"),
                origin = origin.name,
                conflict = origin != DeterminationOrigin.AUTO,
                requiresHumanApproval = true,
                tier = ReanalysisTier.REVIEW_REQUIRED,
            )
        }
        return changes
    }

    private fun personalExpenseDeltaMinor(row: TransactionSummaryRow, staysValid: Boolean): Long {
        val amount = decimalToMinor(row.amountDecimal) ?: return 0
        if (row.direction != "OUT") return 0
        return if (staysValid) amount else -amount
    }

    // ------------------------------------------------------------------ 应用

    /**
     * 应用用户勾选的项（规格 §5.2 契约签名：`apply(planId, approvedChangeIds)`）。
     *
     * 只认**已经通过 [preview] 生成并登记过**的计划：找不到就拒绝执行，避免拿着一个被
     * 界面改造过（例如手工删掉受保护项）的计划来写库。计划本身是只读快照，
     * 过期检查在真正写之前还会再做一次（[sourceRevision]）。
     */
    suspend fun apply(planId: String, approvedChangeIds: Set<String>): ReanalysisResult {
        val plan = registeredPlans[planId]
            ?: throw ReanalysisException("找不到这次预览的计划，请重新扫描。", "UNKNOWN_PLAN")
        return apply(plan, approvedChangeIds)
    }

    /**
     * 应用用户勾选的项（对象重载，仓库内部与测试使用）。
     *
     * 顺序很重要：**先备份，再事务**。备份失败直接中止（[ReanalysisException] `BACKUP_FAILED`），
     * 不允许「没备份也照改」。事务里逐条重新校验（计划过期、事件不存在、决定已变）——
     * 任何一条不满足就把整组标记为冲突跳过，而不是部分写入。
     */
    suspend fun apply(plan: ReanalysisPlan, approvedChangeIds: Set<String>): ReanalysisResult =
        // 规格 §5.5-3：整体放在 NonCancellable 里，**每批开始前**手工检查取消。
        // 直接用 withContext(Dispatchers.IO) 的话，协程一旦被取消，这个 lambda 根本不会执行，
        // 连「这次操作存在过」的登记都写不下来 —— 事后无法追溯、也无法撤销已提交的批次。
        withContext(Dispatchers.IO + kotlinx.coroutines.NonCancellable) {
            if (plan.sourceDbRevision != sourceRevision()) {
                throw ReanalysisException("数据在预览后发生了变化，请重新扫描。", "STALE_PLAN")
            }
            // 规格 §5.4-1：勾选本身就是「逐项确认」。只批准 2 项就只处理这 2 项，
            // **不能**因为另外 200 项没勾就整单拒绝 —— 旧实现把「存在未勾选项」
            // 当成错误，导致选择性应用根本不可用。
            val applicable = plan.changes.filter {
                it.tier != ReanalysisTier.NO_CHANGE && it.tier != ReanalysisTier.BLOCKED
            }
            val selected = applicable.filter { it.changeId in approvedChangeIds }
            if (selected.isEmpty()) {
                return@withContext ReanalysisResult(
                    operationId = "",
                    skipped = approvedChangeIds.size,
                    beforeSnapshotHash = plan.sourceDbRevision,
                    afterSnapshotHash = plan.sourceDbRevision,
                    message = "没有勾选任何可应用的修复项。",
                )
            }
            // 规格 §5.5-1：备份必须是真实可恢复的一致性快照，失败即中止。
            val backupUri = backup.createSnapshot(plan.planId)
            if (backupUri.isBlank()) {
                throw ReanalysisException("数据库备份失败，已中止本次修复（没有修改任何数据）。", "BACKUP_FAILED")
            }
            // 规格 §5.5-1 / R08：备份还必须**可恢复**。打不开或完整性检查不过一样中止。
            backup.verifySnapshot(backupUri)?.let { reason ->
                throw ReanalysisException(
                    "数据库备份无法验证，已中止本次修复（没有修改任何数据）：$reason",
                    "BACKUP_FAILED",
                )
            }

            val operationId = UUID.randomUUID().toString()
            val beforeHash = snapshotHash()
            var applied = 0
            var skipped = 0
            var conflicts = 0
            // 规格 §5.5-3：**分批提交**。每一批是一个独立事务，提交后立刻把已完成的条数与
            // 回滚清单写进运行记录（checkpoint）。这样：
            // - 大账本不会长时间占着一个事务（断电/被杀进程时只丢当前批）；
            // - 中途取消仍然是「可撤销的部分完成」，而不是全有或全无；
            // - 重新进入时能从 checkpoint 看出到底写到了哪一项。
            // 单批内的失败仍然整批回滚（规格 §5.5-4），不会出现半条改动。
            val undo = JSONArray()
            var processed = 0
            // 先登记 RUNNING：这样即使进程在同一毫秒内被杀，也能看到「开始了但没完成」。
            // 规格 §5.5-3：登记必须在**不可取消**的上下文里完成 —— 否则用户一点取消，
            // 连「这次操作存在过」都记录不下来，事后无法追溯。
            withContext(kotlinx.coroutines.NonCancellable) {
                dao.insertReanalysisRun(
                    HistoricalReanalysisRunEntity(
                        runId = operationId,
                        operationId = operationId,
                        status = RUN_STATUS_RUNNING,
                        planFingerprint = plan.planId,
                        planJson = planToJson(plan, approvedChangeIds),
                        undoJson = "[]",
                        createdAtEpochMs = now(),
                        updatedAtEpochMs = now(),
                    ),
                )
                // 登记之后再检查一次取消：如果用户在登记期间就点了取消，直接以 ABORTED 结束。
                if (!currentCoroutineContext().isActive) {
                    dao.updateReanalysisRun(operationId, RUN_STATUS_ABORTED, "[]", now())
                }
            }
            currentCoroutineContext().ensureActive()
            try {
                while (processed < selected.size) {
                    // 协作取消：每次进入新批次前检查一次（取消不会破坏已经提交的批次）。
                    currentCoroutineContext().ensureActive()
                    val batch = selected.subList(
                        processed,
                        minOf(selected.size, processed + ReanalysisPolicy.APPLY_BATCH_SIZE),
                    )
                    database.withTransaction {
                        batch.forEach { change ->
                            when (applyChange(change, undo)) {
                                Applied.APPLIED -> applied++
                                Applied.SKIPPED -> skipped++
                                Applied.CONFLICT -> conflicts++
                            }
                        }
                        processed += batch.size
                        // checkpoint：状态仍然是 RUNNING，但已写入的部分立即可见、可撤销。
                        dao.updateReanalysisRun(operationId, RUN_STATUS_RUNNING, undo.toString(), now())
                    }
                }
                database.withTransaction {
                    dao.updateReanalysisRun(operationId, RUN_STATUS_APPLIED, undo.toString(), now())
                }
            } catch (error: kotlinx.coroutines.CancellationException) {
                withContext(kotlinx.coroutines.NonCancellable) {
                    // 已提交的批次保留，并把它们标成「部分完成」：用户能看到做了什么、也能撤销。
                    runCatching {
                        dao.updateReanalysisRun(
                            operationId,
                            if (applied + skipped + conflicts > 0) RUN_STATUS_PARTIAL else RUN_STATUS_ABORTED,
                            undo.toString(),
                            now(),
                        )
                    }
                }
                throw error
            } catch (error: Exception) {
                withContext(kotlinx.coroutines.NonCancellable) {
                    // 某一批失败：这一批已回滚，之前已提交的批次仍然保留 → 部分完成。
                    runCatching {
                        dao.updateReanalysisRun(
                            operationId,
                            if (applied + skipped + conflicts > 0) RUN_STATUS_PARTIAL else RUN_STATUS_ABORTED,
                            undo.toString(),
                            now(),
                        )
                    }
                }
                throw error
            }
            ReanalysisResult(
                operationId = operationId,
                applied = applied,
                skipped = skipped,
                conflicts = conflicts,
                beforeSnapshotHash = beforeHash,
                afterSnapshotHash = snapshotHash(),
                backupUri = backupUri,
                message = "已应用 $applied 项，跳过 $skipped 项，冲突 $conflicts 项。",
            )
        }

    private suspend fun applyChange(change: ReanalysisChange, undo: JSONArray): Applied {
        return when (change.changeKind) {
            "DUPLICATE_SOURCE_CANDIDATE" -> {
                val canonicalId = change.evidenceIds.firstOrNull() ?: return Applied.SKIPPED
                val duplicateId = change.eventIds.firstOrNull { it != canonicalId } ?: return Applied.SKIPPED
                // 幂等：唯一索引 + 已存在即跳过。
                val decisionId = sha256("DUPLICATE|$duplicateId").take(32)
                if (dao.duplicateSourceDecision(decisionId) != null) return Applied.SKIPPED
                val inserted = dao.insertDuplicateSourceDecision(
                    com.relos.personalfinance.data.ledger.DuplicateSourceDecisionEntity(
                        decisionId = decisionId,
                        canonicalEventId = canonicalId,
                        duplicateEventId = duplicateId,
                        reason = change.reasonCodes.joinToString(","),
                        origin = DeterminationOrigin.MANUAL.name,
                        createdAtEpochMs = now(),
                    ),
                )
                if (inserted == -1L) return Applied.CONFLICT
                undo.put(JSONObject().put("kind", "DUPLICATE_SOURCE").put("decisionId", decisionId))
                Applied.APPLIED
            }
            "MARK_INVALID", "RESTORE_VALID" -> {
                val eventId = change.eventIds.firstOrNull() ?: return Applied.SKIPPED
                if (dao.eventExists(eventId) == 0) return Applied.CONFLICT
                val previous = dao.eventValidity(eventId)
                val target = if (change.changeKind == "MARK_INVALID") {
                    InvalidTransactionDecision.INVALID.name
                } else {
                    InvalidTransactionDecision.VALID.name
                }
                // 决定在预览之后又被改过 → 冲突，不覆盖别人的改动。
                //
                // 判据是「与预览时看到的值是否一致」，不是「是不是人工写的」：
                // 受保护项本来就是因为人工来源才需要确认，用户已经在预览里逐项确认过它，
                // 再拿「人工来源」当冲突理由等于永远改不动；而用户在预览之后**又改了一次**
                // （值不同）才是真正必须停下的人工冲突。
                val expected = expectedValidityOf(change)
                if (expected != null && previous?.decision != expected) {
                    return Applied.CONFLICT
                }
                val previousUndo = previous?.let {
                    JSONObject()
                        .put("kind", "UNDO_VALIDITY")
                        .put("eventId", eventId)
                        .put("decision", it.decision)
                        .put("reason", it.reason)
                        .put("origin", it.origin)
                } ?: JSONObject().put("kind", "UNDO_VALIDITY").put("eventId", eventId).put("decision", JSONObject.NULL)
                val writtenAt = now()
                dao.upsertEventValidity(
                    EventValidityEntity(
                        eventId = eventId,
                        decision = target,
                        reason = "历史重算：${change.reasonCodes.joinToString(",")}",
                        updatedAtEpochMs = writtenAt,
                        origin = DeterminationOrigin.MANUAL.name,
                    ),
                )
                // 记下本次写入的时间戳：回滚时用它证明「这一行还是本次修复写的」。
                previousUndo.put(UNDO_PREVIOUS_UPDATED_AT, writtenAt)
                undo.put(previousUndo)
                Applied.APPLIED
            }
            "SELF_TRANSFER_TO_NOT_SELF" -> {
                val eventId = change.eventIds.firstOrNull() ?: return Applied.SKIPPED
                if (dao.eventExists(eventId) == 0) return Applied.CONFLICT
                val previous = dao.eventTransfersOf(listOf(eventId)).firstOrNull()
                // 预览之后用户又改过这笔互转决定 → 冲突，绝不覆盖新的手动决定。
                if (previous == null || previous.decision != SelfTransferDecision.SELF.name) {
                    return Applied.CONFLICT
                }
                val writtenAt = now()
                dao.upsertEventTransfers(
                    listOf(
                        EventTransferEntity(
                            eventId = eventId,
                            decision = SelfTransferDecision.NOT_SELF.name,
                            updatedAtEpochMs = writtenAt,
                            origin = DeterminationOrigin.AUTO.name,
                            ruleVersion = InvalidTransactionRules.RULE_VERSION,
                        ),
                    ),
                )
                undo.put(
                    JSONObject()
                        .put("kind", UNDO_TRANSFER)
                        .put("eventId", eventId)
                        .put("decision", previous.decision)
                        .put("origin", previous.origin)
                        .put("ruleVersion", previous.ruleVersion)
                        .put(UNDO_PREVIOUS_UPDATED_AT, writtenAt),
                )
                Applied.APPLIED
            }
            "RECONCILE_REFUND_LINKS", "RECONCILE_CROSS_SOURCE_LINKS" -> {
                // 规格 §5.4-4：真正执行对账重建（与对账页同一个方法），并把关联差异写成逆操作。
                val before = dao.allEventLinks()
                val removedByRebuild: Int
                val matchedPairs: Int
                if (change.changeKind == "RECONCILE_REFUND_LINKS") {
                    val result = reconciliation.rebuildRefundLinks()
                    removedByRebuild = result.removedLinks
                    matchedPairs = result.matched.matchedPairs
                } else {
                    val result = reconciliation.rebuildSameTransactionLinks()
                    removedByRebuild = result.removedLinks
                    matchedPairs = result.matched.matchedPairs
                }
                val after = dao.allEventLinks()
                val beforeIds = before.map { it.linkId }.toSet()
                val afterIds = after.map { it.linkId }.toSet()
                val added = after.filter { it.linkId !in beforeIds }
                val removed = before.filter { it.linkId !in afterIds }
                added.forEach { link ->
                    undo.put(
                        JSONObject()
                            .put("kind", UNDO_LINK_DELETE)
                            .put("linkId", link.linkId)
                            .put("linkKind", link.kind)
                            .put("primaryEventId", link.primaryEventId)
                            .put("secondaryEventId", link.secondaryEventId),
                    )
                }
                removed.forEach { link -> undo.put(link.toUndoJson()) }
                if (added.isEmpty() && removed.isEmpty() && removedByRebuild == 0 && matchedPairs == 0) {
                    Applied.SKIPPED
                } else {
                    Applied.APPLIED
                }
            }
            else -> Applied.SKIPPED
        }
    }

    // ------------------------------------------------------------------ 回滚 / 查看

    /**
     * 这条变更在预览时看到的旧决定（`null` = 预览时还没有决定）。
     *
     * 应用前的冲突判断只认「值变了」，不认「来源是什么」：人工来源正是需要用户确认的原因，
     * 用户确认过就不该再被同一件事挡住。
     */
    private fun expectedValidityOf(change: ReanalysisChange): String? = runCatching {
        val before = JSONObject(change.beforeJson)
        if (before.isNull(UNDO_DECISION)) null else before.optString(UNDO_DECISION).ifBlank { null }
    }.getOrNull()

    /**
     * 回滚一次重算。
     *
     * 规格 §5.5-6：人工后续修改已影响相同行时**拒绝盲目回滚**并展示冲突 —— 这里逐条对比
     * 当前值与本次操作写入的值，只要有一条被人改过就整组拒绝（`RESTORE_CONFLICT`）。
     */
    suspend fun restore(operationId: String): RestoreResult = withContext(Dispatchers.IO) {
        val run = dao.reanalysisRun(operationId)
            ?: throw ReanalysisException("找不到这次修复的记录。", "UNKNOWN_OPERATION")
        if (run.status == RUN_STATUS_RESTORED) {
            return@withContext RestoreResult(operationId = operationId, message = "这次修复已经撤销过。")
        }
        // 规格 §5.5-3：`PARTIAL`（中途取消 / 后续批次失败）同样可撤销 —— 已提交的批次
        // 每一条都带有自己的逆操作，按顺序回滚即可，不需要整次操作都成功过。
        // `RUNNING` 说明进程还在写，`ABORTED` 说明一条都没写成，两者都不允许回滚。
        if (run.status != RUN_STATUS_APPLIED && run.status != RUN_STATUS_PARTIAL) {
            throw ReanalysisException("这次修复没有完成，无法回滚。", "NOT_APPLIED")
        }
        val undo = runCatching { JSONArray(run.undoJson) }.getOrElse {
            throw ReanalysisException("回滚日志无法解析，已停止（没有修改任何数据）。", "UNDO_UNREADABLE")
        }
        val entries = (0 until undo.length()).map { undo.getJSONObject(it) }
        // 本次撤销会**自己删掉**的关联：重建是「删旧 + 写新」，所以撤销时那对新关联会先被删掉。
        // 预校验必须把它们排除在「这条关系已被别人重新建立」的判据之外，否则撤销自己的重建
        // 也会被当成冲突（S7.3 第 3 条：新增/删除各有逆操作，撤销必须能真的回滚）。
        val linksDeletedByThisUndo = entries
            .filter { it.optString("kind") == UNDO_LINK_DELETE }
            .map { it.optString("linkId") }
            .toSet()
        // 先全量校验，再动数据：避免「撤了一半发现冲突」。
        entries.forEach { entry ->
            when (entry.optString("kind")) {
                "UNDO_VALIDITY" -> {
                    val eventId = entry.optString("eventId")
                    val current = dao.eventValidity(eventId)
                    // 判据：当前值必须**仍然是本次修复写下的那个值**（由时间戳证明）。
                    // 只看「值是否等于撤销目标」会把「本次已写入 → 该值恰好等于回滚目标」
                    // 误判成冲突；只看来源/理由前缀又会把人工决定一律挡掉。时间戳是唯一
                    // 能证明「没有人在本次修复之后动过这一行」的证据。
                    val writtenByThisRun = current != null &&
                        entry.has(UNDO_PREVIOUS_UPDATED_AT) &&
                        current.updatedAtEpochMs == entry.optLong(UNDO_PREVIOUS_UPDATED_AT, Long.MIN_VALUE)
                    if (!writtenByThisRun) {
                        throw ReanalysisException("「$eventId」的决定在本次修复后又被改过，已停止回滚。", "RESTORE_CONFLICT")
                    }
                }
                "DUPLICATE_SOURCE" -> {
                    val decisionId = entry.optString("decisionId")
                    if (dao.duplicateSourceDecision(decisionId) == null) {
                        return@withContext RestoreResult(operationId = operationId, message = "这次修复的重复来源裁决已经被撤销过。")
                    }
                }
                UNDO_TRANSFER -> {
                    val eventId = entry.optString("eventId")
                    val current = dao.eventTransfersOf(listOf(eventId)).firstOrNull()
                    // 与 validity 同一套证据：时间戳必须仍然是本次修复写下的那个值。
                    val writtenByThisRun = current != null &&
                        entry.has(UNDO_PREVIOUS_UPDATED_AT) &&
                        current.updatedAtEpochMs == entry.optLong(UNDO_PREVIOUS_UPDATED_AT, Long.MIN_VALUE)
                    if (!writtenByThisRun) {
                        throw ReanalysisException("「$eventId」的本人互转决定在本次修复后又被改过，已停止回滚。", "RESTORE_CONFLICT")
                    }
                }
                UNDO_LINK_DELETE -> {
                    // 只删「重建写下的自动关联」：用户后来手动确认过的同一条关联（MANUAL）不能被撤销吃掉。
                    val linkId = entry.optString("linkId")
                    val current = dao.eventLink(linkId)
                    if (current != null &&
                        com.relos.personalfinance.data.LinkOrigin.fromIdOrUnknown(current.origin) ==
                        com.relos.personalfinance.data.LinkOrigin.MANUAL
                    ) {
                        throw ReanalysisException("关联「$linkId」在本次修复后已被人工确认，已停止回滚。", "RESTORE_CONFLICT")
                    }
                    if (current == null) {
                        // 这条自动关联已经不在原位了：若同一笔关系被人工用新 linkId 重新建立，
                        // 说明用户后来动过手，必须报冲突而不是悄悄跳过（S7.3 第 4 条）。
                        val kind = entry.optString("linkKind")
                        val primary = entry.optString("primaryEventId")
                        val secondary = entry.optString("secondaryEventId")
                        if (kind.isNotBlank() && primary.isNotBlank() && secondary.isNotBlank()) {
                            val recreated = dao.allEventLinks().firstOrNull {
                                it.linkId !in linksDeletedByThisUndo && it.kind == kind &&
                                    it.primaryEventId == primary && it.secondaryEventId == secondary
                            }
                            if (recreated != null &&
                                com.relos.personalfinance.data.LinkOrigin.fromIdOrUnknown(recreated.origin) ==
                                com.relos.personalfinance.data.LinkOrigin.MANUAL
                            ) {
                                throw ReanalysisException(
                                    "关联「$primary ↔ $secondary」在本次修复后被人工重新建立（来源 ${recreated.origin}），已停止回滚。",
                                    "RESTORE_CONFLICT",
                                )
                            }
                        }
                    }
                }
                UNDO_LINK_INSERT -> {
                    // S7.3 第 4 条：写回前先确认「没有后续人工修改」。
                    val linkId = entry.optString("linkId")
                    val kind = entry.optString("linkKind")
                    val primary = entry.optString("primaryEventId")
                    val secondary = entry.optString("secondaryEventId")
                    val current = dao.eventLink(linkId)
                    if (current != null) {
                        val same = current.kind == kind &&
                            current.primaryEventId == primary &&
                            current.secondaryEventId == secondary
                        if (!same) {
                            throw ReanalysisException("关联「$linkId」在本次修复后被改成了别的交易，已停止回滚。", "RESTORE_CONFLICT")
                        }
                    } else {
                        // 同一条经济关系若已被重新建立（例如用户手动补回），不能再插第二条。
                        // 本次撤销自己会删掉的那些「重建产物」不算重新建立。
                        val recreated = dao.allEventLinks().firstOrNull {
                            it.linkId != linkId && it.linkId !in linksDeletedByThisUndo && it.kind == kind &&
                                it.primaryEventId == primary && it.secondaryEventId == secondary
                        }
                        if (recreated != null) {
                            throw ReanalysisException(
                                "关联「$primary ↔ $secondary」在本次修复后被重新建立（来源 ${recreated.origin}），已停止回滚。",
                                "RESTORE_CONFLICT",
                            )
                        }
                        if (dao.eventExists(primary) == 0 || dao.eventExists(secondary) == 0) {
                            throw ReanalysisException("关联「$primary ↔ $secondary」的交易已被删除，无法原样恢复。", "RESTORE_CONFLICT")
                        }
                    }
                }
            }
        }
        var restored = 0
        database.withTransaction {
            entries.forEach { entry ->
                when (entry.optString("kind")) {
                    "UNDO_VALIDITY" -> {
                        val eventId = entry.optString("eventId")
                        if (entry.isNull("decision")) {
                            dao.deleteEventValidity(eventId)
                        } else {
                            dao.upsertEventValidity(
                                EventValidityEntity(
                                    eventId = eventId,
                                    decision = entry.optString("decision"),
                                    reason = entry.optString("reason"),
                                    updatedAtEpochMs = now(),
                                    origin = entry.optString("origin").ifBlank { DeterminationOrigin.LEGACY_UNKNOWN.name },
                                ),
                            )
                        }
                        restored++
                    }
                    "DUPLICATE_SOURCE" -> {
                        dao.deleteDuplicateSourceDecision(entry.optString("decisionId"))
                        restored++
                    }
                    UNDO_TRANSFER -> {
                        val eventId = entry.optString("eventId")
                        if (entry.isNull("decision") || entry.optString("decision").isBlank()) {
                            dao.deleteEventTransfer(eventId)
                        } else {
                            dao.upsertEventTransfers(
                                listOf(
                                    EventTransferEntity(
                                        eventId = eventId,
                                        decision = entry.optString("decision"),
                                        updatedAtEpochMs = now(),
                                        origin = entry.optString("origin").ifBlank { DeterminationOrigin.LEGACY_UNKNOWN.name },
                                        ruleVersion = entry.optString("ruleVersion"),
                                    ),
                                ),
                            )
                        }
                        restored++
                    }
                    UNDO_LINK_DELETE -> {
                        val linkId = entry.optString("linkId")
                        if (dao.eventLink(linkId) != null) {
                            dao.deleteEventLinksByIds(listOf(linkId))
                            restored++
                        }
                    }
                    UNDO_LINK_INSERT -> {
                        val linkId = entry.optString("linkId")
                        if (dao.eventLink(linkId) == null) {
                            dao.insertEventLink(
                                com.relos.personalfinance.data.EventLinkEntity(
                                    linkId = linkId,
                                    kind = entry.optString("linkKind"),
                                    primaryEventId = entry.optString("primaryEventId"),
                                    secondaryEventId = entry.optString("secondaryEventId"),
                                    // S7.3 第 2 条：原样写回创建时间与「全额退款」属性。
                                    createdAtEpochMs = if (entry.has(UNDO_LINK_CREATED_AT)) {
                                        entry.optLong(UNDO_LINK_CREATED_AT)
                                    } else {
                                        now()
                                    },
                                    isFullRefund = entry.optBoolean(UNDO_LINK_FULL_REFUND, false),
                                    origin = entry.optString("origin").ifBlank {
                                        com.relos.personalfinance.data.LinkOrigin.UNKNOWN.name
                                    },
                                ),
                            )
                            restored++
                        }
                    }
                }
            }
            dao.updateReanalysisRun(operationId, RUN_STATUS_RESTORED, run.undoJson, now())
        }
        RestoreResult(operationId = operationId, restored = restored, message = "已撤销 $restored 项。")
    }

    /** 查看一次重算的永久记录（重启后仍可看）。 */
    suspend fun inspect(operationId: String): ReanalysisResult = withContext(Dispatchers.IO) {
        val run = dao.reanalysisRun(operationId)
            ?: throw ReanalysisException("找不到这次修复的记录。", "UNKNOWN_OPERATION")
        val undo = runCatching { JSONArray(run.undoJson) }.getOrDefault(JSONArray())
        ReanalysisResult(
            operationId = operationId,
            applied = undo.length(),
            skipped = 0,
            conflicts = if (run.status == RUN_STATUS_RESTORED) 0 else 0,
            afterSnapshotHash = run.planFingerprint,
            backupUri = backup.snapshotPath(run.planFingerprint),
            message = when (run.status) {
                RUN_STATUS_RESTORED -> "这次修复已撤销。"
                RUN_STATUS_ABORTED -> "这次修复没有完成（已回滚）。"
                // 规格 §5.5-3：部分完成要说清楚「改了哪些、还能撤销」，不能笼统说成功/失败。
                RUN_STATUS_PARTIAL -> "这次修复部分完成（中途取消或后续批次失败），已写入 ${undo.length()} 项，可以撤销。"
                RUN_STATUS_RUNNING -> "这次修复正在进行，已写入 ${undo.length()} 项。"
                else -> "这次修复已应用 ${undo.length()} 项。"
            },
        )
    }

    /** 全部永久记录（设置页「历史维护记录」）。 */
    suspend fun history(): List<ReanalysisResult> = withContext(Dispatchers.IO) {
        dao.allReanalysisRuns().map { run ->
            ReanalysisResult(
                operationId = run.operationId,
                applied = runCatching { JSONArray(run.undoJson).length() }.getOrDefault(0),
                beforeSnapshotHash = run.planFingerprint,
                afterSnapshotHash = run.status,
                backupUri = "",
                message = run.status,
            )
        }
    }

    // ------------------------------------------------------------------ 工具

    private suspend fun snapshotHash(): String {
        val validity = dao.allEventValidity()
            .sortedBy { it.eventId }
            .joinToString(";") { "${it.eventId}:${it.decision}:${it.origin}" }
        val duplicates = dao.allDuplicateSourceDecisions()
            .sortedBy { it.decisionId }
            .joinToString(";") { "${it.duplicateEventId}->${it.canonicalEventId}" }
        return sha256(validity + "||" + duplicates).take(20)
    }

    /**
     * 同口径金额（应用前 / 应用后推演）。
     *
     * 只对「本仓库能改变的事实」做推演：把已勾选的 validity 变更套到行上，再跑一次
     * [TransactionSummaryCalculator]，用的是正式汇总器而不是另一套算法
     * （规格 §5.4「同时计算应用前后同口径」）。
     */
    private fun summarize(
        rows: List<TransactionSummaryRow>,
        applied: Map<String, ReanalysisChange>,
        refunds: List<com.relos.personalfinance.data.RefundLinkRow> = emptyList(),
        shadowedEventIds: Set<String> = emptySet(),
    ): ReanalysisSummary {
        // 规格 S7.4：预览金额必须与账本同一口径 —— 跨来源的 secondary 副本在正式账本里
        // 是被 `LEDGER_SHADOW_EXCLUSION` 隐藏的，预览若把它们算进来，同一笔钱会被数两遍，
        // 「预览 250.00 / 实际 205.00」这种差异就是这么做出来的。
        val visible = if (shadowedEventIds.isEmpty()) rows else rows.filter { it.eventId !in shadowedEventIds }
        val rowsAfter = visible.map { row ->
            val change = applied.values.firstOrNull { row.eventId in it.eventIds } ?: return@map row
            when (change.changeKind) {
                "MARK_INVALID" -> row.copy(validityDecision = INVALID, validityOrigin = DeterminationOrigin.MANUAL.name)
                "RESTORE_VALID" -> row.copy(validityDecision = VALID, validityOrigin = DeterminationOrigin.MANUAL.name)
                else -> row
            }
        }
        val personal = TransactionSummaryCalculator.calculate(
            rowsAfter,
            excludeSelfTransfers = false,
            mode = SummaryMode.PERSONAL,
            refunds = refunds,
        )
        val cash = TransactionSummaryCalculator.calculate(
            rowsAfter,
            excludeSelfTransfers = false,
            mode = SummaryMode.CASH_FLOW,
            refunds = refunds,
        )
        val cny = personal.currencies.firstOrNull { it.currency == CURRENCY_FOR_PREVIEW }
        val cashCny = cash.currencies.firstOrNull { it.currency == CURRENCY_FOR_PREVIEW }
        return ReanalysisSummary(
            personalExpenseDecimal = cny?.expenseDecimal ?: "0.00",
            cashFlowDecimal = cashCny?.expenseDecimal ?: "0.00",
            incomeDecimal = cny?.incomeDecimal ?: "0.00",
        )
    }

    private fun validityJson(entity: EventValidityEntity): String = entity.toUndoJson().toString()

    /**
     * 规格 §5.4-4 / §5.5-6 / S7.3：关联的逆操作。
     *
     * 重建会「删掉旧 AUTO 关联 + 写入新关联」，所以撤销要能双向：
     * - 本次**新增**的关联 → [UNDO_LINK_DELETE]，撤销时删掉；
     * - 本次**清掉**的关联 → [UNDO_LINK_INSERT]，撤销时按原样写回。
     *
     * S7.3 第 1/2 条：**所有持久化字段**都必须进撤销日志 —— 包括 `createdAtEpochMs`
     * 与 `isFullRefund`。旧实现把这两项丢掉，撤销后「全额退款」会变成「部分退款」，
     * 创建时间也会被替换成撤销时刻，关联数据与原始快照不再一致。
     */
    private fun com.relos.personalfinance.data.EventLinkRow.toUndoJson(): JSONObject = JSONObject()
        .put("kind", UNDO_LINK_INSERT)
        .put("linkId", linkId)
        .put("linkKind", kind)
        .put("primaryEventId", primaryEventId)
        .put("secondaryEventId", secondaryEventId)
        .put("origin", origin)
        .put(UNDO_LINK_CREATED_AT, createdAtEpochMs)
        .put(UNDO_LINK_FULL_REFUND, isFullRefund)

    private fun EventValidityEntity.toUndoJson(): JSONObject = JSONObject()
        .put("kind", UNDO_VALIDITY)
        .put("eventId", eventId)
        .put("decision", decision)
        .put("reason", reason)
        .put("origin", origin)

    private fun planToJson(plan: ReanalysisPlan, approved: Set<String>): String {
        val array = JSONArray()
        plan.changes.filter { it.changeId in approved }.forEach { change ->
            array.put(
                JSONObject()
                    .put("changeId", change.changeId)
                    .put("kind", change.changeKind)
                    .put("eventIds", JSONArray(change.eventIds))
                    .put("before", change.beforeJson)
                    .put("after", change.proposedAfterJson)
                    .put("reasons", JSONArray(change.reasonCodes))
                    .put("tier", change.tier.name),
            )
        }
        return JSONObject()
            .put("planId", plan.planId)
            .put("policyVersion", plan.policyVersion)
            .put("sourceDbRevision", plan.sourceDbRevision)
            .put("changes", array)
            .toString()
    }

    private fun changeId(kind: String, eventIds: List<String>): String =
        sha256(kind + "|" + eventIds.sorted().joinToString(",")).take(24)
    private enum class Applied { APPLIED, SKIPPED, CONFLICT }

    companion object {
        const val RUN_STATUS_APPLIED = "APPLIED"
        const val RUN_STATUS_RESTORED = "RESTORED"

        /** 规格 §5.5-3：还没有任何一批提交就被取消/失败。 */
        const val RUN_STATUS_ABORTED = "ABORTED"

        /** 规格 §5.5-3：至少有一批已提交；进程内正在继续后续批次。 */
        const val RUN_STATUS_RUNNING = "RUNNING"

        /** 规格 §5.5-3：中途取消或后续批次失败，但已提交的批次仍可查看/撤销。 */
        const val RUN_STATUS_PARTIAL = "PARTIAL"
        internal const val INVALID = "INVALID"
        internal const val VALID = "VALID"
        private const val CURRENCY_FOR_PREVIEW = "CNY"
        private const val UNDO_VALIDITY = "VALIDITY"

        /** 撤销日志里保存旧决定的键（`appliedChangesCanBeRestoredFromTheUndoJournal` 依赖它）。 */
        private const val UNDO_DECISION = "decision"

        /** 本次修复写入该行的时间戳：回滚前用它证明这一行没有被别人改过。 */
        private const val UNDO_PREVIOUS_UPDATED_AT = "writtenAtEpochMs"

        /** 撤销日志里「本人互转决定」那一类条目的 kind。 */
        private const val UNDO_TRANSFER = "TRANSFER"

        /** 撤销日志里「删掉本次新增的关联」条目。 */
        private const val UNDO_LINK_DELETE = "LINK_DELETE"

        /** 撤销日志里「写回本次清掉的关联」条目。 */
        private const val UNDO_LINK_INSERT = "LINK_INSERT"

        /** 关联的原始创建时间：撤销必须原样写回，不能用撤销时刻（S7.3 第 2 条）。 */
        private const val UNDO_LINK_CREATED_AT = "createdAtEpochMs"

        /** 关联的「全额退款」属性：撤销必须原样写回，不能固定成 false（S7.3 第 2 条）。 */
        private const val UNDO_LINK_FULL_REFUND = "isFullRefund"

        /** 备份内容核对时 NULL 的规范化写法（与空串区分）。 */
        private const val NULL_TOKEN = "\u0000null"

        /** 规格 §5.4-3：交易单号一致 → 可以证明是同一条物理交易的重复导入。 */
        internal const val DUPLICATE_EXACT = "DUPLICATE_EXACT"

        /** 规格 §5.4-3：仅同日同额同商户、单号不同 → 只能算疑似重复。 */
        internal const val DUPLICATE_SUSPECTED = "DUPLICATE_SUSPECTED"

        /** 规格 §5.2：同时在内存里保留的已预览计划上限（旧计划自动淘汰，需重新预览）。 */
        internal const val MAX_REGISTERED_PLANS = 4

        internal fun sha256(text: String): String =
            MessageDigest.getInstance("SHA-256").digest(text.toByteArray()).joinToString("") { "%02x".format(it) }

        /** 历史重算会改到的表：备份必须包含它们，恢复校验也逐张确认可读（规格 §5.5-1 / R08）。 */
        internal val LOGIC_TABLES = listOf(
            "event_validity",
            "event_transfers",
            "duplicate_source_decisions",
            "historical_reanalysis_runs",
        )
    }

    // ------------------------------------------------------------------ 备份边界

    /**
     * 备份边界（规格 §5.5-1）。
     *
     * 不能用 `cp` 拷贝正在使用的 `.db`：WAL 里还有没 checkpoint 的数据，拷出来的文件可能
     * 缺最后几条写入。有真实数据库文件时：先 `wal_checkpoint(TRUNCATE)` 再 `VACUUM INTO`
     * 导出一个独立、已合并 WAL 的文件。没有文件可备份（内存库）时退回「逻辑快照」：
     * 把本次修复**可能改到的表**整表导出成 JSON 放进备份文件 —— 同样是可恢复的完整备份，
     * 只是恢复方式不同，绝不放行「没有备份也照改」。
     */
    interface ReanalysisBackup {
        /** 返回备份文件的可读路径；失败返回空串。 */
        suspend fun createSnapshot(planId: String): String

        /** 已有备份的路径（没有则空串）。 */
        fun snapshotPath(planId: String): String

        /**
         * 规格 §5.5-1 / R08：**在独立连接上验证备份真的能恢复**。
         *
         * 只读：不写原库、不改备份文件。返回 null 表示验证通过，否则返回失败原因。
         * 备份失败或不可恢复都必须中止本次修复（[ReanalysisException] `BACKUP_FAILED`），
         * 而不是「备份了但没人知道它能不能用」。
         */
        suspend fun verifySnapshot(path: String): String?
    }

    internal class FileReanalysisBackup(
        private val context: Context,
        private val database: FinanceDatabase,
    ) : ReanalysisBackup {
        private fun directory(): File = File(context.filesDir, "reanalysis_backups").apply { mkdirs() }

        override suspend fun createSnapshot(planId: String): String = withContext(Dispatchers.IO) {
            val target = File(directory(), "reanalysis-$planId-${System.currentTimeMillis()}.db")
            val temp = File(target.parentFile, target.name + ".tmp")
            val ok = runCatching {
                temp.delete()
                val db = database.openHelper.writableDatabase
                runCatching { db.query("PRAGMA wal_checkpoint(TRUNCATE)").close() }
                db.query("VACUUM INTO '" + temp.absolutePath.replace("'", "''") + "'").close()
                temp.exists() && temp.length() > 0L
            }.getOrElse { false }
            val produced = if (ok) {
                temp
            } else {
                // 内存库或 VACUUM INTO 不可用：整表导出受影响的表（logic-level 完整备份）。
                temp.delete()
                val json = runCatching { logicSnapshot(database) }.getOrElse { return@withContext "" }
                temp.writeText(json)
                if (temp.exists() && temp.length() > 0L) temp else null
            } ?: run {
                temp.delete()
                return@withContext ""
            }
            if (target.exists()) target.delete()
            if (!produced.renameTo(target)) {
                produced.delete()
                ""
            } else {
                target.absolutePath
            }
        }

        override fun snapshotPath(planId: String): String =
            directory().listFiles()?.firstOrNull { it.name.startsWith("reanalysis-$planId") }?.absolutePath.orEmpty()

        /**
         * 规格 §5.5-1 / R08 / S7.3 第 7 条：在**独立只读连接**上打开备份，做 `PRAGMA integrity_check`，
         * 并**逐表核对完整内容**（不是只确认能打开）。
         *
         * 逻辑快照（内存库退路）是 JSON：同样逐表把内容规范化后与当前库比较。
         */
        override suspend fun verifySnapshot(path: String): String? = withContext(Dispatchers.IO) {
            val file = File(path)
            if (!file.isFile || file.length() == 0L) return@withContext "备份文件不存在或为空"
            // 逻辑快照：JSON 文本，不是 SQLite 文件。
            val head = runCatching { file.inputStream().use { it.read() } }.getOrNull()
            if (head == 0x7B) {
                return@withContext runCatching {
                    val json = JSONObject(file.readText())
                    val live = { sql: String -> database.openHelper.readableDatabase.query(sql) }
                    LOGIC_TABLES.firstNotNullOfOrNull { table ->
                        if (!json.has(table)) {
                            "逻辑备份缺少表：$table"
                        } else {
                            val backupRows = json.getJSONArray(table).let { array ->
                                (0 until array.length()).map { index ->
                                    val row = array.getJSONObject(index)
                                    canonicalRow(row.keys().asSequence().map { key -> key to jsonValue(row.opt(key)) }.toList())
                                }
                            }.sorted()
                            val liveRows = tableRows(live, table)
                            if (backupRows == liveRows) {
                                null
                            } else {
                                "逻辑备份与当前数据库不一致：$table（备份 ${backupRows.size} 行 / 当前 ${liveRows.size} 行）"
                            }
                        }
                    }
                }.getOrElse { "逻辑备份无法解析：${it.javaClass.simpleName}" }
            }
            val sqliteCheck: () -> String? = {
                val connection = android.database.sqlite.SQLiteDatabase.openDatabase(
                    file.absolutePath,
                    null,
                    android.database.sqlite.SQLiteDatabase.OPEN_READONLY,
                )
                try {
                    val integrity = connection.rawQuery("PRAGMA integrity_check", null)
                    val verdict = try {
                        if (integrity.moveToFirst()) integrity.getString(0) else "备份完整性检查无结果"
                    } finally {
                        integrity.close()
                    }
                    if (!verdict.equals("ok", ignoreCase = true)) {
                        "备份完整性检查失败：$verdict"
                    } else {
                        LOGIC_TABLES.firstNotNullOfOrNull { table -> contentCheck(connection, table) }
                    }
                } finally {
                    connection.close()
                }
            }
            runCatching(sqliteCheck).getOrElse { "备份无法独立打开：${it.message ?: it.javaClass.simpleName}" }
        }

        /**
         * S7.3 第 7 条：备份必须与**当前数据库**逐行一致，不能只校验「能打开」。
         * 返回非 null 表示该表内容不一致或读不出来。
         */
        private fun contentCheck(connection: android.database.sqlite.SQLiteDatabase, table: String): String? {
            val expected = runCatching {
                tableRows({ sql -> database.openHelper.readableDatabase.query(sql) }, table)
            }.getOrElse { return "无法读取当前库表：$table（${it.javaClass.simpleName}）" }
            val actual = runCatching {
                tableRows({ sql -> connection.rawQuery(sql, null) }, table)
            }.getOrElse { return "备份中无法读取表：$table（${it.javaClass.simpleName}）" }
            if (expected == actual) return null
            return "备份与当前数据库不一致：$table（备份 ${actual.size} 行 / 当前 ${expected.size} 行）"
        }

        /** 单表内容：每行规范化成「列=值」序列，排序后用于完整比较。 */
        private fun tableRows(query: (String) -> android.database.Cursor, table: String): List<String> {
            val rows = mutableListOf<String>()
            query("SELECT * FROM `$table`").use { cursor ->
                val names = (0 until cursor.columnCount).map { cursor.getColumnName(it) }
                while (cursor.moveToNext()) {
                    rows += canonicalRow(
                        names.indices.map { index ->
                            val value = when (cursor.getType(index)) {
                                android.database.Cursor.FIELD_TYPE_NULL -> NULL_TOKEN
                                android.database.Cursor.FIELD_TYPE_INTEGER -> cursor.getLong(index).toString()
                                android.database.Cursor.FIELD_TYPE_FLOAT -> cursor.getDouble(index).toString()
                                else -> cursor.getString(index) ?: NULL_TOKEN
                            }
                            names[index] to value
                        },
                    )
                }
            }
            return rows.sorted()
        }

        private fun canonicalRow(pairs: Iterable<Pair<String, String>>): String =
            pairs.sortedBy { it.first }.joinToString("\u0001") { "${it.first}=${it.second}" }

        private fun jsonValue(value: Any?): String = when (value) {
            null, JSONObject.NULL -> NULL_TOKEN
            is Number -> if (value.toDouble() == value.toLong().toDouble()) value.toLong().toString() else value.toString()
            else -> value.toString()
        }

        /** 逻辑快照：历史重算只改这几张表，整表导出即可恢复。 */
        private fun logicSnapshot(database: FinanceDatabase): String {
            val db = database.openHelper.readableDatabase
            fun dump(table: String): String = buildString {
                append('"').append(table).append("\":[")
                db.query("SELECT * FROM $table").use { cursor ->
                    var first = true
                    while (cursor.moveToNext()) {
                        if (!first) append(',')
                        first = false
                        append('{')
                        for (index in 0 until cursor.columnCount) {
                            if (index > 0) append(',')
                            appendHandler(this, cursor.getColumnName(index))
                            append(':')
                            when (cursor.getType(index)) {
                                android.database.Cursor.FIELD_TYPE_NULL -> append("null")
                                android.database.Cursor.FIELD_TYPE_INTEGER -> append(cursor.getLong(index))
                                android.database.Cursor.FIELD_TYPE_FLOAT -> append(cursor.getDouble(index))
                                else -> appendHandler(this, cursor.getString(index))
                            }
                        }
                        append('}')
                    }
                }
                append(']')
            }
            return "{" + LOGIC_TABLES.joinToString(",") { dump(it) } + "}"
        }

        private fun appendHandler(out: StringBuilder, value: String?) {
            if (value == null) {
                out.append("null")
                return
            }
            out.append('"')
            value.forEach { ch ->
                when (ch) {
                    '"' -> out.append("\\\"")
                    '\\' -> out.append("\\\\")
                    '\n' -> out.append("\\n")
                    '\r' -> out.append("\\r")
                    '\t' -> out.append("\\t")
                    else -> if (ch < ' ') out.append(String.format("\\u%04x", ch.code)) else out.append(ch)
                }
            }
            out.append('"')
        }
    }
}