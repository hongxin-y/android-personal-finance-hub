package com.relos.personalfinance.data

import com.relos.personalfinance.data.ledger.PostingTruth
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.math.BigDecimal
import java.math.RoundingMode
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.util.Locale

/**
 * 规格 §4.2「只读源记录溯源」：一条 normalized event 在库里能证明的**全部原始证据**。
 *
 * 为什么必须先做这个（而不是先改对账规则）：手机诊断里同一笔携程 ¥996 出现了 5 条，而预期是 4 条；
 * 但**只看条数无法判断**多出来的那条是不是同一张 PDF 的同一物理行 —— 可能是账单交叠、
 * 也可能是旧版的指纹迁移，还可能本来就是两笔真实扣款。在拿出「文件 + 行号 + 指纹 + 导入批次」
 * 之前，任何「这是重复行」的结论都只是猜测（规格 §4.3 第 4 条：同日同额也不足以证实同一物理行）。
 *
 * 因此本模型只**读**、只**陈列事实**：金额一律精确十进制（绝不 Double 运算），
 * 拒绝原因用机器可读的短代码 + 字段值（例如 `CANDIDATE_STRICT_AMOUNT_REJECTS_PEER status=交易关闭`），
 * 而不是「没匹配上」这种没有信息量的话。
 */
data class SourceProvenance(
    val eventId: String,
    val providerId: String,
    val accountId: String,
    /** 卡号/账户尾四位；账户没有卡信息时为 [CARD_LAST4_UNKNOWN]。 */
    val cardLast4: String,
    val documentId: String?,
    val fileName: String?,
    val fileSha256: String?,
    /** 原始行解析器版本（`raw_records.parserVersion`）；没有原始行时 null。 */
    val parserVersion: Int?,
    val rawId: String?,
    /** 原始行号：优先取事件的 `sourceRowNumber`，缺失时退回原始行的 `rowIndex`。 */
    val sourceRowNumber: Int?,
    val eventFingerprint: String,
    val nativeId: String?,
    /**
     * 原始页面/行：只有导入时明确记下（源文档的 `originalRange`）才有值。
     * 信用卡 PDF 解析器目前没有稳定页码字段，因此多数为 null —— 这正是「无法证明同页同行」的原因。
     */
    val pageOrRow: String?,
    /**
     * 原始行文本的稳定短哈希（SHA-256 前 [rawSummaryHashLength] 位十六进制）；没有原始行时为 null。
     *
     * 判断两条事件「是不是同一原始行」时只比它，不要比指纹 —— 指纹包含行号，
     * 旧版「每页重新编号」和新版「整文件编号」会给出不同的指纹。
     */
    val rawSummaryHash: String?,
    val occurredAtText: String,
    /** 入账日（若有），否则 null。 */
    val postedDateText: String?,
    val direction: String,
    val amountDecimal: String,
    val currency: String,
    val merchant: String,
    val paymentMethod: String,
    val status: String,
    val quality: String,
    /** 该事件作为 primary 或 secondary 参与的全部关联（双向）。 */
    val links: List<SourceProvenanceLink> = emptyList(),
    val validityDecision: String? = null,
    val validityDecisionOrigin: String? = null,
    val selfTransferDecision: String? = null,
    val selfTransferDecisionOrigin: String? = null,
    /** 建议分类来源：BILL / RULE / NONE（见 [CategoryOrigin]）。 */
    val categoryOrigin: String = CategoryOrigin.NONE,
    /** `event_categories` 里的人工分类；null = 没有人工覆盖。 */
    val manualCategory: String? = null,
    val effectiveCategory: String = TransactionCategory.UNCATEGORIZED.name,
    /** 是否存在人工金额拆分（`event_amount_splits` 有行）。 */
    val hasManualSplit: Boolean = false,
    /** 关联被拒/候选分叉的原因（代码 + 字段值），空表示没有发现分叉。 */
    val rejectedReasons: List<String> = emptyList(),
    /** 这条记录按统一口径**实际**计入统计的贡献（不能只显示原额）。 */
    val postedContribution: SourceContribution? = null,
    /** 重复来源裁决的来源（`duplicate_source_decisions.origin`）；null = 没有裁决。 */
    val duplicateSourceOrigin: String? = null,
    /** `DUPLICATE` = 自己是重复来源行，`CANONICAL` = 自己是规范表示，null = 无裁决。 */
    val duplicateSourceDecision: String? = null,
    /** 重复来源行对应的规范事件 ID（只有 `DUPLICATE` 才有）。 */
    val duplicateSourceCanonicalId: String? = null,
    /** 本次原始行摘要哈希长度，导出时原样给出，便于对方知道怎么重算。 */
    val rawSummaryHashLength: Int = LedgerSourceProvenanceRepository.RAW_SUMMARY_HASH_LENGTH,
) {
    /** 诊断页/导出用的一句话摘要（不含任何绝对路径）。 */
    fun summaryLine(): String = buildString {
        append(providerId)
        append(" · ").append(direction).append(' ').append(amountDecimal).append(' ').append(currency)
        append(" · ").append(status)
        fileName?.let { append(" · ").append(it) }
        sourceRowNumber?.let { append(" 第 ").append(it).append(" 行") }
        postedContribution?.let { contribution ->
            append(" · 计入消费 ").append(contribution.personalExpenseText())
        }
    }

    companion object {
        const val CARD_LAST4_UNKNOWN = "UNKNOWN"

        /** 拒绝原因里展示的字段值最长长度（诊断文本不展开整段备注）。 */
        const val REASON_VALUE_MAX = 40
    }
}

