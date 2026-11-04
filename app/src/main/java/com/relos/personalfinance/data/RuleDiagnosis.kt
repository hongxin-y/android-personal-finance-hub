package com.relos.personalfinance.data

import java.math.BigDecimal

/**
 * 一条交易的「规则命中诊断」（v0.16 规格 §B4）。
 *
 * 硬约束：这里**不重新发明**判定——资金性质来自 [CapitalTransferRules.diagnose]，
 * 统计贡献来自 [AccountingContributionResolver.resolve]（与正式统计同一个解析器、
 * 同一份证据），其他状态（有效性、本人互转、退款抵扣、跨来源去重、列表可见性）
 * 直接读库里已生效的决定。取不到的项放进 [unavailable]，界面显示「未计算」，
 * **不允许**用简化规则猜一个结果出来。
 */
data class RuleDiagnosis(
    val eventId: String,
    // ---- 资金性质 ----
    val capitalRuleId: String? = null,
    val capitalRuleLabel: String? = null,
    val capitalPhrase: String? = null,
    val capitalField: String? = null,
    val capitalFieldValue: String? = null,
    val capitalPriority: Int? = null,
    val capitalSource: String? = null,
    val capitalReason: String? = null,
    val guardLabel: String? = null,
    val guardPhrase: String? = null,
    // ---- 资金是否真的发生 ----
    val postingTruth: String? = null,
    val postingReasons: Set<String> = emptySet(),
    val postingOrigin: String? = null,
    val requiresReview: Boolean = false,
    // ---- 统计贡献 ----
    val personalExpense: BigDecimal? = null,
    val cashIn: BigDecimal? = null,
    val cashOut: BigDecimal? = null,
    val countsPersonalExpense: Boolean? = null,
    val countsCashFlow: Boolean? = null,
    val notCountedReason: String? = null,
    // ---- 其他状态 ----
    val validityDecision: String? = null,
    val validityOrigin: String? = null,
    val selfTransferDecision: String? = null,
    val selfTransferOrigin: String? = null,
    val selfTransferAutoReason: String? = null,
    val refundRole: String? = null,
    val refundAmount: BigDecimal? = null,
    val crossSourceRole: String? = null,
    val duplicateSourceNote: String? = null,
    val hidden: Boolean? = null,
    val unavailable: List<String> = emptyList(),
) {
    val isCapitalTransfer: Boolean get() = capitalReason != null
}

/**
 * 只读诊断仓库：给交易详情页算一次「为什么这么记」。
 *
 * 每条交易一次调用；内部只做单行查询（不扫全表、不写库、不触发重算）。
 */
class RuleDiagnosisRepository(private val database: FinanceDatabase) {

