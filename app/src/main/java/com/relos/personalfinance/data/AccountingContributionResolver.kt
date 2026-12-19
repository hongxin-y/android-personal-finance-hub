package com.relos.personalfinance.data

import com.relos.personalfinance.data.ledger.PostingTruth
import java.math.BigDecimal
import java.math.RoundingMode

/**
 * 一条记录在**当前这一次统计读取**里的资金贡献（spec §6 的单一投影）。
 *
 * 统计页、账单页顶部金额、分类汇总都从这里取，避免「列表说无效、统计说有效」这类分叉。
 * 金额一律 `BigDecimal`（原币种），**不做**跨币种相加，也不用 `Double`。
 */
data class AccountingContribution(
    val eventId: String,
    val currency: String,
    /** 资金发生事实。 */
    val posting: PostingDecision,
    /** 计入个人消费的金额（已扣掉本人互转、本金划转、重复来源、未发生）。 */
    val personalExpense: BigDecimal = BigDecimal.ZERO,
    /** 计入个人收入（资金流水口径下是流入）的金额。 */
    val cashIn: BigDecimal = BigDecimal.ZERO,
    /** 计入资金流出的金额。 */
    val cashOut: BigDecimal = BigDecimal.ZERO,
    /** 按分类拆分的实际计入额（合计 = 计入额，分类维度守恒）。 */
    val categoryContributions: Map<String, BigDecimal> = emptyMap(),
    /** 原始金额只作**核对展示**（「只看无效」里的 仅供核对）：不计入任何统计。 */
    val displayAmount: BigDecimal = BigDecimal.ZERO,
    /** 决定来源（资金事实 / 本人互转），供界面与预览区分「你定的」和「旧数据」。 */
    val origin: DeterminationOrigin = DeterminationOrigin.AUTO,
    /**
     * v0.14.0：这条记录已被判定为「重复来源记录」——只保留审计展示，不贡献任何金额。
     * 与 [posting] 无关：重复来源行本身可能确实发生过（所以不能在统计里再加一次）。
     */
    val isDuplicateSource: Boolean = false,
    /**
     * v0.14.0：这条记录按「本金/账户间划转」处理（不是个人消费，资金流水口径照旧）。
     * 只有第 6 步会置为 true——统计器据此把它计入本金桶，而不是普通支出。
     */
    val isCapitalTransfer: Boolean = false,
) {
    /** 是否有任何统计口径的贡献（全 0 表示只用于审计展示）。 */
    val contributes: Boolean
        get() = personalExpense.signum() != 0 || cashIn.signum() != 0 || cashOut.signum() != 0
}

/**
 * 账务贡献的唯一解析器（spec §6）。
 *
 * 为什么需要它：历史上「无效交易」= 写一行 `event_validity`，「本人互转」= 写一行
 * `event_transfers`，统计器再各自补一层 if，于是同一个问题有多份答案：
 * 「显示是否无效」「资金是否发生」「算不算个人消费」被同一段代码混在一起。
 * 现在只有这一处把三者合起来，输出稳定的 [AccountingContribution]。
 *
 * 判定顺序（**先资金事实，再关系，再分类**）：
 * 1. 资金事实（[PostingFactResolver]）：`NOT_POSTED` → 所有统计口径都是 0；
 *    `UNKNOWN`（待核对 / 不适用）→ 不参与任何金额；
 * 2. 重复来源记录：原始行保留可查，但只允许规范事件贡献一次；
 * 3. 已确认抵扣的退款：不计收入，抵扣额挂到原付款；
 * 4. 本人互转：不计个人消费，但资金确实移动（计入流入/流出）；
 * 5. 原付款被确认退款：个人消费按净额（原额 − 累计退款，退款按原额封顶）；
 * 6. 本金/账户间划转：不是个人消费，资金流水口径照旧；
 * 7. 普通外部收支：只有「已发生」才计入，收入/支出按 [StatementFlowEligibility]。
 *
 * 本解析器**只读**：不写数据库、不改任何决定、不删除原始行。
 */
object AccountingContributionResolver {
    const val REFUND_CATEGORY = "REFUND"
    const val INCOME_CATEGORY = "INCOME"
    val UNCATEGORIZED: String = TransactionCategory.UNCATEGORIZED.name