/**
 * 一条双向关联（事件作为 primary **或** secondary 时都列出）。
 *
 * 规格 §4.4 要求诊断文案必须能区分「同一个」与「另一个」原消费，因此这里保留双方
 * eventId + 对方金额/时间，而不是只给一句「已关联」。origin 决定修复时能不能自动替换：
 * 只有 AUTO 可以，MANUAL / UNKNOWN 必须先给用户看（规格 §4.4 最后一段）。
 */
data class SourceProvenanceLink(
    val linkId: String,
    /** [LinkKind.name]；未知值保留原串（不猜）。 */
    val kind: String,
    /** 中文标签（[LinkKind.label]）；未知值原样返回。 */
    val kindLabel: String,
    /** 本事件在这条关联里的角色：[ROLE_PRIMARY] / [ROLE_SECONDARY]。 */
    val role: String,
    val peerEventId: String,
    val peerProviderId: String? = null,
    val peerAmountDecimal: String? = null,
    val peerOccurredAtText: String? = null,
    /** [LinkOrigin.name]：AUTO / MANUAL / UNKNOWN。 */
    val origin: String = LinkOrigin.UNKNOWN.name,
) {
    companion object {
        const val ROLE_PRIMARY = "PRIMARY"
        const val ROLE_SECONDARY = "SECONDARY"
    }
}

/**
 * 一条记录按 [AccountingContributionResolver] 解析出的、**实际计入统计**的贡献。
 *
 * 原额 996.00 而实际计入 0.00，这种事实必须在诊断里直接看得到，
 * 否则用户只会看到「996 还在」。
 */
data class SourceContribution(
    val personalExpense: BigDecimal = BigDecimal.ZERO,
    val cashIn: BigDecimal = BigDecimal.ZERO,
    val cashOut: BigDecimal = BigDecimal.ZERO,
    val displayAmount: BigDecimal = BigDecimal.ZERO,
    /** 资金发生事实：POSTED / NOT_POSTED / UNKNOWN。 */
    val postingTruth: String = PostingTruth.UNKNOWN.name,
    /** 决定来源：MANUAL / AUTO / LEGACY_UNKNOWN。 */
    val origin: String = DeterminationOrigin.AUTO.name,
    /** 资金事实的理由码（[PostingFactResolver] 的常量）。 */
    val reasonCodes: List<String> = emptyList(),
    val requiresReview: Boolean = false,
    /** 分类维度贡献（合计 = 计入额）。 */
    val categoryContributions: Map<String, BigDecimal> = emptyMap(),
) {
    fun personalExpenseText(): String = formatDecimal(personalExpense)

    fun cashInText(): String = formatDecimal(cashIn)

    fun cashOutText(): String = formatDecimal(cashOut)

    fun displayAmountText(): String = formatDecimal(displayAmount)

    /** 精确到分：不足两位补零，**不**四舍五入（与统计页完全同一口径）。 */
    fun formatDecimal(value: BigDecimal): String = TransactionSummaryCalculator.formatDecimal(value)
}