    suspend fun diagnose(eventId: String): RuleDiagnosis? {
        val dao = database.dao()
        val row = dao.summaryRowsByIds(listOf(eventId)).firstOrNull() ?: return null
        val refunds = dao.refundLinkRows()
        val parentRefunds = refunds.filter { it.primaryEventId == eventId }
        val confirmedRefund = refunds.firstOrNull { it.secondaryEventId == eventId }
        val evidence = TransactionSummaryCalculator.evidenceSnapshotOf(
            row = row,
            refundParentEventIds = if (parentRefunds.isEmpty()) emptyList() else listOf(row.eventId),
            extra = EvidenceSnapshot(duplicateSourceCanonicalId = row.duplicateSourceCanonicalId),
        )
        val splitCategories = dao.splitsForEvent(eventId)
            .mapNotNull { split -> split.amountDecimal.toBigDecimalOrNull()?.let { split.categoryId to it } }
            .toMap()
        val refundOffset = parentRefunds
            .filter { it.currency.trim() == row.currency.trim() }
            .fold(BigDecimal.ZERO) { acc, link -> acc + link.amountDecimal.toBigDecimalOrNull().orZero() }
        val contribution = AccountingContributionResolver.resolve(
            row = row,
            evidence = evidence,
            confirmedRefund = confirmedRefund != null,
            refundParent = parentRefunds.isNotEmpty(),
            refundParentConfirmed = parentRefunds.isNotEmpty(),
            confirmedRefundLink = parentRefunds.isNotEmpty(),
            refundOffset = refundOffset,
            splitCategories = splitCategories,
        )
        val capital = CapitalTransferRules.diagnose(
            merchant = row.merchant,
            transactionType = row.transactionType,
            product = row.product,
            note = row.note,
        )
        val selfStatus = SelfTransferProjection.of(row)
        val validity = dao.eventValidity(eventId)
        val links = dao.allEventLinks().filter { it.primaryEventId == eventId || it.secondaryEventId == eventId }
        val refundLink = links.firstOrNull { it.kind == LinkKind.REFUND.name }
        val sameLink = links.firstOrNull { it.kind == LinkKind.SAME_TRANSACTION.name }
        val duplicate = dao.duplicateSourceDecisionsOf(eventId).firstOrNull()
        val flag = dao.eventDisplayFlag(eventId)

        val refundRole = when {
            confirmedRefund != null -> "退款入账（已抵扣原付款）"
            parentRefunds.isNotEmpty() -> "原付款（已被退款抵扣 ${money(refundOffset)}）"
            refundLink != null -> "已建立退款关联"
            else -> "无退款抵扣"
        }
        val crossSourceRole = when {
            sameLink == null -> "无跨来源关联"
            sameLink.primaryEventId == eventId -> "主记录（与另一来源合并为同一笔）"
            else -> "被去重记录（已计入主记录，本行不再重复计入）"
        }
        val notCounted = notCountedReason(
            row = row,
            contribution = contribution,
            selfStatus = selfStatus,
            capital = capital,
            confirmedRefund = confirmedRefund != null,
            parentRefunds = parentRefunds.isNotEmpty(),
        )
        val countsExpense = contribution.personalExpense.signum() > 0
        val countsCash = contribution.cashIn.signum() > 0 || contribution.cashOut.signum() > 0
        return RuleDiagnosis(
            eventId = eventId,
            capitalRuleId = capital.hit?.ruleId,
            capitalRuleLabel = capital.hit?.label,
            capitalPhrase = capital.hit?.phrase,
            capitalField = capital.hit?.field?.label,
            capitalFieldValue = capital.hit?.fieldValue,
            capitalPriority = capital.hit?.priority,
            capitalSource = capital.hit?.source?.label ?: CapitalRuleSource.BUILT_IN.label,
            capitalReason = capital.reason,
            guardLabel = capital.guard?.label,
            guardPhrase = capital.guard?.phrase,
            postingTruth = contribution.posting.truth.name,
            postingReasons = contribution.posting.reasonCodes,
            postingOrigin = contribution.posting.origin.name,
            requiresReview = contribution.posting.requiresReview,
            personalExpense = contribution.personalExpense,
            cashIn = contribution.cashIn,
            cashOut = contribution.cashOut,
            countsPersonalExpense = countsExpense,
            countsCashFlow = countsCash,
            notCountedReason = notCounted,
            validityDecision = validity?.decision ?: "未标记",
            validityOrigin = validity?.origin,
            selfTransferDecision = selfStatus.manual?.name ?: "未标记",
            selfTransferOrigin = row.selfTransferOrigin,
            selfTransferAutoReason = selfStatus.autoReason,
            refundRole = refundRole,
            refundAmount = confirmedRefund?.amountDecimal?.toBigDecimalOrNull(),
            crossSourceRole = crossSourceRole,
            duplicateSourceNote = when {
                duplicate != null -> "已确认为重复来源，规范记录：${duplicate.canonicalEventId.take(8)}"
                row.duplicateSourceCanonicalId != null -> "候选重复来源（尚未确认）"
                else -> "未发现重复来源"
            },
            hidden = flag?.hidden ?: false,
            unavailable = emptyList(),
        )
    }

    private fun notCountedReason(
        row: TransactionSummaryRow,
        contribution: AccountingContribution,
        selfStatus: SelfTransferStatus,
        capital: CapitalDiagnosis,
        confirmedRefund: Boolean,
        parentRefunds: Boolean,
    ): String? {
        if (contribution.posting.truth == com.relos.personalfinance.data.ledger.PostingTruth.NOT_POSTED) {
            return "资金没有实际发生（未付款/已取消），按 0 计入"
        }
        if (contribution.isDuplicateSource) return "重复来源记录：同一笔只计一次，本行不计入"
        if (confirmedRefund) return "这笔本身就是退款：已用于抵扣原付款，不重复计入收入"
        if (parentRefunds) return "原付款已被退款抵扣：个人消费按净额（可能为 0）计入"
        if (selfStatus.isSelf) return "本人账户互转：个人收支口径排除（资金流水仍按方向计入）"
        if (capital.isCapitalTransfer) return "本金/账户间划转：不是消费也不是收入"
        if (contribution.personalExpense.signum() == 0 && contribution.cashIn.signum() == 0 &&
            contribution.cashOut.signum() == 0
        ) {
            return "没有产生个人收支金额（原始金额 ${row.amountDecimal.ifBlank { "未知" }} ${row.currency}）"
        }
        return null
    }

    private fun money(value: BigDecimal): String = value.setScale(2, java.math.RoundingMode.HALF_UP).toPlainString()

    private fun BigDecimal?.orZero(): BigDecimal = this ?: BigDecimal.ZERO
}
