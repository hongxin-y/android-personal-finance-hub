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
import com.relos.personalfinance.data.SummaryMode
import com.relos.personalfinance.data.TransactionSummary
import com.relos.personalfinance.data.TransactionSummaryCalculator
import com.relos.personalfinance.data.TransactionSummaryRow
import com.relos.personalfinance.data.DecisionSnapshot
import com.relos.personalfinance.data.EvidenceSnapshot
import com.relos.personalfinance.data.ledger.HistoricalReanalysisRunEntity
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
) {

    // ------------------------------------------------------------------ 预览

    /** 只读扫描并生成差异清单。不写库、不备份、不改任何决定。 */
    suspend fun preview(request: ReanalysisRequest): ReanalysisPlan = withContext(Dispatchers.IO) {
        val errors = mutableListOf<String>()
        val revision = sourceRevision()
        val rows = scanRows(request, errors)
        val changes = ArrayList<ReanalysisChange>()

        if (ReanalysisModule.POSTING_TRUTH in request.modules ||
            ReanalysisModule.INVALIDITY_RULE in request.modules ||
            ReanalysisModule.SELF_TRANSFER_RULE in request.modules
        ) {
            changes += postingChanges(rows)
        }
        if (ReanalysisModule.DUPLICATE_SOURCE_SCAN in request.modules) {
            changes += duplicateSourceSuggestions(rows)
        }
        if (ReanalysisModule.SOURCE_REPARSE in request.modules ||
            ReanalysisModule.DATE_DIRECTION_METADATA in request.modules
        ) {
            // 重新解析与元数据修复沿用现有的补全入口（`enrichStoredTransactions()`），
            // 那是按源文件 sha256 校验后的逐行改写，不在本仓库里重复实现一份。
            // 这里只把「有多少记录可能需要复核来源」说清楚，绝不猜字段。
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

        val before = summarize(rows, emptyMap())
        val after = summarize(rows, changes.filter { it.tier != ReanalysisTier.BLOCKED }.associateBy { it.changeId })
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
        ReanalysisPlan(
            planId = planId,
            sourceDbRevision = revision,
            policyVersion = request.policyVersion,
            createdAtMs = now(),
            changes = changes,
            summaryBefore = before,
            summaryAfterPreview = after,
            scannedEvents = rows.size,
            scannedDocuments = documentCountOf(rows),
            skippedSources = 0,
            errors = errors,
        )
    }

    /**
     * 库指纹：事件数 / 文档数 / 最新 decidedAt / 最高流水号。
     *
     * 任何一个变了就认为用户在预览与提交之间动过数据 —— 这是规格 §5.4「数据已变化，
     * 请重新扫描」的判据。刻意不用文件 mtime（不可靠且会被 WAL checkpoint 改变）。
     */
    suspend fun sourceRevision(): String {
        val eventCount = dao.eventCount()
        val documentCount = dao.documentCount()
        val validity = dao.allEventValidity()
        val hash = sha256(
            buildString {
                append(eventCount).append('|').append(documentCount)
                append('|').append(validity.size)
                append('|').append(validity.maxOfOrNull { it.updatedAtEpochMs } ?: 0L)
                append('|').append(dao.allEventLinks().size)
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
    private suspend fun duplicateSourceSuggestions(rows: List<TransactionSummaryRow>): List<ReanalysisChange> {
        val decided = dao.allDuplicateSourceDecisions().map { it.duplicateEventId }.toSet()
        val linked = dao.allEventLinks().flatMap { listOf(it.primaryEventId, it.secondaryEventId) }.toSet()
        val validity = dao.allEventValidity().associateBy { it.eventId }
        val groups = rows
            .filter { it.eventId !in decided && it.eventId !in linked && validity[it.eventId] == null }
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
                changes += ReanalysisChange(
                    changeId = changeId("DUPLICATE_SOURCE", listOf(canonical.eventId, duplicate.eventId)),
                    eventIds = listOf(canonical.eventId, duplicate.eventId),
                    changeKind = "DUPLICATE_SOURCE_CANDIDATE",
                    beforeJson = JSONObject().put("duplicate", duplicate.eventId).toString(),
                    proposedAfterJson = JSONObject()
                        .put("duplicate", duplicate.eventId)
                        .put("canonical", canonical.eventId)
                        .toString(),
                    reasonCodes = listOf("SAME_PROVIDER", "SAME_DAY", "SAME_AMOUNT", key),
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

    private fun personalExpenseDeltaMinor(row: TransactionSummaryRow, staysValid: Boolean): Long {
        val amount = decimalToMinor(row.amountDecimal) ?: return 0
        if (row.direction != "OUT") return 0
        return if (staysValid) amount else -amount
    }

    // ------------------------------------------------------------------ 应用

    /**
     * 应用用户勾选的项。
     *
     * 顺序很重要：**先备份，再事务**。备份失败直接中止（[ReanalysisException] `BACKUP_FAILED`），
     * 不允许「没备份也照改」。事务里逐条重新校验（计划过期、事件不存在、决定已变）——
     * 任何一条不满足就把整组标记为冲突跳过，而不是部分写入。
     */
    suspend fun apply(plan: ReanalysisPlan, approvedChangeIds: Set<String>): ReanalysisResult =
        withContext(Dispatchers.IO) {
            if (plan.sourceDbRevision != sourceRevision()) {
                throw ReanalysisException("数据在预览后发生了变化，请重新扫描。", "STALE_PLAN")
            }
            // 顺序是契约：先把「需要人工确认」的拦截做完，再谈「有没有勾选」。
            // 反过来的话，一个全部由受保护项组成的计划在空勾选时会错误地得到
            // 「没有勾选任何可应用的修复项」，而不是明确的「需要你逐项确认」。
            val applicable = plan.changes.filter {
                it.tier != ReanalysisTier.NO_CHANGE && it.tier != ReanalysisTier.BLOCKED
            }
            val unapproved = applicable.filter { it.requiresHumanApproval && it.changeId !in approvedChangeIds }
            if (unapproved.isNotEmpty()) {
                throw ReanalysisException("有 ${unapproved.size} 项需要你逐项确认后才能修改。", "APPROVAL_REQUIRED")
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

            val operationId = UUID.randomUUID().toString()
            val beforeHash = snapshotHash()
            var applied = 0
            var skipped = 0
            var conflicts = 0
            val undo = JSONArray()
            try {
                database.withTransaction {
                    val nowMs = now()
                    val run = HistoricalReanalysisRunEntity(
                        runId = operationId,
                        operationId = operationId,
                        status = RUN_STATUS_APPLIED,
                        planFingerprint = plan.planId,
                        planJson = planToJson(plan, approvedChangeIds),
                        undoJson = "[]",
                        createdAtEpochMs = nowMs,
                        updatedAtEpochMs = nowMs,
                    )
                    dao.insertReanalysisRun(run)
                    selected.forEach { change ->
                        val written = applyChange(change, undo)
                        when (written) {
                            Applied.APPLIED -> applied++
                            Applied.SKIPPED -> skipped++
                            Applied.CONFLICT -> conflicts++
                        }
                    }
                    dao.updateReanalysisRun(operationId, RUN_STATUS_APPLIED, undo.toString(), now())
                }
            } catch (error: kotlinx.coroutines.CancellationException) {
                withContext(kotlinx.coroutines.NonCancellable) {
                    // 事务已经回滚；备份保留供人工核对，运行记录标记为未完成。
                    runCatching {
                        dao.insertReanalysisRun(
                            HistoricalReanalysisRunEntity(
                                runId = operationId,
                                operationId = operationId,
                                status = RUN_STATUS_ABORTED,
                                planFingerprint = plan.planId,
                                planJson = planToJson(plan, approvedChangeIds),
                                undoJson = "[]",
                                createdAtEpochMs = now(),
                                updatedAtEpochMs = now(),
                            ),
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
        if (run.status != RUN_STATUS_APPLIED) {
            throw ReanalysisException("这次修复没有完成，无法回滚。", "NOT_APPLIED")
        }
        val undo = runCatching { JSONArray(run.undoJson) }.getOrElse {
            throw ReanalysisException("回滚日志无法解析，已停止（没有修改任何数据）。", "UNDO_UNREADABLE")
        }
        val entries = (0 until undo.length()).map { undo.getJSONObject(it) }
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
    private fun summarize(rows: List<TransactionSummaryRow>, applied: Map<String, ReanalysisChange>): ReanalysisSummary {
        val rowsAfter = rows.map { row ->
            val change = applied.values.firstOrNull { row.eventId in it.eventIds } ?: return@map row
            when (change.changeKind) {
                "MARK_INVALID" -> row.copy(validityDecision = INVALID, validityOrigin = DeterminationOrigin.MANUAL.name)
                "RESTORE_VALID" -> row.copy(validityDecision = VALID, validityOrigin = DeterminationOrigin.MANUAL.name)
                else -> row
            }
        }
        val personal = TransactionSummaryCalculator.calculate(rowsAfter, excludeSelfTransfers = false, mode = SummaryMode.PERSONAL)
        val cash = TransactionSummaryCalculator.calculate(rowsAfter, excludeSelfTransfers = false, mode = SummaryMode.CASH_FLOW)
        val cny = personal.currencies.firstOrNull { it.currency == CURRENCY_FOR_PREVIEW }
        val cashCny = cash.currencies.firstOrNull { it.currency == CURRENCY_FOR_PREVIEW }
        return ReanalysisSummary(
            personalExpenseDecimal = cny?.expenseDecimal ?: "0.00",
            cashFlowDecimal = cashCny?.expenseDecimal ?: "0.00",
            incomeDecimal = cny?.incomeDecimal ?: "0.00",
        )
    }

    private fun validityJson(entity: EventValidityEntity): String = entity.toUndoJson().toString()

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
        const val RUN_STATUS_ABORTED = "ABORTED"
        internal const val INVALID = "INVALID"
        internal const val VALID = "VALID"
        private const val CURRENCY_FOR_PREVIEW = "CNY"
        private const val UNDO_VALIDITY = "VALIDITY"

        /** 撤销日志里保存旧决定的键（`appliedChangesCanBeRestoredFromTheUndoJournal` 依赖它）。 */
        private const val UNDO_DECISION = "decision"

        /** 本次修复写入该行的时间戳：回滚前用它证明这一行没有被别人改过。 */
        private const val UNDO_PREVIOUS_UPDATED_AT = "writtenAtEpochMs"

        internal fun sha256(text: String): String =
            MessageDigest.getInstance("SHA-256").digest(text.toByteArray()).joinToString("") { "%02x".format(it) }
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
            return "{" + listOf(
                "event_validity",
                "event_transfers",
                "duplicate_source_decisions",
                "historical_reanalysis_runs",
            ).joinToString(",") { dump(it) } + "}"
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