/**
 * `FinanceDao.eventsWithRawContext` 的投影行：事件 + 原始行 + 源文档。
 *
 * 为什么要单独一个投影：事件表本身只存 `rawId` / `documentId` / `sourceRowNumber`，
 * 而「同一物理行」的证据（文件名、文件哈希、解析器版本、原始正文）全在 `raw_records`
 * 与 `source_documents` 里；旧数据里这三者可能分别缺失，所以用 `COALESCE` 取最接近的答案。
 */
data class SourceRawContextRow(
    val eventId: String,
    val providerId: String,
    val accountId: String,
    val eventType: String,
    val direction: String,
    val amountDecimal: String,
    val currency: String,
    val occurredAtText: String,
    val status: String,
    val quality: String,
    val nativeId: String?,
    val eventFingerprint: String,
    val rawId: String?,
    val sourceRowNumber: Int?,
    val documentId: String?,
    val fileName: String?,
    val fileSha256: String?,
    val parserVersion: Int?,
    val rawPayload: String?,
    val merchant: String,
    val product: String,
    val note: String,
    val paymentMethod: String,
    val transactionType: String,
    val sourceCategory: String,
    val suggestedCategory: String,
    val categoryOrigin: String,
    val originalRange: String?,
    val selfTransferDecision: String?,
) {
    /** 转成统计**唯一**使用的紧凑行形态（判定规则在它上面跑，不另起一套口径）。 */
    fun toSummaryRow(): TransactionSummaryRow = TransactionSummaryRow(
        eventId = eventId,
        providerId = providerId,
        amountDecimal = amountDecimal,
        currency = currency,
        direction = direction,
        status = status,
        eventType = eventType,
        quality = quality,
        occurredAtText = occurredAtText,
        selfTransferDecision = selfTransferDecision,
        merchant = merchant,
        product = product,
        note = note,
        transactionType = transactionType,
        sourceCategory = sourceCategory,
        paymentMethod = paymentMethod,
        nativeId = nativeId,
    )
}

/**
 * 与某个事件相关的一条关联（双向查询，含对端展示字段）。
 *
 * `linkId` / `kind` / `origin` / `primaryEventId` / `secondaryEventId` 对两端一致；
 * 若本事件是 primary，则 `peer*` / [eventId] 描述 secondary，反之亦然。
 */
data class SourceProvenanceLinkRow(
    val linkId: String,
    val kind: String,
    val origin: String,
    val primaryEventId: String,
    val secondaryEventId: String,
    /** 对端（不是本事件）的 eventId。 */
    val eventId: String,
    val peerProviderId: String? = null,
    val peerAmountDecimal: String? = null,
    val peerOccurredAtText: String? = null,
    val peerStatus: String? = null,
)

/**
 * 只读源记录溯源仓库（规格 §4.2）。
 *
 * 硬约束：
 * - **只读**：不写任何表、不删任何行、不改任何决定、不上传任何内容；
 * - 所有查询都走 [FinanceDao] 的 `@Query`（参数绑定，绝不拼接用户输入）；
 * - 金额一律 `BigDecimal`。
 */