    /**
     * 解析一条记录的贡献。
     *
     * @param evidence 跨来源证据；默认没有证据（纯函数调用方可以只给行）。
     * @param confirmedRefund 这条记录本身是否已被确认为退款入账（`REFUND` 关联的 secondary）。
     * @param refundParent 这条记录是否是被确认退款的原付款（`REFUND` 关联的 primary）。
     * @param refundParentConfirmed v0.14.0：原付款的退款关联是否**已确认**（只算 AUTO/人工已确认的关联，
     *   未确认候选不算）。确认退款链本身就是「钱真的走了」的硬证据：支付宝把
     *   「支付后全额退款」的原单导出成「不计收支/交易关闭」，此时必须先按已付款处理，
     *   否则原消费与退款会一起从账本消失。
     * @param confirmedRefundLink 与 [refundParentConfirmed] 同义，保留可读的调用名。
     * @param refundOffset 已确认退款累计金额（只对原付款有意义，按原额封顶）。
     * @param splitCategories 用户拆分（分类 → 金额），合计等于原始金额时才参与。
     */
    fun resolve(
        row: TransactionSummaryRow,
        evidence: EvidenceSnapshot = EvidenceSnapshot.EMPTY,
        confirmedRefund: Boolean = false,
        refundParent: Boolean = false,
        refundParentConfirmed: Boolean = false,
        confirmedRefundLink: Boolean = false,
        refundOffset: BigDecimal = BigDecimal.ZERO,
        splitCategories: Map<String, BigDecimal> = emptyMap(),
    ): AccountingContribution = resolveInternal(
        ctx = RowRuleContext(row),
        evidence = evidence,
        confirmedRefund = confirmedRefund,
        refundParent = refundParent,
        refundParentConfirmed = refundParentConfirmed,
        confirmedRefundLink = confirmedRefundLink,
        refundOffset = refundOffset,
        splitCategories = splitCategories,
    )

    internal fun resolveInternal(
        ctx: RowRuleContext,
        evidence: EvidenceSnapshot = EvidenceSnapshot.EMPTY,
        confirmedRefund: Boolean = false,
        refundParent: Boolean = false,
        refundParentConfirmed: Boolean = false,
        confirmedRefundLink: Boolean = false,
        refundOffset: BigDecimal = BigDecimal.ZERO,
        splitCategories: Map<String, BigDecimal> = emptyMap(),
    ): AccountingContribution {
        val row = ctx.row
        val decisions = DecisionSnapshot.of(row)
        val refundChainProvesPosting = confirmedRefundLink || refundParentConfirmed
        val posting = PostingFactResolver.resolveInternal(
            raw = row,
            decisions = decisions,
            evidence = if (refundChainProvesPosting && !evidence.hasPostedEvidence) {
                evidence.copy(refundParentEventIds = evidence.refundParentEventIds + row.eventId)
            } else {
                evidence
            },
            statementFlowAmountProvider = { ctx.eligibleFlow?.amount },
        )
        val currency = row.currency.trim()
        val raw = parseAmount(row.amountDecimal) ?: BigDecimal.ZERO
        val base = AccountingContribution(
            eventId = row.eventId,
            currency = currency,
            posting = posting,
            origin = posting.origin,
            displayAmount = raw,
        )

        // 1. 资金没有发生：只有「仅供核对」的原始金额，任何统计口径都是 0。
        if (posting.truth == PostingTruth.NOT_POSTED) return base

        // 2. 重复来源记录：原始记录保留可查，但只允许规范事件贡献一次。
        if (evidence.isDuplicateSource) return base.copy(origin = DeterminationOrigin.MANUAL, isDuplicateSource = true)

        // 3. 已确认抵扣的退款：不计收入，抵扣额挂到原付款。
        if (confirmedRefund) {
            return base.copy(categoryContributions = mapOf(REFUND_CATEGORY to BigDecimal.ZERO))
        }

        // 4. 本人互转：不计个人消费，但资金确实移动了。
        // v0.14.0：只有**用户明确确认**（或旧数据里已经落库的决定）才算本人互转；
        // 自动规则给出的语义只是猜测——用户把它标成「不是本人互转」之后，
        // 这条记录必须回到普通收支而不是继续被自动语义排除。
        // 证据不足（待核对 / 方向未知）时也不猜：资金是否移动先由第 7 步处理。
        // 本金动作（基金申购/赎回、余额宝转出等）在这里也要**保留本金标记**：
        // 用户标了本人互转的记录仍然属于「资金搬运」，统计器要把它记进本金桶而不是普通支出。
        val selfStatus = ctx.selfStatus
        if (selfStatus.isSelf && (selfStatus.manual == SelfTransferDecision.SELF || posting.truth == PostingTruth.POSTED)) {
            val capitalPure = ctx.isCapitalTransfer
            val flow = ctx.eligibleFlow
            if (flow != null) {
                return when (flow.direction) {
                    FlowDirection.IN -> base.copy(cashIn = flow.amount, isCapitalTransfer = capitalPure)
                    FlowDirection.OUT -> base.copy(cashOut = flow.amount, isCapitalTransfer = capitalPure)
                }
            }
            // v0.14.0：流不成立（失败状态、非法日期、零金额、空币种、方向未知）时**不许**按
            // 原始金额硬造一笔资金移动——那会让坏数据被本金桶悄悄收下。只保留本金标记，
            // 让汇总器把它交给「方向未注明的本金」或待核对处理。
            return base.copy(isCapitalTransfer = capitalPure)
        }

        // 5. 原付款：个人消费按净额（原额 − 累计退款，退款按原额封顶）。
        if (refundParent) {
            val offset = refundOffset.min(raw)
            val net = raw.subtract(offset).max(BigDecimal.ZERO)
            val categories = if (categoriesSumMatches(splitCategories, raw)) {
                scaleSplits(splitCategories, net, raw)
            } else {
                mapOf(row.effectiveCategory.trim().ifEmpty { UNCATEGORIZED } to net)
            }
            return base.copy(
                personalExpense = net,
                cashOut = if (row.direction == "OUT") raw else BigDecimal.ZERO,
                categoryContributions = categories,
            )
        }

        // 6. 本金/账户间划转：不是个人消费。
        // v0.14.0：本金语义**不因**用户把某条标成「不是本人互转」而消失。
        // 「不是本人互转」只否认「这两条是我自己的账户对倒」，不否认「这是把钱挪进/挪出投资账户」；
        // 真实账单里余额宝→银行卡、黄金买入、朝朝宝转出都属于本金搬运，
        // 把它们改判成消费会把存款搬家算成花掉了（规格 manifest S02/S05）。
        if (ctx.isCapitalTransfer) {
            val flow = ctx.eligibleFlow
            val amount = flow?.amount ?: BigDecimal.ZERO
            return when (row.direction) {
                "IN" -> base.copy(cashIn = amount, isCapitalTransfer = true)
                "OUT" -> base.copy(cashOut = amount, isCapitalTransfer = true)
                else -> base.copy(isCapitalTransfer = true)
            }
        }

        // 7. 普通外部收支：只认「已发生」的事实（待核对的不虚增金额）。
        if (posting.truth != PostingTruth.POSTED) return base
        val flow = ctx.eligibleFlow ?: return base
        return when (flow.direction) {
            FlowDirection.IN -> base.copy(
                cashIn = flow.amount,
                categoryContributions = mapOf(INCOME_CATEGORY to flow.amount),
            )
            FlowDirection.OUT -> base.copy(
                personalExpense = flow.amount,
                cashOut = flow.amount,
                categoryContributions = if (categoriesSumMatches(splitCategories, flow.amount)) {
                    splitCategories
                } else {
                    mapOf(row.effectiveCategory.trim().ifEmpty { UNCATEGORIZED } to flow.amount)
                },
            )
        }
    }

