package com.relos.personalfinance.data

import com.relos.personalfinance.importer.EventIdentity
import com.relos.personalfinance.importer.ParsedEvent
import com.relos.personalfinance.importer.StatementParser
import androidx.room.withTransaction
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File
import java.math.BigDecimal
import java.util.UUID
import kotlin.coroutines.coroutineContext

/**
 * 交易展示数据仓库：手动分类 + 本机展示元数据补齐。
 *
 * 与导入流程的分工：
 * - 新导入的账单在 `ImportRepository.confirm` 时就已经带上商户/商品等元数据；
 * - 升级前已经落库的旧事件（`metadataVersion = 0`）由 [enrichStoredTransactions]
 *   用**本机已保存的原始文件**补齐，不需要重新导入，也不会新增任何事件/文档/审计。
 *
 * 硬约束：
 * - 只写展示字段、建议分类与 `metadataVersion`；事件 ID、金额、时间、币种、状态、
 *   指纹、原始行/文档关联一律不改；
 * - 文件缺失、哈希不符、解析失败、行对不上 -> 保持空元数据并计入 unresolved/failed，绝不猜；
 * - 用户手动分类存放在独立表 `event_categories`，任何自动流程都不会覆盖。
 */
class TransactionRepository(
    private val database: FinanceDatabase,
) {
    /** 一次补齐的统计。字段名是 UI/协调者依赖的契约，不要改名。 */
    data class EnrichmentResult(
        /** 实际写入展示元数据的事件数（每条只更新一次）。 */
        val updatedEvents: Int,
        /** 找不到可信对应原始行、或原始行语义不一致而**保持原样**的事件数。 */
        val unresolvedEvents: Int,
        /** 原始文件缺失/哈希不符/无法解析的文档数。 */
        val failedDocuments: Int,
    )

    /** 串行化补齐任务：同一时刻只允许一次回填，避免重复更新与竞态。 */
    private val enrichmentMutex = Mutex()

    private val clock: () -> Long = System::currentTimeMillis

    /**
     * 设置或清除用户手动分类。
     *
     * - [category] 非空：写入/覆盖 `event_categories`，此后自动流程不再改写；
     * - [category] 为 null：删除覆盖行，界面回到账单/规则建议（BILL/RULE/NONE）。
     *
     * 不存在的 eventId 直接忽略：不会产生指向幽灵事件的分类行。
     * 传入 [TransactionCategory.UNCATEGORIZED] 表示「用户主动选择待分类」，
     * 这是一个真实的覆盖值；清除覆盖请传 null。
     */
    suspend fun setCategory(eventId: String, category: TransactionCategory?) {
        setCategoryId(eventId, category?.name)
    }

    /** 设置内置或用户自定义的分类 ID。未知 ID 仍可安全落库，展示层由标签目录解析名称。 */
    suspend fun setCategoryId(eventId: String, categoryId: String?) {
        if (eventId.isBlank()) return
        withContext(Dispatchers.IO) {
            val dao = database.dao()
            if (dao.eventExists(eventId) <= 0) return@withContext
            if (categoryId == null) {
                dao.deleteEventCategory(eventId)
            } else {
                // §6：用户自己改的分类是 MANUAL，历史重算与自动分类都不得覆盖。
                dao.upsertEventCategory(
                    EventCategoryEntity(
                        eventId = eventId,
                        categoryId = categoryId,
                        updatedAtEpochMs = clock(),
                        origin = DeterminationOrigin.MANUAL.name,
                    ),
                )
            }
        }
    }

    /** 将分类覆盖应用到交易对方名称完全相同的全部记录。 */
    suspend fun setCategoryForMerchant(merchant: String, category: TransactionCategory?) {
        setCategoryForMerchantId(merchant, category?.name)
    }

    /**
     * 审计 D-05：批量改分类前查询影响面（笔数/跨月/已有手动分类数）。
     * scope: "MERCHANT" / "CATEGORY"，其它值按「当前交易」返回单笔预览。
     */
    suspend fun previewCategoryBulk(scope: String, merchant: String?, categoryId: String?): CategoryBulkPreview =
        withContext(Dispatchers.IO) {
            val dao = database.dao()
            when (scope) {
                "MERCHANT" -> {
                    val exact = merchant?.trim().orEmpty()
                    if (exact.isEmpty()) CategoryBulkPreview.EMPTY
                    else CategoryBulkPreview.from(dao.categoryBulkPreviewForMerchant(exact))
                }
                "CATEGORY" -> {
                    val exact = categoryId?.trim().orEmpty()
                    if (exact.isEmpty()) CategoryBulkPreview.EMPTY
                    else CategoryBulkPreview.from(dao.categoryBulkPreviewForCategory(exact))
                }
                else -> CategoryBulkPreview(affectedCount = 1)
            }
        }

    /**
     * v0.13.29「按商户记住分类」：把记住的分类补给该商户**还没有手动分类**的记录。
     *
     * 返回实际补上的笔数。已经有手动分类的行一律不动。
     */
    suspend fun applyMerchantCategoryRule(merchant: String, categoryId: String): Int {
        val exactMerchant = merchant.trim()
        if (exactMerchant.isEmpty() || categoryId.isBlank()) return 0
        return withContext(Dispatchers.IO) {
            database.withTransaction {
                val dao = database.dao()
                val ids = dao.eventIdsByMerchantWithoutCategory(exactMerchant)
                if (ids.isEmpty()) return@withTransaction 0
                val now = clock()
                dao.upsertEventCategories(ids.map { id -> EventCategoryEntity(id, categoryId, now) })
                ids.size
            }
        }
    }

    suspend fun setCategoryForMerchantId(merchant: String, categoryId: String?) {
        val exactMerchant = merchant.trim()
        if (exactMerchant.isEmpty()) return
        withContext(Dispatchers.IO) {
            database.withTransaction {
                val dao = database.dao()
                val ids = dao.eventIdsByMerchant(exactMerchant)
                if (ids.isEmpty()) return@withTransaction
                if (categoryId == null) {
                    dao.deleteEventCategoriesByMerchant(exactMerchant)
                } else {
                    val now = clock()
                    dao.upsertEventCategories(ids.map { id -> EventCategoryEntity(id, categoryId, now) })
                }
            }
        }
    }

    /** 将分类覆盖应用到当前生效分类完全相同的全部记录。 */
    suspend fun setCategoryForCategory(sourceCategory: TransactionCategory, category: TransactionCategory?) {
        setCategoryForCategoryId(sourceCategory.name, category?.name)
    }

    suspend fun setCategoryForCategoryId(sourceCategoryId: String, categoryId: String?) {
        withContext(Dispatchers.IO) {
            database.withTransaction {
                val dao = database.dao()
                val ids = dao.eventIdsByEffectiveCategory(sourceCategoryId)
                if (ids.isEmpty()) return@withTransaction
                if (categoryId == null) {
                    dao.deleteEventCategoriesByEffectiveCategory(sourceCategoryId)
                } else {
                    val now = clock()
                    dao.upsertEventCategories(ids.map { id -> EventCategoryEntity(id, categoryId, now) })
                }
            }
        }
    }

    /**
     * 设置或清除「本人账户互转」决定。
     *
     * - [decision] 非空：写入/覆盖 `event_transfers`（SELF = 本人互转，NOT_SELF = 明确否认）；
     * - [decision] 为 null：删除决定行，回到「未决定」，提示规则可再次生效。
     *
     * 硬约束：
     * - 不存在的 eventId 直接忽略，不会产生指向幽灵事件的决定行；
     * - 只写 `event_transfers`，**绝不**改动用途分类、金额、时间、币种、方向、状态、
     *   指纹、事件 ID 或任何证据关联；
     * - 决定独立于分类：标记本人互转不会把用途改成「转账」，改分类也不会清掉标记；
     * - 重复导入、元数据补齐都不会删除这一行（它们只 INSERT OR IGNORE 事件 / UPDATE 展示字段）。
     *
     * v0.5：**已有关联的记录不能改成本人互转**。这类记录抛
     * [ReconciliationException]（中文），提示先取消关联；校验与写入在同一个事务里，
     * 失败不会留下半截状态。清除决定（null）与 [SelfTransferDecision.NOT_SELF] 不受影响。
     */
    suspend fun setSelfTransfer(eventId: String, decision: SelfTransferDecision?) {
        if (eventId.isBlank()) return
        withContext(Dispatchers.IO) {
            database.withTransaction {
                val dao = database.dao()
                if (dao.eventExists(eventId) <= 0) return@withTransaction
                if (decision == SelfTransferDecision.SELF && dao.eventLinkCountOf(eventId) > 0) {
                    throw ReconciliationException(
                        "这笔记录已有退款或跨来源关联，请先取消关联再标记本人账户互转",
                    )
                }
                if (decision == null) {
                    dao.deleteEventTransfer(eventId)
                } else {
                    dao.upsertEventTransfer(
                        // §3.3：用户手工决定必须带 MANUAL 来源，历史重算才不会把它当成
                        // 「旧规则自动写的」而覆盖掉。
                        EventTransferEntity(
                            eventId = eventId,
                            decision = decision.name,
                            updatedAtEpochMs = clock(),
                            origin = DeterminationOrigin.MANUAL.name,
                        ),
                    )
                }
            }
        }
    }

    /**
     * 审计 D-07：批量标记本人互转前，先给出「会影响多少笔」的预览，
     * 避免用户在不了解影响面时一键改动统计口径。
     */
    suspend fun selfTransferBulkPreview(merchant: String): CategoryBulkPreview {
        val exactMerchant = merchant.trim()
        if (exactMerchant.isEmpty()) return CategoryBulkPreview.EMPTY
        return withContext(Dispatchers.IO) {
            val dao = database.dao()
            val ids = dao.eventIdsByMerchant(exactMerchant)
            if (ids.isEmpty()) return@withContext CategoryBulkPreview.EMPTY
            val manual = ids.count { dao.eventTransfer(it) != null }
            CategoryBulkPreview(affectedCount = ids.size, manualCount = manual)
        }
    }

    /** 将本人互转决定应用到交易对方名称完全相同的全部记录。 */
    suspend fun setSelfTransferForMerchant(merchant: String, decision: SelfTransferDecision?) {
        val exactMerchant = merchant.trim()
        if (exactMerchant.isEmpty()) return
        withContext(Dispatchers.IO) {
            database.withTransaction {
                val dao = database.dao()
                val ids = dao.eventIdsByMerchant(exactMerchant)
                if (ids.isEmpty()) return@withTransaction
                if (decision == SelfTransferDecision.SELF) {
                    val linked = ids.count { dao.eventLinkCountOf(it) > 0 }
                    if (linked > 0) {
                        throw ReconciliationException(
                            "商户「$exactMerchant」有 $linked 笔记录已参与退款或跨来源关联，请先取消关联再批量标记",
                        )
                    }
                }
                if (decision == null) {
                    dao.deleteEventTransfersByMerchant(exactMerchant)
                } else {
                    val now = clock()
                    dao.upsertEventTransfers(
                    ids.map { id ->
                        EventTransferEntity(
                            eventId = id,
                            decision = decision.name,
                            updatedAtEpochMs = now,
                            origin = DeterminationOrigin.MANUAL.name,
                        )
                    },
                )
                }
            }
        }
    }

    /**
     * v0.6 多分类金额拆分：**原子替换**某笔交易的拆分项。
     *
     * - [rows] 的金额合计必须精确等于该事件原金额（金额守恒），否则视为非法拆分直接忽略整批；
     * - 以拆分项为准写覆盖，不落 `normalized_events` / `event_categories`，原始金额不变；
     * - 空列表 = 恢复单分类行为（清空拆分）。
     */
    suspend fun saveSplits(eventId: String, rows: List<EventAmountSplitEntity>): Boolean =
        withContext(Dispatchers.IO) {
            database.withTransaction {
                val dao = database.dao()
                val event = dao.eventById(eventId) ?: return@withTransaction false
                if (AmountSplitRules.validate(event.amountDecimal, rows) != null) return@withTransaction false
                dao.clearSplits(eventId)
                if (rows.isNotEmpty()) {
                    val now = clock()
                    dao.upsertSplits(
                        rows.mapIndexed { index, r ->
                            r.copy(
                                eventId = eventId,
                                splitId = if (r.splitId.isBlank() || r.splitId == eventId) {
                                    UUID.randomUUID().toString()
                                } else {
                                    r.splitId
                                },
                                position = index,
                                updatedAtEpochMs = now,
                            )
                        },
                    )
                }
                true
            }
        }

    /** v0.6：清空某笔交易的拆分项（恢复整笔单分类）。 */
    suspend fun clearSplits(eventId: String): Int = withContext(Dispatchers.IO) {
        database.dao().clearSplits(eventId)
    }

    /** v0.6：读取某笔交易当前已保存的拆分项。 */
    fun observeSplits(eventId: String): Flow<List<EventAmountSplitEntity>> =
        database.dao().observeSplitsFlow(eventId)

    // ------------------------------------------- v0.13.4 无效交易（event_validity）

    /** 无效交易判定结果的实时投影（标/取消后列表、笔数、汇总、统计同时刷新）。 */
    fun observeValidity(): Flow<List<EventValidityEntity>> = database.dao().eventValidityFlow()

    /**
     * 用户显式设置一笔交易的有效性决定（`INVALID` / `VALID`；null = 清除，回到默认计入）。
     *
     * 只写 `event_validity` 一行：不改任何原始事件字段、不动分类、不动互转标记、不动关联。
     */
    suspend fun setValidity(
        eventId: String,
        decision: InvalidTransactionDecision?,
        reason: String = "",
    ): Unit = withContext(Dispatchers.IO) {
        val dao = database.dao()
        if (decision == null) {
            dao.deleteEventValidity(eventId)
            return@withContext
        }
        if (dao.eventExists(eventId) <= 0) {
            throw ReconciliationException("找不到这笔交易，可能已被删除；请刷新列表后重试")
        }
        dao.upsertEventValidity(
            // §3.3：界面上的有效性决定是用户手工写的，来源必须记成 MANUAL。
            EventValidityEntity(
                eventId = eventId,
                decision = decision.name,
                reason = reason.take(120),
                updatedAtEpochMs = System.currentTimeMillis(),
                origin = DeterminationOrigin.MANUAL.name,
            ),
        )
    }

    /**
     * v0.15：隐藏 / 恢复显示一笔交易（规格「列表可见性」第 1–4、9 条）。
     *
     * 只写 `event_display_flags` 一行：
     * - 不改 `normalized_events` 的任何字段，也不改有效性、本人互转、分类、拆分、
     *   退款关联、跨来源关联；
     * - 不参与任何统计口径，所以收支汇总 / 分类统计 / 退款净额 / 历史重算的金额不变；
     * - 返回**隐藏前的状态**，调用方据此提供撤销（规格第 9 条）。
     *
     * @return 之前是否处于隐藏状态（`true` 表示这次是「恢复显示」）。
     */
    suspend fun setHidden(eventId: String, hidden: Boolean): Boolean = withContext(Dispatchers.IO) {
        val dao = database.dao()
        val event = dao.eventById(eventId)
            ?: throw ReconciliationException("找不到这笔交易，可能已被删除；请刷新列表后重试")
        // v0.15.1：隐藏同时记「业务身份」，重新导入（eventId 变了、单号没变）后仍然生效。
        val nativeKey = nativeKeyOf(event.providerId, event.nativeId)
        // 「隐藏前是否已隐藏」按列表同一套判定算，避免重新导入后按钮文案与实际显示不一致。
        val previous = dao.hiddenEventIds().contains(eventId)
        if (hidden) {
            dao.upsertEventDisplayFlag(
                EventDisplayFlagEntity(
                    eventId = eventId,
                    hidden = true,
                    hiddenAtEpochMs = System.currentTimeMillis(),
                    origin = DeterminationOrigin.MANUAL.name,
                    nativeKey = nativeKey,
                ),
            )
        } else {
            dao.deleteEventDisplayFlag(eventId)
            if (nativeKey.isNotEmpty()) dao.deleteEventDisplayFlagsByNativeKey(nativeKey)
        }
        previous
    }

    /** v0.15：当前被隐藏的事件 ID 集合（列表 SQL 与「只看隐藏」共用）。 */
    fun observeHiddenFlags(): Flow<List<EventDisplayFlagEntity>> = database.dao().eventDisplayFlagsFlow()

    /** v0.15：隐藏条数（列表页角标 / 筛选提示用）。 */
    fun observeHiddenCount(): Flow<Int> = database.dao().hiddenEventCountFlow()

    /**
     * 一键识别无效交易：找出「状态未成交 + 支出 + 没有匹配到退款」的记录并标记为无效。
     *
     * 用户口径（反馈原文）：**退款匹配不到的交易关闭才算无效**，所以这里：
     * 1. 只处理 `InvalidTransactionRules.isCandidate` 为真的记录（未成交状态、非退款/转账语义）；
     * 2. 跳过已确认退款关联覆盖的记录（它们已经在净额口径里抵扣掉了，再标无效会重复扣减）；
     * 3. 永远不覆盖用户已有的决定：已经是 `INVALID` 的跳过，`VALID` 的绝不改写；
     * 4. 不删任何记录、不复核原始字段，只是写一行 `event_validity`。
     *
     * @return 本次新标为无效的条数与跳过（已被用户否认为有效）的条数。
     */
    suspend fun autoDetectInvalidTransactions(): InvalidDetectionResult = withContext(Dispatchers.IO) {
        database.withTransaction {
            val dao = database.dao()
            val decisions = dao.allEventValidity().associate { it.eventId to it.decision }
            val candidates = dao.invalidCandidateRows(INVALID_SCAN_LIMIT)
            var marked = 0
            var skipped = 0
            var linkedRefunds = 0
            val now = System.currentTimeMillis()
            for (row in candidates) {
                val candidate = InvalidTransactionRules.isCandidate(
                    direction = row.direction,
                    status = row.status,
                    eventType = row.eventType,
                    merchant = row.merchant,
                    product = row.product,
                    transactionType = row.transactionType,
                    sourceCategory = row.sourceCategory,
                )
                if (!candidate) continue
                if (!InvalidTransactionRules.isUnmatchedClosedPayment(candidate, row.linkedRefundAmount)) {
                    linkedRefunds++
                    continue
                }
                when (InvalidTransactionDecision.fromIdOrNull(decisions[row.eventId])) {
                    InvalidTransactionDecision.INVALID -> continue
                    InvalidTransactionDecision.VALID -> { skipped++; continue }
                    null -> Unit
                }
                dao.upsertEventValidity(
                    EventValidityEntity(
                        eventId = row.eventId,
                        decision = InvalidTransactionDecision.INVALID.name,
                        reason = "状态「${row.status.trim()}」且没有匹配到退款",
                        updatedAtEpochMs = now,
                        // 一键识别是**规则**写下的决定，记下规则版本：规则变严/变宽之后，
                        // 历史重算才能区分「旧规则误判」和「用户自己点的」。
                        origin = DeterminationOrigin.AUTO.name,
                        ruleVersion = InvalidTransactionRules.RULE_VERSION,
                    ),
                )
                marked++
            }
            InvalidDetectionResult(
                markedCount = marked,
                skippedValidCount = skipped,
                linkedRefundCount = linkedRefunds,
            )
        }
    }

    /**
     * v0.13.4：当前库内已标为「无效交易」的笔数（界面状态行与维护记录共用）。
     *
     * 只数 `event_validity.decision = 'INVALID'` 的行，统计「用户显式否认」的那部分不算进来。
     */
    suspend fun countInvalidTransactions(): Int = withContext(Dispatchers.IO) {
        database.dao().countEventValidity(InvalidTransactionDecision.INVALID.name)
    }

    /**
     * 修复旧版本已经落库、但支付宝把明确语义写成 UNKNOWN + NEEDS_REVIEW 的记录。
     * 只使用当前事件已有的结构化字段，不改金额、时间、订单号或用户标签。
     */
    suspend fun repairKnownDirections(): Int = withContext(Dispatchers.IO) {
        database.withTransaction {
            var repaired = 0
            database.dao().unknownDirectionEvents().forEach { event ->
                val metadata = TransactionMetadata(
                    merchant = event.merchant,
                    product = event.product,
                    note = event.note,
                    paymentMethod = event.paymentMethod,
                    transactionType = event.transactionType,
                    sourceCategory = event.sourceCategory,
                )
                val direction = StatementParser.inferKnownDirection(event.eventType, event.status, metadata)
                val terminal = listOf("关闭", "失败", "撤销", "取消").any(event.status::contains)
                if (direction != null || terminal) {
                    val rows = database.dao().updateEventDirectionAndQuality(
                        eventId = event.eventId,
                        direction = direction ?: event.direction,
                        quality = DataQuality.AUTHORITATIVE_UNRECONCILED.name,
                    )
                    if (rows == 1) repaired++
                }
            }
            repaired
        }
    }

    /**
     * 一次招行信用卡年份修复的结果，字段名是 UI/协调者依赖的契约，不要改名。
     *
     * 目的：把此前「静默跳过」的全部分支变成可查询的计数，避免失败/跳过/无法匹配
     * 的历史记录完全不可见（错误发生却没人知道）。
     */
    data class CreditCardYearRepairReport(
        /** 实际把 happenedAt 更新成正确年份的事件数（旧版返回值）。 */
        val repairedEvents: Int = 0,
        /** 原文件缺失/过大/哈希不符而无法读取的文档数。 */
        val documentsUnreadable: Int = 0,
        /** 原文件可读但解析失败（含抛出异常）的文档数。 */
        val documentsParseFailed: Int = 0,
        /** 已解析但不是「信用卡」型对账单而整体跳过的文档数。 */
        val documentsNotCreditCard: Int = 0,
        /** 存在原生流水号、或没有原始行号而无法定位原始行的只读跳过事件数。 */
        val eventsNoSourceRow: Int = 0,
        /** 对应行号在源账单里不是唯一候选（缺失或歧义）而无法匹配的事件数。 */
        val eventsUnmatched: Int = 0,
        /** 候选唯一但财务语义（类型/方向/币种/状态/金额）不一致而拒绝改写的跳过事件数。 */
        val eventsFieldMismatch: Int = 0,
    ) {
        /** 供 UI 快速判断「是否有需要关注的失败/跳过」。 */
        val hasDiagnostics: Boolean get() =
            documentsUnreadable > 0 || documentsParseFailed > 0 || eventsNoSourceRow > 0 ||
                eventsUnmatched > 0 || eventsFieldMismatch > 0
    }

    /**
     * 修复早期招行信用卡 PDF 导入把 MM/DD 强行补成固定年份的问题。
     *
     * 信用卡 PDF 没有原生流水号，事件指纹使用「源文件哈希 + 原始行号」，因此可以在校验
     * 原文件哈希、平台、金额、方向、币种、类型和状态都一致后，只更新规范化日期。原始行、
     * 原始文件、事件 ID、指纹和用户分类/关联均不改写。无法读取原文件或行无法唯一对应时跳过。
     *
     * 返回 [CreditCardYearRepairReport]，把不能再静默忽略的失败/跳过/无法匹配分支全部计数，
     * 供上层生成可查询的诊断信息（memory 中带文档名与行号提示）。历史修复不因诊断而改变行为——
     * 依旧只在语义完全一致时才改写日期，绝不猜。
     */
    suspend fun repairCmbCreditCardYears(): CreditCardYearRepairReport = withContext(Dispatchers.IO) {
        enrichmentMutex.withLock {
            val dao = database.dao()
            var repairedEvents = 0
            var documentsUnreadable = 0
            var documentsParseFailed = 0
            var documentsNotCreditCard = 0
            var eventsNoSourceRow = 0
            var eventsUnmatched = 0
            var eventsFieldMismatch = 0
            for (document in dao.documentsOfProvider(ProviderKey.CMB.name)) {
                coroutineContext.ensureActive()
                val bytes = readVerifiedBytes(document)
                if (bytes == null) {
                    // 文件缺失/超大/哈希不符：这是最常见的数据缺失原因，必须记录而非静默。
                    documentsUnreadable++
                    continue
                }
                val parsed = runCatching {
                    StatementParser.parse(ProviderKey.CMB, document.fileName, bytes)
                }.getOrNull()
                if (parsed == null) {
                    // 文件可读但解析失败（损坏/不支持的版本）。
                    documentsParseFailed++
                    continue
                }
                if (!parsed.delimiterLabel.contains("信用卡")) {
                    // 不是信用卡型账单，不在本修复范围内，整体跳过。
                    documentsNotCreditCard++
                    continue
                }
                val byRow = parsed.events.groupBy { it.sourceRowNumber }
                val stored = dao.eventsOfDocument(document.documentId)
                database.withTransaction {
                    stored.forEach { event ->
                        if (event.nativeId != null || event.sourceRowNumber == null) {
                            eventsNoSourceRow++
                            return@forEach
                        }
                        val rowNumber = event.sourceRowNumber
                        val candidate = byRow[rowNumber].orEmpty().singleOrNull()
                        if (candidate == null) {
                            // 该行号在源账单里缺失或歧义（不唯一），无法可靠对应，保持原样。
                            eventsUnmatched++
                            return@forEach
                        }
                        if (event.eventType != candidate.eventType ||
                            event.direction != candidate.direction ||
                            event.currency != candidate.currency ||
                            event.status != candidate.status ||
                            EventIdentity.canonicalAmount(event.amountDecimal) !=
                            EventIdentity.canonicalAmount(candidate.amountDecimal)
                        ) {
                            // 财务语义不一致：绝不把日期贴到语义不同的交易上。
                            eventsFieldMismatch++
                            return@forEach
                        }
                        if (event.occurredAtText != candidate.occurredAtText &&
                            dao.updateEventOccurredAt(event.eventId, candidate.occurredAtText) == 1
                        ) {
                            repairedEvents++
                        }
                    }
                }
            }
            CreditCardYearRepairReport(
                repairedEvents = repairedEvents,
                documentsUnreadable = documentsUnreadable,
                documentsParseFailed = documentsParseFailed,
                documentsNotCreditCard = documentsNotCreditCard,
                eventsNoSourceRow = eventsNoSourceRow,
                eventsUnmatched = eventsUnmatched,
                eventsFieldMismatch = eventsFieldMismatch,
            )
        }
    }

    /**
     * 「流水汇总 / 按导入记录统计，未对账」。
     *
     * - 筛选条件与交易列表**逐字相同**（平台 / 生效分类 / 月份 / 全文子串搜索），
     *   但覆盖**全部**匹配记录，不受列表展示上限（200 / 2000）影响；
     * - [excludeSelfTransfers] 只影响汇总计数与金额，**不改变**任何筛选结果列表：
     *   列表里被排除的本人互转记录照常显示；
     * - 只有用户手动标记 [SelfTransferDecision.SELF] 的记录会被排除；提示理由不会排除任何记录；
     * - 币种分别合计，不做汇率换算、不输出跨币种总额；
     * - 金额用 [java.math.BigDecimal] 精确累加（绝不经过 Double/Float 或 SQLite SUM REAL）；
     * - 紧凑投影行在 Room 查询线程读取，聚合在 [Dispatchers.Default] 上执行，并每
     *   [TransactionSummaryCalculator.CANCELLATION_CHECK_INTERVAL] 行检查一次协程取消；
     * - 手动标记变化会通过 Room 的失效通知让本 Flow 与列表 Flow 一起重算。
     *
     * @param mode v0.6 统计口径（默认 [SummaryMode.PERSONAL] 个人收支；
     *   [SummaryMode.CASH_FLOW] 为去重后的资金流水）。
     * @param merchant v0.8 商户子串筛选（大小写不敏感，作用在账单「交易对方」字段），
     *   与列表 [observeTransactions] 使用**同一段 SQL 条件**；
     * @param direction v0.8 收支方向筛选（`IN` / `OUT`；null 或空串 = 全部）；
     * @param dateFrom / @param dateTo v0.8 闭区间日期筛选（`yyyy-MM-dd`；null 或空串 = 不限）；
     * @param selfTransferOnly v0.8「只看本人互转」（手动 SELF 或朝朝宝转入/转出）。
     */
    fun observeSummary(
        providerId: String?,
        categoryId: String?,
        month: String?,
        search: String,
        excludeSelfTransfers: Boolean,
        mode: SummaryMode = SummaryMode.PERSONAL,
        merchant: String? = null,
        direction: String? = null,
        dateFrom: String? = null,
        dateTo: String? = null,
        selfTransferOnly: Boolean = false,
        excludeReconciledRefunds: Boolean = false,
        /** 审计 §9.1：只看已匹配退款（与 [excludeReconciledRefunds] 互斥，断言在 SQL 谓词里）。 */
        refundOnly: Boolean = false,
        /** v0.13.4：`false` = 无效交易也计入（默认）；`true` = 排除被标为无效的交易。 */
        excludeInvalid: Boolean = false,
        /** v0.13.4：只看被标为无效的交易（与 [excludeInvalid] 互斥，后者优先为 false）。 */
        invalidOnly: Boolean = false,
    ): Flow<TransactionSummary> {
        val dao = database.dao()
        val trimmed = LedgerSearch.normalize(search)
        // 退款可见性统一折算成 SQL 的稳定整数：0 原始 / 1 折叠净额 / 2 只看退款。
        val refundVisibility = when {
            refundOnly -> RefundVisibility.REFUND_ONLY.sqlMode
            excludeReconciledRefunds -> RefundVisibility.NET_FOLD.sqlMode
            else -> RefundVisibility.RAW_ALL.sqlMode
        }
        val validityMode = validityModeOf(excludeInvalid, invalidOnly)
        // 商户筛选统一在这里归一化：空白一律视为「不筛选」，避免 `'   '` 变成匹配不到任何记录的条件。
        val merchantFilter = merchant?.trim()?.takeUnless { it.isEmpty() }
        val dateFilter = dateFrom?.trim()?.takeUnless { it.isEmpty() }
        val toFilter = dateTo?.trim()?.takeUnless { it.isEmpty() }
        val directionFilter = direction?.trim()?.takeUnless { it.isEmpty() }
        val rowsFlow = if (trimmed.isEmpty()) {
            dao.reconciledSummaryRowsNoSearchFlow(
                providerId, categoryId, month,
                merchantFilter, directionFilter, dateFilter, toFilter, selfTransferOnly,
                false, refundVisibility, validityMode,
            )
        } else {
            dao.reconciledSummaryRowsFlow(
                providerId, categoryId, month, trimmed,
                merchantFilter, directionFilter, dateFilter, toFilter, selfTransferOnly,
                false, refundVisibility, validityMode,
            )
        }
        val sourceCountFlow = if (trimmed.isEmpty()) {
            dao.reconciledSourceCountNoSearchFlow(
                providerId, categoryId, month,
                merchantFilter, directionFilter, dateFilter, toFilter, selfTransferOnly,
                false, refundVisibility, validityMode,
            )
        } else {
            dao.reconciledSourceCountFlow(
                providerId, categoryId, month, trimmed,
                merchantFilter, directionFilter, dateFilter, toFilter, selfTransferOnly,
                false, refundVisibility, validityMode,
            )
        }
        return combine(
            rowsFlow.distinctUntilChanged(),
            dao.refundLinkRowsFlow().distinctUntilChanged(),
            sourceCountFlow.distinctUntilChanged(),
        ) { rows, refunds, deduplicatedSources -> SummaryInput(rows, refunds, deduplicatedSources) }
            .map { input ->
                // 先取出调用方协程上下文（挂起函数），再交给纯计算器做协作取消检查：
                // 每 256 行检查一次，因为 flowOn + 同步 map 本身不会在循环中取消。
                val callerContext = currentCoroutineContext()
                TransactionSummaryCalculator.calculate(
                    rows = input.rows,
                    excludeSelfTransfers = excludeSelfTransfers,
                    refunds = input.refunds,
                    deduplicatedSourceCount = input.deduplicatedSources,
                    mode = mode,
                    selfTransferOnly = selfTransferOnly,
                    checkCancellation = { callerContext.ensureActive() },
                )
            }
            .flowOn(Dispatchers.Default)
    }

    private class SummaryInput(
        val rows: List<TransactionSummaryRow>,
        val refunds: List<RefundLinkRow>,
        val deduplicatedSources: Int,
    )

    /**
     * v0.8 统计页数据：**同一套 SQL 筛选**（平台 / 分类 / 商户 / 方向 / 起止日期）下的
     * 按天、按分类、按商户与按币种聚合。
     *
     * 硬约束：
     * - 筛选全部下推 SQL（[FinanceDao.reconciledSummaryRowsFlow]），不在 UI 内存过滤；
     * - 逐条判定复用 [TransactionSummaryCalculator]，因此与顶部统计卡的口径/排除完全一致；
     * - 币种分别累计，不做汇率换算；需要统一币种时由界面显式触发历史汇率（用户点击才请求）；
     * - 不写任何表，不改原始事件。
     */
    fun observeStatistics(
        providerId: String? = null,
        categoryId: String? = null,
        merchant: String? = null,
        direction: String? = null,
        dateFrom: String? = null,
        dateTo: String? = null,
        excludeSelfTransfers: Boolean = true,
        mode: SummaryMode = SummaryMode.PERSONAL,
        merchantAliases: Map<String, String> = emptyMap(),
        /**
         * v0.9（审计 P0-11）：统计页与账单页必须吃**同一份**可见性选项。
         * 此前这里把 `selfTransferOnly` 写死 false、也完全不传退款可见性，
         * 于是「隐藏本人互转」在统计页生效、在账单页又不生效，两个页面互相打脸。
         */
        selfTransferOnly: Boolean = false,
        excludeReconciledRefunds: Boolean = false,
        refundOnly: Boolean = false,
        /** v0.13.4：`false` = 无效交易也计入（默认）；`true` = 排除被标为无效的交易。 */
        excludeInvalid: Boolean = false,
        /** v0.13.4：只看被标为无效的交易。 */
        invalidOnly: Boolean = false,
    ): Flow<StatisticsSnapshot> {
        val dao = database.dao()
        val refundVisibility = when {
            refundOnly -> RefundVisibility.REFUND_ONLY.sqlMode
            excludeReconciledRefunds -> RefundVisibility.NET_FOLD.sqlMode
            else -> RefundVisibility.RAW_ALL.sqlMode
        }
        return combine(
            dao.reconciledSummaryRowsNoSearchFlow(
                providerId, categoryId, null,
                merchant?.trim()?.takeUnless { it.isEmpty() },
                direction, dateFrom, dateTo, selfTransferOnly,
                // 本人互转不在 SQL 里剔除：统计页要能报告「排除了多少笔互转」，
                // 排除逻辑统一由 StatisticsCalculator 按同一个口径执行。
                false,
                refundVisibility,
                validityModeOf(excludeInvalid, invalidOnly),
            ).distinctUntilChanged(),
            dao.refundLinkRowsFlow().distinctUntilChanged(),
            dao.observeAllSplitsFlow().distinctUntilChanged(),
        ) { rows, refunds, splits -> Triple(rows, refunds, splits) }
            .map { (rows, refunds, splits) ->
                val callerContext = currentCoroutineContext()
                val splitsByEvent = splits.groupBy { it.eventId }
                StatisticsCalculator.calculate(
                    rows = rows,
                    refunds = refunds,
                    excludeSelfTransfers = excludeSelfTransfers,
                    mode = mode,
                    merchantAliases = merchantAliases,
                    checkCancellation = { callerContext.ensureActive() },
                    splitsByEvent = splitsByEvent,
                )
            }
            .flowOn(Dispatchers.Default)
    }

    /**
     * 全库洞察输入流（供月度/年度趋势对比、固定支出识别与月度预算分析共用，一次查库多处复用）。
     */
    fun observeInsightsBase(
        excludeReconciledRefunds: Boolean = false,
        refundOnly: Boolean = false,
        excludeInvalid: Boolean = false,
        invalidOnly: Boolean = false,
    ): Flow<Triple<List<TransactionSummaryRow>, List<RefundLinkRow>, List<EventAmountSplitEntity>>> {
        val dao = database.dao()
        val refundVisibility = when {
            refundOnly -> RefundVisibility.REFUND_ONLY.sqlMode
            excludeReconciledRefunds -> RefundVisibility.NET_FOLD.sqlMode
            else -> RefundVisibility.RAW_ALL.sqlMode
        }
        return combine(
            dao.reconciledSummaryRowsNoSearchFlow(
                null, null, null, null, null, null, null, false, false,
                refundVisibility,
                validityModeOf(excludeInvalid, invalidOnly),
            ).distinctUntilChanged(),
            dao.refundLinkRowsFlow().distinctUntilChanged(),
            dao.observeAllSplitsFlow().distinctUntilChanged(),
        ) { rows, refunds, splits -> Triple(rows, refunds, splits) }
            .flowOn(Dispatchers.IO)
    }

    /** 一次性读取规范账本行 + 退款 + 拆分，用于导出清洗去重后的标准化 CSV。 */
    suspend fun loadRowsForCsvExport(): Triple<List<TransactionSummaryRow>, List<RefundLinkRow>, Map<String, List<EventAmountSplitEntity>>> =
        withContext(Dispatchers.IO) {
            val dao = database.dao()
            val rows = dao.reconciledSummaryRowsNoSearchFlow(
                null, null, null, null, null, null, null, false, false,
                RefundVisibility.RAW_ALL.sqlMode,
                VALIDITY_MODE_ALL,
            ).first()
            val refunds = dao.refundLinkRowsFlow().first()
            val splits = dao.observeAllSplitsFlow().first().groupBy { it.eventId }
            Triple(rows, refunds, splits)
        }

    /**
     * v0.5 常规规范交易列表：已确认「同一笔交易」的银行影子不显示（详情仍可查看/取消），
     * 退款抵扣的原消费带上净支出投影，已抵扣退款带上原消费 ID（界面据此说明「不计收入」）。
     *
     * 与 [observeMatchingCount]、[observeSummary] 使用**同一套**筛选条件，因此
     * 列表条数 = 计数 = 汇总的 `matchingCount`（恒等式见 [TransactionSummary]）。
     * [limit] 是去掉影子之后的条数上限。
     */
    fun observeTransactions(
        providerId: String?,
        categoryId: String?,
        month: String?,
        search: String,
        limit: Int,
        merchant: String? = null,
        direction: String? = null,
        dateFrom: String? = null,
        dateTo: String? = null,
        selfTransferOnly: Boolean = false,
        excludeSelfTransfers: Boolean = false,
        excludeReconciledRefunds: Boolean = false,
        sort: String = "TIME_DESC",
        /** 审计 §9.1：只看已匹配退款（与 [excludeReconciledRefunds] 互斥）。 */
        refundOnly: Boolean = false,
        /** v0.13.4：`false` = 无效交易也显示（默认）；`true` = 排除被标为无效的交易。 */
        excludeInvalid: Boolean = false,
        /** v0.13.4：只看被标为无效的交易。 */
        invalidOnly: Boolean = false,
        /** v0.15：手动隐藏交易的可见性（纯展示，不影响金额）。 */
        hidden: HiddenVisibility = HiddenVisibility.HIDE_HIDDEN,
        /** v0.15：「隐藏不计入个人收支的交易」规则算出的 `|id|id|` 串；空串 = 关闭。 */
        nonContributingCsv: String = "",
    ): Flow<List<EventWithProvenance>> =
        database.dao()
            .reconciledTransactionsFlow(
                providerId, categoryId, month, LedgerSearch.normalize(search), limit,
                merchant?.trim()?.takeUnless { it.isEmpty() },
                direction?.trim()?.takeUnless { it.isEmpty() },
                dateFrom?.trim()?.takeUnless { it.isEmpty() },
                dateTo?.trim()?.takeUnless { it.isEmpty() },
                selfTransferOnly,
                excludeSelfTransfers,
                refundVisibilityOf(excludeReconciledRefunds, refundOnly),
                sort,
                validityModeOf(excludeInvalid, invalidOnly),
                hidden.sqlMode,
                nonContributingCsv,
            )
            .distinctUntilChanged()
            .map { rows -> withRefundProjection(rows) }
            .flowOn(Dispatchers.IO)

    /** 与 [observeTransactions] 完全相同的筛选，但返回全库匹配条数（不受展示上限影响）。 */
    fun observeMatchingCount(
        providerId: String?,
        categoryId: String?,
        month: String?,
        search: String,
        merchant: String? = null,
        direction: String? = null,
        dateFrom: String? = null,
        dateTo: String? = null,
        selfTransferOnly: Boolean = false,
        excludeSelfTransfers: Boolean = false,
        excludeReconciledRefunds: Boolean = false,
        refundOnly: Boolean = false,
        /** v0.13.4：`false` = 无效交易也计入（默认）；`true` = 排除被标为无效的交易。 */
        excludeInvalid: Boolean = false,
        /** v0.13.4：只看被标为无效的交易。 */
        invalidOnly: Boolean = false,
        /** v0.15：手动隐藏交易的可见性（纯展示，不影响金额）。 */
        hidden: HiddenVisibility = HiddenVisibility.HIDE_HIDDEN,
        /** v0.15：「隐藏不计入个人收支的交易」规则算出的 `|id|id|` 串；空串 = 关闭。 */
        nonContributingCsv: String = "",
    ): Flow<Int> {
        val dao = database.dao()
        val normalizedSearch = LedgerSearch.normalize(search)
        val merchantFilter = merchant?.trim()?.takeUnless { it.isEmpty() }
        val directionFilter = direction?.trim()?.takeUnless { it.isEmpty() }
        val fromFilter = dateFrom?.trim()?.takeUnless { it.isEmpty() }
        val toFilter = dateTo?.trim()?.takeUnless { it.isEmpty() }
        val refundVisibility = refundVisibilityOf(excludeReconciledRefunds, refundOnly)
        val validityMode = validityModeOf(excludeInvalid, invalidOnly)
        val flow = if (normalizedSearch.isEmpty()) {
            dao.reconciledMatchingCountNoSearchFlow(
                providerId, categoryId, month,
                merchantFilter, directionFilter, fromFilter, toFilter,
                selfTransferOnly, excludeSelfTransfers, refundVisibility,
                validityMode, hidden.sqlMode, nonContributingCsv,
            )
        } else {
            dao.reconciledMatchingCountFlow(
                providerId, categoryId, month, normalizedSearch,
                merchantFilter, directionFilter, fromFilter, toFilter,
                selfTransferOnly, excludeSelfTransfers, refundVisibility,
                validityMode, hidden.sqlMode, nonContributingCsv,
            )
        }
        return flow.distinctUntilChanged().flowOn(Dispatchers.IO)
    }

    /**
     * 三个可见性布尔 → SQL 稳定整数（0 原始 / 1 折叠净额 / 2 只看退款）。
     * 折叠优先于「只看退款」不会同时成立：调用方用 [LedgerViewOptions] 保证互斥，
     * 这里只做一个确定的兜底顺序，避免真的同时传 true 时语义随实现漂移。
     */
    private fun refundVisibilityOf(foldRefunds: Boolean, refundOnly: Boolean): Int = when {
        refundOnly -> RefundVisibility.REFUND_ONLY.sqlMode
        foldRefunds -> RefundVisibility.NET_FOLD.sqlMode
        else -> RefundVisibility.RAW_ALL.sqlMode
    }

    /**
     * v0.13.4：无效交易可见性 → SQL 稳定整数（0 全部 / 1 排除无效 / 2 只看无效）。
     *
     * 「只看无效」优先：它本身就是「排除有效」的另一面，同时传两个布尔时按更具体的那个走。
     */
    private fun validityModeOf(excludeInvalid: Boolean, invalidOnly: Boolean): Int = when {
        invalidOnly -> VALIDITY_MODE_ONLY_INVALID
        excludeInvalid -> VALIDITY_MODE_EXCLUDE_INVALID
        else -> VALIDITY_MODE_ALL
    }

    /**
     * v0.6：解释一条记录为什么需要核对 / 为什么不计入日常收支（**只读**）。
     *
     * 只读诊断，不写任何表，不清除 `NEEDS_REVIEW`，不改方向/金额/状态/指纹；
     * 原因全部来自本机数据库字段（见 [ReviewExplainer]）。找不到记录时返回说明而不是抛错。
     */
    suspend fun explainReview(eventId: String): ReviewExplanation =
        ReviewExplainer.explain(database, eventId)

    /**
     * 用 [java.math.BigDecimal] 给展示行补算退款投影（SQL 里绝不做 REAL 求和）。
     *
     * - 有确认退款的原消费：`refundTotalDecimal` = 累计退款，`netExpenseDecimal` = 净支出
     *   （全退为 `0.00`，仍然计入 `includedCount`）；
     * - 已抵扣的退款：`refundParentEventId` = 原消费事件 ID（不计收入）；
     * - 退款合计取**全部**已确认退款（含其它月份的退款），不受当前筛选影响。
     */
    private suspend fun withRefundProjection(rows: List<EventWithProvenance>): List<EventWithProvenance> {
        if (rows.isEmpty()) return rows
        // SQLite 的绑定参数上限是 999（Android 上更保守）：列表上限 2000 时必须分批查询再合并，
        // 不能一次 IN 2000 个 eventId。
        val links = ArrayList<RefundLinkRow>()
        for (batch in rows.map { it.eventId }.distinct().chunked(REFUND_LOOKUP_BATCH)) {
            links += database.dao().refundLinkRowsFor(batch)
        }
        if (links.isEmpty()) return rows
        val parentBySecondary = links.associate { it.secondaryEventId to it.primaryEventId }
        val linksByParent = links.groupBy { it.primaryEventId }
        return rows.map { row ->
            val parentId = parentBySecondary[row.eventId]
            val parentLinks = linksByParent[row.eventId]
            if (parentId == null && parentLinks.isNullOrEmpty()) {
                row
            } else {
                val refundTotal = parentLinks?.let { refundTotalOf(it, row.currency) }
                row.copy(
                    refundTotalDecimal = refundTotal?.let { TransactionSummaryCalculator.formatDecimal(it) }
                        ?: row.refundTotalDecimal,
                    netExpenseDecimal = refundTotal?.let { netExpenseOf(row, it) },
                    refundParentEventId = parentId,
                )
            }
        }
    }

    private fun refundTotalOf(links: List<RefundLinkRow>, currency: String): BigDecimal {
        val code = currency.trim()
        return links
            .filter { it.currency.trim().equals(code, ignoreCase = true) }
            .fold(BigDecimal.ZERO) { acc, link ->
                acc + (StatementFlowEligibility.parseAmount(link.amountDecimal) ?: BigDecimal.ZERO)
            }
    }

    private fun netExpenseOf(row: EventWithProvenance, refundTotal: BigDecimal): String? {
        if (row.direction != "OUT") return null
        val gross = StatementFlowEligibility.parseAmount(row.amountDecimal) ?: return null
        val offset = refundTotal.min(gross)
        return TransactionSummaryCalculator.formatDecimal(gross.subtract(offset))
    }

    /**
     * 用本机已保存的原始文件，为旧事件补齐展示元数据（商户/商品/备注/支付方式/交易类型/
     * 账单分类）与建议分类。
     *
     * 匹配策略（保守，宁可留空也不猜）：
     * - 逐份源文档处理：读取 `localPath`（沿用导入时的 16 MiB 上限）并**校验 SHA-256**；
     * - 用当前解析器重新解析，再按行号 + 财务语义（金额/方向/币种/时间/类型/状态）逐条校验；
     * - v1 遗留行（`raw_records.parserVersion = 1`）只有在该语义元组**唯一**时才匹配；
     * - 任何不满足条件的行保持空元数据，计入 [EnrichmentResult.unresolvedEvents]。
     *
     * 不写源文档、不写原始行、不写审计、不新增事件，也不改任何财务字段。
     * 可在导入后任意次调用；已补齐的行（`metadataVersion = 1`）不会被重复处理。
     */
    suspend fun enrichStoredTransactions(): EnrichmentResult = withContext(Dispatchers.IO) {
        enrichmentMutex.withLock {
            val dao = database.dao()
            var updated = 0
            var unresolved = 0
            var failedDocuments = 0

            val documentIds = dao.documentIdsNeedingMetadata()
            for (documentId in documentIds) {
                coroutineContext.ensureActive()
                val pending = dao.eventsNeedingMetadata(documentId)
                if (pending.isEmpty()) continue

                val document = dao.documentById(documentId)
                val provider = document?.let { doc ->
                    ProviderKey.entries.firstOrNull { it.name == doc.providerId }
                }
                val bytes = if (document != null && provider != null) {
                    readVerifiedBytes(document)
                } else {
                    null
                }
                val parsed = if (bytes != null && document != null && provider != null) {
                    try {
                        StatementParser.parse(provider, document.fileName, bytes)
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (_: Throwable) {
                        // 解析失败（编码/格式/超限）：这份文档保持原样，交由上层提示。
                        null
                    }
                } else {
                    null
                }
                if (parsed == null) {
                    failedDocuments++
                    unresolved += pending.size
                    continue
                }

                val rowVersions = dao.rawRecordsOf(documentId).associate { it.rawId to it.parserVersion }
                val byRowNumber = parsed.events.groupBy { it.sourceRowNumber }
                val bySemantics = parsed.events.groupBy { semanticKey(it) }
                val byNativeId = parsed.events.filter { it.nativeId != null }.groupBy { it.nativeId!! }

                for (event in pending) {
                    coroutineContext.ensureActive()
                    val rowVersion = rowVersions[event.rawId] ?: CURRENT_PARSER_VERSION
                    val match = matchEvent(event, rowVersion, byRowNumber, bySemantics, byNativeId)
                    if (match == null) {
                        unresolved++
                        continue
                    }
                    val rows = dao.updateEventMetadata(
                        eventId = event.eventId,
                        merchant = match.merchant,
                        product = match.product,
                        note = match.note,
                        paymentMethod = match.paymentMethod,
                        transactionType = match.transactionType,
                        sourceCategory = match.sourceCategory,
                        suggestedCategory = match.suggestedCategory,
                        categoryOrigin = match.categoryOrigin,
                        metadataVersion = METADATA_VERSION,
                    )
                    // 0 行表示这行已被并发补齐（或已不存在）：不再重复计数。
                    if (rows == 1) updated++ else unresolved++
                }
            }
            EnrichmentResult(
                updatedEvents = updated,
                unresolvedEvents = unresolved,
                failedDocuments = failedDocuments,
            )
        }
    }

    /**
     * v17 升级后首次启动自动补刷：将 SQL 迁移无法直接处理的非常规日期写法（如 `2026年4月5日`、`2026-4-5`）
     * 用 [EventTimeParser] 规范补齐到 `occurredDateIso`。已补齐的行不会再次扫描，幂等且只写索引列。
     */
    suspend fun backfillOccurredDateIsoIfNeeded(): Int = withContext(Dispatchers.IO) {
        val dao = database.dao()
        val pending = dao.eventsNeedingDateIsoBackfill()
        if (pending.isEmpty()) return@withContext 0
        var updated = 0
        database.withTransaction {
            for (row in pending) {
                val iso = NormalizedDateIso.extract(row.occurredAtText)
                if (iso.isNotEmpty()) {
                    updated += dao.updateEventOccurredDateIso(row.eventId, iso)
                }
            }
        }
        updated
    }

    /** 读取原始文件并校验大小上限与 SHA-256；任何不符都返回 null（不猜内容）。 */
    private fun readVerifiedBytes(document: SourceDocumentEntity): ByteArray? {
        val path = document.localPath
        if (path.isBlank()) return null
        return try {
            val file = File(path)
            if (!file.isFile) return null
            if (file.length() > StatementParser.MAX_FILE_BYTES) return null
            val bytes = file.readBytes()
            if (bytes.size > StatementParser.MAX_FILE_BYTES) return null
            if (StatementParser.sha256(bytes) != document.sha256) return null
            bytes
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Throwable) {
            null
        }
    }

    /**
     * 事件 -> 解析行匹配。
     *
     * - 当前解析器（行号 = 物理行）：行号必须存在，且原生订单号/金额/方向/币种/时间/类型/状态完全一致；
     * - v1 旧行号（去空行后的逻辑序号）：先用原生订单号缩小范围，再要求语义元组**恰好一条**。
     *
     * 原生订单号是必需校验项：金额/时间相同的两笔不同订单绝不能被互相贴标签。
     */
    private fun matchEvent(
        event: NormalizedEventEntity,
        rowVersion: Int,
        byRowNumber: Map<Int, List<ParsedEvent>>,
        bySemantics: Map<String, List<ParsedEvent>>,
        byNativeId: Map<String, List<ParsedEvent>>,
    ): ParsedEvent? {
        if (rowVersion >= CURRENT_PARSER_VERSION) {
            val rowNumber = event.sourceRowNumber ?: return null
            val candidates = byRowNumber[rowNumber].orEmpty()
            if (candidates.size != 1) return null
            val candidate = candidates.single()
            return candidate.takeIf { semanticallyEqual(event, it) }
        }
        val nativeId = event.nativeId
        val candidates = if (nativeId != null) {
            byNativeId[nativeId].orEmpty()
        } else {
            bySemantics[semanticKey(event)].orEmpty()
        }
        return candidates.filter { semanticallyEqual(event, it) }.singleOrNull()
    }

    /** 财务语义 + 原生订单号一致性校验：任何一项不同都不回填，避免把元数据贴到别的交易上。 */
    private fun semanticallyEqual(event: NormalizedEventEntity, parsed: ParsedEvent): Boolean =
        event.nativeId == parsed.nativeId &&
            event.eventType == parsed.eventType &&
            event.direction == parsed.direction &&
            event.currency == parsed.currency &&
            event.occurredAtText == parsed.occurredAtText &&
            event.status == parsed.status &&
            EventIdentity.canonicalAmount(event.amountDecimal) ==
            EventIdentity.canonicalAmount(parsed.amountDecimal)

    private fun semanticKey(event: NormalizedEventEntity): String = EventIdentity.semanticKey(
        event.eventType,
        event.direction,
        event.amountDecimal,
        event.currency,
        event.occurredAtText,
        event.status,
    )

    private fun semanticKey(event: ParsedEvent): String = EventIdentity.semanticKey(
        event.eventType,
        event.direction,
        event.amountDecimal,
        event.currency,
        event.occurredAtText,
        event.status,
    )

    companion object {
        /** 当前解析器写出的元数据版本；将来规则升级时递增，可再次回填。 */
        const val METADATA_VERSION = 1

        /** 物理行号口径（v2 起）的解析器版本。 */
        const val CURRENT_PARSER_VERSION = 2

        /**
         * 退款投影查询的批量大小：远低于 SQLite 999 个绑定参数的上限，
         * 2000 条展示上限也不会触发 `too many SQL variables`。
         */
        const val REFUND_LOOKUP_BATCH = 400

        /**
         * v0.13.4：无效交易一键识别扫描上限（与整理页其它候选扫描保持一致）。
         */
        const val INVALID_SCAN_LIMIT = 5_000

        /**
         * v0.15.1：隐藏标记的「业务身份」= `providerId|nativeId`。
         *
         * `eventId` 在重新导入后会重新生成，单号不会变，所以可见性判定要同时认这两个身份
         * （规格第 8 条）。没有单号时返回空串 —— 那种行只能靠 `eventId` 命中，升级后行为不变。
         */
        fun nativeKeyOf(providerId: String, nativeId: String?): String =
            if (nativeId.isNullOrBlank()) "" else "$providerId|$nativeId"
    }
}