class LedgerSourceProvenanceRepository(
    private val database: FinanceDatabase,
) {
    /**
     * 逐条展开事件的原始证据（顺序与 [eventIds] 一致；库里不存在的事件直接跳过）。
     *
     * @param eventIds 要溯源的事件 ID；空列表直接返回空（不发任何查询）。
     */
    suspend fun inspect(eventIds: List<String>): List<SourceProvenance> = withContext(Dispatchers.IO) {
        val ids = eventIds.filter { it.isNotBlank() }.distinct()
        if (ids.isEmpty()) return@withContext emptyList()
        val dao = database.dao()
        val rows = dao.eventsWithRawContext(ids)
        if (rows.isEmpty()) return@withContext emptyList()

        // 双向：DAO 已把每条关联展开成「本端一行」，这里直接按 eventId 分组即可。
        val linksByEvent = dao.sourceProvenanceLinks(ids).groupBy { it.eventId }
        val refundLinks = dao.refundLinkRowsFor(ids)
        val validityByEvent = dao.eventsValidityOf(ids).associateBy { it.eventId }
        val categoriesByEvent = dao.eventsCategoriesOf(ids).associateBy { it.eventId }
        val transfersByEvent = dao.eventTransfersOf(ids).associateBy { it.eventId }
        val splitsByEvent = dao.eventsSplitsOf(ids).groupBy { it.eventId }
        val accounts = dao.accountsOf(rows.map { it.accountId }.distinct()).associateBy { it.accountId }
        // 重复来源裁决（规格 §4.3）：duplicate → canonical，只读展示，不创建任何裁决。
        val duplicates = dao.duplicateDecisionsOfEvents(ids)
        val duplicateOf = duplicates.associateBy { it.duplicateEventId }
        val canonicalIds = duplicates.map { it.canonicalEventId }.toSet()

        val order = ids.withIndex().associate { it.value to it.index }
        rows.sortedWith(compareBy({ order[it.eventId] ?: Int.MAX_VALUE }, { it.eventId })).map { row ->
            val validity = validityByEvent[row.eventId]
            val transfer = transfersByEvent[row.eventId]
            val category = categoriesByEvent[row.eventId]
            val splits = splitsByEvent[row.eventId].orEmpty()
            val links = linksByEvent[row.eventId].orEmpty()
            val eventRefunds = refundLinks.filter {
                it.primaryEventId == row.eventId || it.secondaryEventId == row.eventId
            }
            val summaryRow = row.toSummaryRow()
            val contribution = AccountingContributionResolver.resolve(
                row = summaryRow,
                confirmedRefund = eventRefunds.any { it.secondaryEventId == row.eventId },
                refundParent = eventRefunds.any { it.primaryEventId == row.eventId },
                refundOffset = refundOffsetOf(eventRefunds, row.eventId, row.currency),
                splitCategories = splitCategoriesOf(splits),
            )
            val duplicate = duplicateOf[row.eventId]
            SourceProvenance(
                eventId = row.eventId,
                providerId = row.providerId,
                accountId = row.accountId,
                cardLast4 = cardLast4Of(row.accountId, accounts[row.accountId]?.maskedRef),
                documentId = row.documentId,
                fileName = row.fileName,
                fileSha256 = row.fileSha256,
                parserVersion = row.parserVersion,
                rawId = row.rawId,
                sourceRowNumber = row.sourceRowNumber,
                eventFingerprint = row.eventFingerprint,
                nativeId = row.nativeId,
                pageOrRow = pageOrRowOf(row),
                rawSummaryHash = row.rawPayload?.let { shortHash(it) },
                occurredAtText = row.occurredAtText,
                postedDateText = postedDateOf(row),
                direction = row.direction,
                amountDecimal = row.amountDecimal,
                currency = row.currency,
                merchant = row.merchant,
                paymentMethod = row.paymentMethod,
                status = row.status,
                quality = row.quality,
                links = links.map { link -> toProvenanceLink(row.eventId, link) },
                validityDecision = validity?.decision,
                validityDecisionOrigin = validity?.let { DeterminationOrigin.fromIdOrLegacy(it.origin).name },
                selfTransferDecision = transfer?.decision,
                selfTransferDecisionOrigin = transfer?.let { DeterminationOrigin.fromIdOrLegacy(it.origin).name },
                categoryOrigin = row.categoryOrigin,
                manualCategory = category?.categoryId,
                effectiveCategory = category?.categoryId?.takeIf { it.isNotBlank() } ?: row.suggestedCategory,
                hasManualSplit = splits.isNotEmpty(),
                rejectedReasons = rejectedReasons(
                    anchor = summaryRow,
                    validityOrigin = validity?.origin,
                    links = links,
                ),
                postedContribution = contribution.toSourceContribution(),
                duplicateSourceOrigin = duplicate?.origin,
                duplicateSourceDecision = when {
                    duplicate != null -> DUPLICATE_DECISION
                    row.eventId in canonicalIds -> CANONICAL_DECISION
                    else -> null
                },
                duplicateSourceCanonicalId = duplicate?.canonicalEventId,
            )
        }
    }

    /**
     * 关联被拒/候选分叉的原因（**只复述事实**，不猜意图）。
     *
     * 规格 §4.4 点名的分叉：`candidates` 用严格版 [ReconciliationRules.sameTransactionAmount]
     * （要求方向明确、状态有效），而确认用 [ReconciliationRules.sameTransactionPairAmount]
     * （额外接受「交易关闭」的钱包记录）。于是出现「能确认但候选里看不到」。
     * 这里对锚点和每个已关联的对端分别评估两条规则，把分歧写成「代码 + 字段值」。
     */
    fun rejectedReasons(
        anchor: TransactionSummaryRow,
        validityOrigin: String?,
        links: List<SourceProvenanceLinkRow>,
    ): List<String> {
        val reasons = LinkedHashSet<String>()
        if (ReconciliationRules.sameTransactionAmount(anchor) == null &&
            ReconciliationRules.sameTransactionPairAmount(anchor) != null
        ) {
            reasons += "CANDIDATE_STRICT_AMOUNT_REJECTS_ANCHOR status=${clip(anchor.status)}"
        }
        links.forEach { link ->
            when (LinkKind.fromIdOrNull(link.kind)) {
                LinkKind.SAME_TRANSACTION -> {
                    if (ReconciliationRules.sameTransactionAmount(link.toPeerSummaryRow()) == null) {
                        reasons += "CANDIDATE_STRICT_AMOUNT_REJECTS_PEER peer=${link.eventId} " +
                            "status=${clip(link.peerStatus.orEmpty())}"
                    }
                    // 旧库没有来源列：关系可能是用户点的、也可能是旧规则算的，不能自动替换。
                    when (LinkOrigin.fromIdOrUnknown(link.origin)) {
                        LinkOrigin.UNKNOWN ->
                            reasons += "LINK_ORIGIN_UNKNOWN linkId=${link.linkId} kind=${link.kind}"
                        else -> Unit
                    }
                }

                LinkKind.REFUND -> {
                    if (link.primaryEventId == anchor.eventId &&
                        ReconciliationRules.refundSecondaryAmount(anchor, allowReviewException = true) == null
                    ) {
                        reasons += "REFUND_ANCHOR_AMOUNT_UNAVAILABLE peer=${link.eventId} " +
                            "status=${clip(anchor.status)}"
                    }
                }

                null -> reasons += "LINK_KIND_UNRECOGNIZED kind=${clip(link.kind)} linkId=${link.linkId}"
            }
        }
        // 有效决定来自无法证明的历史数据：只提示，绝不当成用户确认。
        if (DeterminationOrigin.fromIdOrNull(validityOrigin) == DeterminationOrigin.LEGACY_UNKNOWN) {
            reasons += "VALIDITY_ORIGIN_LEGACY_UNKNOWN"
        }
        return reasons.toList()
    }

    /** 已确认退款累计额（只认同一币种；不同币种由确认校验拒绝，这里再防御一次）。 */
    fun refundOffsetOf(links: List<RefundLinkRow>, eventId: String, currency: String): BigDecimal {
        val code = currency.trim().lowercase(Locale.ROOT)
        return links.asSequence()
            .filter { it.primaryEventId == eventId }
            .filter { it.currency.trim().lowercase(Locale.ROOT) == code }
            .mapNotNull { StatementFlowEligibility.parseAmount(it.amountDecimal) }
            .fold(BigDecimal.ZERO) { acc, value -> acc + value }
    }

    /** 拆分项 → 分类金额（顺序稳定；是否守恒由 [AccountingContributionResolver] 判定）。 */
    fun splitCategoriesOf(splits: List<EventAmountSplitEntity>): Map<String, BigDecimal> {
        if (splits.isEmpty()) return emptyMap()
        val result = LinkedHashMap<String, BigDecimal>()
        splits.sortedBy { it.position }.forEach { split ->
            val amount = StatementFlowEligibility.parseAmount(split.amountDecimal) ?: return@forEach
            result[split.categoryId] = (result[split.categoryId] ?: BigDecimal.ZERO) + amount
        }
        return result
    }

    /**
     * 导出脱敏 JSON（**纯函数**，不碰 Android API，可在 JVM 单测）。
     *
     * 为什么默认脱敏：用户会把这份 JSON 贴进对话里求助，卡号和订单号属于隐私；
     * 但只留末四位仍然能对上账单，文件哈希只留前 [SHORT_HASH_LENGTH] 位仍然能确认
     * 「是不是同一份 PDF」。导出内容不含任何绝对路径（`localPath` 从不进入模型）。
     */
    fun exportJson(items: List<SourceProvenance>): String {
        val out = StringBuilder()
        out.append("{\n")
        out.append("  \"redacted\": true,\n")
        out.append("  \"schema\": \"").append(SCHEMA).append("\",\n")
        out.append("  \"count\": ").append(items.size).append(",\n")
        out.append("  \"events\": [")
        items.forEachIndexed { index, item ->
            if (index > 0) out.append(',')
            out.append("\n    ").append(eventJson(item))
        }
        if (items.isNotEmpty()) out.append("\n  ")
        out.append("]\n}\n")
        return out.toString()
    }

    fun eventJson(item: SourceProvenance): String = StringBuilder().apply {
        append('{')
        field("eventId", item.eventId)
        field("providerId", item.providerId)
        field("accountId", mask(item.accountId))
        field("cardLast4", item.cardLast4)
        field("documentId", item.documentId)
        field("fileName", item.fileName)
        field("fileSha256", shortHashForExport(item.fileSha256))
        field("parserVersion", item.parserVersion)
        field("rawId", item.rawId)
        field("sourceRowNumber", item.sourceRowNumber)
        field("eventFingerprint", item.eventFingerprint)
        field("nativeId", mask(item.nativeId))
        field("pageOrRow", item.pageOrRow)
        field("rawSummaryHash", item.rawSummaryHash)
        field("rawSummaryHashLength", item.rawSummaryHashLength)
        field("occurredAtText", item.occurredAtText)
        field("postedDateText", item.postedDateText)
        field("direction", item.direction)
        field("amountDecimal", item.amountDecimal)
        field("currency", item.currency)
        field("merchant", item.merchant)
        field("paymentMethod", item.paymentMethod)
        field("status", item.status)
        field("quality", item.quality)
        field("validityDecision", item.validityDecision)
        field("validityDecisionOrigin", item.validityDecisionOrigin)
        field("selfTransferDecision", item.selfTransferDecision)
        field("selfTransferDecisionOrigin", item.selfTransferDecisionOrigin)
        field("categoryOrigin", item.categoryOrigin)
        field("manualCategory", item.manualCategory)
        field("effectiveCategory", item.effectiveCategory)
        field("hasManualSplit", item.hasManualSplit)
        field("duplicateSourceDecision", item.duplicateSourceDecision)
        field("duplicateSourceCanonicalId", item.duplicateSourceCanonicalId)
        field("duplicateSourceOrigin", item.duplicateSourceOrigin)
        append(",\"links\":[")
        item.links.forEachIndexed { index, link ->
            if (index > 0) append(',')
            append('{')
            field("linkId", link.linkId)
            field("kind", link.kind)
            field("kindLabel", link.kindLabel)
            field("role", link.role)
            field("peerEventId", link.peerEventId)
            field("peerProviderId", link.peerProviderId)
            field("peerAmountDecimal", link.peerAmountDecimal)
            field("peerOccurredAtText", link.peerOccurredAtText)
            field("origin", link.origin)
            append('}')
        }
        append(']')
        append(",\"rejectedReasons\":[")
        item.rejectedReasons.forEachIndexed { index, reason ->
            if (index > 0) append(',')
            quote(reason)
        }
        append(']')
        append(",\"postedContribution\":")
        val contribution = item.postedContribution
        if (contribution == null) {
            append("null")
        } else {
            append('{')
            // 规格点名要 `postedContributionMinor`：整数分和原额并排显示，才不会把 996.00 误读成已计入。
            field("postedContributionMinor", minor(contribution.personalExpense))
            field("cashInMinor", minor(contribution.cashIn))
            field("cashOutMinor", minor(contribution.cashOut))
            field("displayAmountMinor", minor(contribution.displayAmount))
            field("amountDecimal", contribution.displayAmountText())
            field("personalExpense", contribution.personalExpenseText())
            field("cashIn", contribution.cashInText())
            field("cashOut", contribution.cashOutText())
            field("postingTruth", contribution.postingTruth)
            field("origin", contribution.origin)
            field("requiresReview", contribution.requiresReview)
            append(",\"reasonCodes\":[")
            contribution.reasonCodes.forEachIndexed { index, code ->
                if (index > 0) append(',')
                quote(code)
            }
            append(']')
            append(",\"categoryContributions\":")
            categoryJson(contribution.categoryContributions)
            append('}')
        }
        append('}')
    }.toString()

    private fun StringBuilder.categoryJson(values: Map<String, BigDecimal>) {
        append('{')
        values.entries.forEachIndexed { index, entry ->
            if (index > 0) append(',')
            quote(entry.key)
            append(":{\"minor\":")
            quote(minor(entry.value))
            append(",\"amount\":")
            quote(TransactionSummaryCalculator.formatDecimal(entry.value))
            append('}')
        }
        append('}')
    }

    private fun StringBuilder.field(name: String, value: Any?) {
        append(',')
        quote(name)
        append(':')
        when (value) {
            null -> append("null")
            is Boolean -> append(value)
            is Number -> append(value)
            else -> quote(value.toString())
        }
    }

    private fun StringBuilder.quote(value: String): StringBuilder {
        append('"')
        value.forEach { ch ->
            when (ch) {
                '"' -> append("\\\"")
                '\\' -> append("\\\\")
                '\n' -> append("\\n")
                '\r' -> append("\\r")
                '\t' -> append("\\t")
                else -> if (ch < ' ') append(String.format(Locale.ROOT, "\\u%04x", ch.code)) else append(ch)
            }
        }
        append('"')
        return this
    }

    private fun clip(value: String): String {
        val trimmed = value.trim()
        return when {
            trimmed.isEmpty() -> "''"
            trimmed.length <= SourceProvenance.REASON_VALUE_MAX -> trimmed
            else -> trimmed.take(SourceProvenance.REASON_VALUE_MAX) + "…"
        }
    }

    /**
     * 入账日：账单里只有**发生时间**（`occurredAtText`）。只有 `eventType` 明确写着「入账」
     * 的记录才把发生时间当入账日展示，其余一律 null —— 不猜。
     */
    private fun postedDateOf(row: SourceRawContextRow): String? =
        row.occurredAtText.takeIf { row.eventType.contains("入账") }

    /** 页面/行：源文档记录了账单区间时才给出（例如 `2026-01-01~2026-01-31`）。 */
    private fun pageOrRowOf(row: SourceRawContextRow): String? =
        row.originalRange?.takeIf { it.isNotBlank() }?.let { range ->
            val rowNumber = row.sourceRowNumber
            if (rowNumber == null) "range=$range" else "range=$range row=$rowNumber"
        }

    private fun toProvenanceLink(eventId: String, link: SourceProvenanceLinkRow): SourceProvenanceLink {
        val isPrimary = link.primaryEventId == eventId
        return SourceProvenanceLink(
            linkId = link.linkId,
            kind = link.kind,
            kindLabel = LinkKind.fromIdOrNull(link.kind)?.label ?: link.kind,
            role = if (isPrimary) SourceProvenanceLink.ROLE_PRIMARY else SourceProvenanceLink.ROLE_SECONDARY,
            peerEventId = link.eventId,
            peerProviderId = link.peerProviderId,
            peerAmountDecimal = link.peerAmountDecimal,
            peerOccurredAtText = link.peerOccurredAtText,
            origin = LinkOrigin.fromIdOrUnknown(link.origin).name,
        )
    }

    companion object {
        /** 导出时文件哈希展示的十六进制长度（完整哈希仍保留在 [SourceProvenance.fileSha256]）。 */
        const val SHORT_HASH_LENGTH = 12

        /** 原始摘要哈希长度：够长能对比、够短能一眼读完。 */
        const val RAW_SUMMARY_HASH_LENGTH = 16

        const val SCHEMA = "source-provenance/v1"

        /** 重复来源裁决的决定值。 */
        const val DUPLICATE_DECISION = "DUPLICATE"
        const val CANONICAL_DECISION = "CANONICAL"

        private const val HEX = "0123456789abcdef"
        private val HUNDRED = BigDecimal(100)

        /** 稳定短哈希：SHA-256 的前 [length] 位十六进制（纯函数）。 */
        fun shortHash(text: String, length: Int = RAW_SUMMARY_HASH_LENGTH): String {
            val digest = MessageDigest.getInstance("SHA-256").digest(text.toByteArray(StandardCharsets.UTF_8))
            val hex = StringBuilder(digest.size * 2)
            digest.forEach { byte ->
                hex.append(HEX[(byte.toInt() shr 4) and 0x0F])
                hex.append(HEX[byte.toInt() and 0x0F])
            }
            return hex.substring(0, length.coerceIn(1, hex.length))
        }

        /**
         * 脱敏：只保留末尾 [keep] 个字符（卡号 `****4995`、订单号 `****6349`）。
         *
         * 不长于 `2 * keep` 的值原样保留：它本身就是末四位或短单号，再遮就没法核对了。
         */
        fun mask(value: String?, keep: Int = 4): String? {
            val raw = value?.trim().orEmpty()
            if (raw.isEmpty()) return null
            if (raw.length <= keep * 2) return raw
            return "****" + raw.takeLast(keep)
        }

        /** 文件哈希的展示形式：前 [SHORT_HASH_LENGTH] 位十六进制 + `…`（绝不导出完整哈希）。 */
        fun shortHashForExport(sha256: String?): String? {
            val raw = sha256?.trim().orEmpty()
            if (raw.isEmpty()) return null
            return raw.take(SHORT_HASH_LENGTH) + "…"
        }

        /** 金额 → 整数分文本（全程 BigDecimal，无 Double）。 */
        fun minor(value: BigDecimal): String =
            value.multiply(HUNDRED).setScale(0, RoundingMode.HALF_UP).toPlainString()

        /**
         * 卡号/账户尾四位：优先账户表的 `maskedRef`，没有时退回账户 ID 里的数字尾号；
         * 完全没有卡信息写 [SourceProvenance.CARD_LAST4_UNKNOWN]（不猜银行、不猜卡号）。
         */
        fun cardLast4Of(accountId: String, maskedRef: String?): String {
            val source = maskedRef?.takeIf { it.isNotBlank() } ?: accountId
            val digits = source.filter { it.isDigit() }
            val tail = digits.takeLast(4)
            return tail.ifEmpty { SourceProvenance.CARD_LAST4_UNKNOWN }
        }
    }
}

/** 对端事件在判定规则里需要的字段（**不**拿它去算钱：币种/方向不在该查询里）。 */
internal fun SourceProvenanceLinkRow.toPeerSummaryRow(): TransactionSummaryRow = TransactionSummaryRow(
    eventId = eventId,
    providerId = peerProviderId.orEmpty(),
    amountDecimal = peerAmountDecimal.orEmpty(),
    currency = "",
    direction = "",
    status = peerStatus.orEmpty(),
    eventType = "",
    quality = "",
    occurredAtText = peerOccurredAtText.orEmpty(),
)

/** 账务贡献 → 诊断投影（金额全部保留 BigDecimal，只把枚举转成稳定字符串）。 */
internal fun AccountingContribution.toSourceContribution(): SourceContribution = SourceContribution(
    personalExpense = personalExpense,
    cashIn = cashIn,
    cashOut = cashOut,
    displayAmount = displayAmount,
    postingTruth = posting.truth.name,
    origin = origin.name,
    reasonCodes = posting.reasonCodes.sorted(),
    requiresReview = posting.requiresReview,
    categoryContributions = categoryContributions,
)