    /** 这条决定是不是用户亲手写的（旧数据没有 origin 时视为「来源不明」，不算用户手写）。 */
    fun isManualDecision(origin: String?): Boolean =
        origin?.trim().equals(DeterminationOrigin.MANUAL.name, ignoreCase = true)

    /** 拆分合计必须精确等于原始金额，否则视为不完整拆分（与既有拆分规则一致）。 */
    fun categoriesSumMatches(splits: Map<String, BigDecimal>, total: BigDecimal): Boolean {
        if (splits.isEmpty()) return false
        val sum = splits.values.fold(BigDecimal.ZERO) { acc, value -> acc + value }
        return sum.compareTo(total) == 0
    }

    /** 净额按比例落到各分类（保证合计精确等于净额，最后一档吃掉舍入差）。 */
    fun scaleSplits(splits: Map<String, BigDecimal>, net: BigDecimal, gross: BigDecimal): Map<String, BigDecimal> {
        if (net.compareTo(gross) == 0) return splits
        if (gross.signum() == 0) return emptyMap()
        val result = linkedMapOf<String, BigDecimal>()
        var allocated = BigDecimal.ZERO
        val entries = splits.entries.toList()
        entries.forEachIndexed { index, entry ->
            val share = if (index == entries.lastIndex) {
                net.subtract(allocated)
            } else {
                entry.value.multiply(net).divide(gross, 2, RoundingMode.DOWN)
            }
            if (share.signum() > 0) {
                result[entry.key] = share
                allocated = allocated.add(share)
            }
        }
        return result
    }

    private fun parseAmount(raw: String): BigDecimal? =
        StatementFlowEligibility.parseAmount(raw)
}
