package com.relos.personalfinance.data

import com.relos.personalfinance.data.ledger.PostingTruth
import java.math.BigDecimal

/**
 * 统计口径（v0.6）。
 *
 * - [PERSONAL]：**个人收支**（默认）。本金/账户间资金划转、已确认退款抵扣、
 *   未匹配的退款线索都不计入日常收入/支出，而是各自进独立解释桶；
 * - [CASH_FLOW]：**去重后的资金流水**。成功本金与退款都按**原始方向**流入/流出，
 *   已关联退款也保留「消费 OUT 100 / 退款 IN 20」两条，不显示净 OUT 80；
 *   月份仍分别归各自记录。
 *
 * 两种口径都只统计同一份原始事件（不改金额/方向/状态），区别只在解释层。
 */
enum class SummaryMode {
    /** 个人收支：排除本金划转与退款抵扣，收入不再被退款/本金虚增。 */
    PERSONAL,

    /** 资金流水：去重后按原始方向展示全部资金移动（含本金与退款）。 */
    CASH_FLOW,
}

/**
 * 单一币种的流水汇总。**不做汇率换算、不做跨币种合计**：
 * 每个币种单独一行，UI 只能逐币种展示。
 *
 * - [incomeDecimal] / [expenseDecimal]：该币种**当前口径下**计入统计记录的精确十进制合计，
 *   由 [BigDecimal] 累加得出（**绝不用 Double/Float/SQLite SUM REAL**）；
 *   输出为普通十进制字符串，至少两位小数（例如 `"0.30"`、`"12.35"`、`"100.00"`）；
 * - [includedCount]：该币种计入统计的记录条数；
 * - [capitalInDecimal] / [capitalOutDecimal]：v0.6 **个人口径**下被排除的本金/资金划转金额
 *   （按原始方向分入/出，不参与 [incomeDecimal] / [expenseDecimal]）；
 * - [pendingRefundDecimal]：v0.6 **个人口径**下未匹配但明确退款线索的入账金额
 *   （不计收入，等用户确认抵扣）；
 * - [capitalUnknownDecimal]：v0.6 **个人口径**下「摘要明确是本金划转、但方向未注明」的金额
 *   （不计收支、也不猜方向）。
 *
 * 现金口径下 [capitalInDecimal] / [capitalOutDecimal] / [pendingRefundDecimal] 恒为 `"0.00"`：
 * 它们已经按原始方向计入 [incomeDecimal] / [expenseDecimal]，不再单独排除。
 */
data class CurrencySummary(
    val currency: String,
    val incomeDecimal: String,
    val expenseDecimal: String,
    val includedCount: Int,
    /**
     * v0.5：归本期**原消费所在月份**的退款抵扣额（已经从 [expenseDecimal] 里扣除，
     * 这里只是给界面解释「已退多少」）。没有退款关联时为 `"0.00"`；
     * v0.6 现金口径不做抵扣，因此恒为 `"0.00"`。
     */
    val refundOffsetDecimal: String = "0.00",
    /** v0.6 个人口径：被排除的本金/资金划转**入账**金额（解释用，不混币）。 */
    val capitalInDecimal: String = "0.00",
    /** v0.6 个人口径：被排除的本金/资金划转**出账**金额（解释用，不混币）。 */
    val capitalOutDecimal: String = "0.00",
    /** v0.6 个人口径：未匹配退款线索的入账金额（不计收入，解释用，不混币）。 */
    val pendingRefundDecimal: String = "0.00",
    /**
     * v0.6 个人口径：摘要明确是本金/账户间资金划转、但账单**没有给出收支方向**的金额
     * （解释用，不混币，**不猜测方向**）。这部分已经计入
     * [TransactionSummary.excludedCapitalTransferCount]，不属于 [incomeDecimal] / [expenseDecimal]；
     * 现金口径恒为 `"0.00"`（方向未知的流水不计入）。
     */
    val capitalUnknownDecimal: String = "0.00",
)

/**
 * 「流水汇总 / 按导入记录统计，未对账」的结果。
 *
 * 这不是对账、不是净消费、也不是投资收益：它只按导入的账单记录统计收支流水，
 * 不假设两份平台账单可以互相配对去重。
 *
 * 计数恒等式（对任意筛选条件、任意口径成立）：
 * `matchingCount = includedCount + excludedSelfTransferCount + excludedUncertainCount +
 * excludedReconciledCount + excludedCapitalTransferCount + pendingRefundCount`
 *
 * - [matchingCount]：与交易列表**完全相同筛选条件**命中的全部记录数（不受列表展示条数
 *   / 200 或 2000 上限影响；已确认「同一笔交易」的银行影子不计入，它们只出现在
 *   [deduplicatedSourceCount] 这个独立参考计数里）；
 * - [includedCount]：计入收支统计的记录数；
 * - [excludedSelfTransferCount]：因用户勾选「排除本人账户互转」且该记录被用户手动标记为
 *   本人互转而排除的条数（未标记 / 仅提示的记录**永远**不进这个桶）；
 * - [excludedUncertainCount]：状态、方向、金额或币种不可信的记录数（见
 *   [StatementFlowEligibility]）；
 * - [excludedReconciledCount]：v0.5 已确认抵扣的退款记录数（个人口径下不计收入、不计支出，
 *   抵扣额归原消费所在月份，见 [CurrencySummary.refundOffsetDecimal]）；
 * - [excludedCapitalTransferCount]：v0.6 个人口径下被识别为本金/账户间资金划转的记录数
 *   （见 [CapitalTransferRules]，金额见 [CurrencySummary.capitalInDecimal] /
 *   [CurrencySummary.capitalOutDecimal] / [CurrencySummary.capitalUnknownDecimal]）；
 *   其中「摘要明确是本金、但方向未注明」的记录也单列在这里，**不猜测方向**；
 *   现金口径下恒为 0（方向未注明/本金都按原始方向或待复核处理，不做净额抵扣）；
 * - [pendingRefundCount]：v0.6 个人口径下未匹配但**明确退款线索**的有效入账条数
 *   （不计收入，金额见 [CurrencySummary.pendingRefundDecimal]）；现金口径下恒为 0
 *   （退款按原始方向计入流水）。
 */
data class TransactionSummary(
    val matchingCount: Int = 0,
    val includedCount: Int = 0,
    val excludedSelfTransferCount: Int = 0,
    val excludedUncertainCount: Int = 0,
    val currencies: List<CurrencySummary> = emptyList(),
    /** v0.5：已确认抵扣的退款记录数（个人口径下不计收入；现金口径为 0）。 */
    val excludedReconciledCount: Int = 0,
    /** v0.5：当前范围省去的资金来源（银行影子）记录数；独立参考计数，不进恒等式。 */
    val deduplicatedSourceCount: Int = 0,
    /** v0.6 个人口径：被排除的本金/资金划转记录数（现金口径恒为 0）。 */
    val excludedCapitalTransferCount: Int = 0,
    /** v0.6 个人口径：未匹配退款线索的有效入账记录数（现金口径恒为 0）。 */
    val pendingRefundCount: Int = 0,
    /** v0.13.33：被资金事实确认「没有发生」而独占 0 贡献的记录数（「只看无效」核对用）。 */
    val notPostedCount: Int = 0,
    /** v0.13.33：资金事实待核对（关闭单无证据 / 用户决定与资金证据冲突）的记录数。 */
    val needsReviewCount: Int = 0,
)

/**
 * 汇总用的紧凑投影行：只取判定与金额累加需要的字段。
 *
 * 刻意不取完整 [EventWithProvenance]，避免为了汇总把商户/商品/证据等富字段全部读进内存。
 * v0.6 追加展示元数据（默认空串），用于识别本金划转与退款店名；**不参与事件身份**。
 */
data class TransactionSummaryRow(
    val eventId: String,
    val providerId: String,
    val amountDecimal: String,
    val currency: String,
    val direction: String,
    val status: String,
    val eventType: String,
    val quality: String,
    /** 账单时间原文（关联校验用；不参与汇总累加）。 */
    val occurredAtText: String = "",
    /** 用户手动标记：`SELF` / `NOT_SELF` / null（未决定）。 */
    val selfTransferDecision: String? = null,
    /** v0.6：账单展示元数据（默认空串，旧调用方无需改动）。 */
    val merchant: String = "",
    val product: String = "",
    val note: String = "",
    val transactionType: String = "",
    val sourceCategory: String = "",
    val paymentMethod: String = "",
    /**
     * v0.8：实际生效分类（`COALESCE(手动分类, 建议分类)`），统计页按分类汇总与筛选使用；
     * 默认空串保证既有纯函数调用方不改也能编译。
     */
    val effectiveCategory: String = "",
    /** 原生订单号，仅供严格退款原单核对；不参与统计。 */
    val nativeId: String? = null,
    /** v0.13.33：初版无效交易决定。它只影响资金贡献，不改变原始行或可见性。 */
    val validityDecision: String? = null,
    /** v0.13.33：无效交易决定的来源（`MANUAL` / `AUTO` / `LEGACY_UNKNOWN`）；null = 没有决定。 */
    val validityOrigin: String? = null,
    /** v0.13.33：本人互转决定的来源（`MANUAL` / `AUTO` / `LEGACY_UNKNOWN`）；null = 没有决定。 */
    val selfTransferOrigin: String? = null,
    /**
     * v0.14（规格 §4.3 / §5.5「必须有稳定 ID 与证据引用」）：重复来源裁决。
     *
     * 两条都是**联表投影**（`duplicate_source_decisions`），因此必须写进共用的 SELECT：
     * - [duplicateSourceDecision]：`DUPLICATE` = 这条是同一物理资金事实的重复来源行，
     *   `CANONICAL` = 它是保留下来的权威表示；null = 没有裁决；
     * - [duplicateSourceCanonicalId]：重复来源行对应的 canonical 事件 ID。
     */
    val duplicateSourceDecision: String? = null,
    val duplicateSourceCanonicalId: String? = null,
)


/**
 * 「事件 → 所属源文档」投影（历史重算预览统计涉及文件数用；不参与汇总）。
 */
data class EventDocumentId(
    val eventId: String,
    val documentId: String?,
)

/**
 * 流水汇总的纯计算器（无数据库、无 Android 依赖，便于逐条验证边界）。
 *
 * 分桶是**顺序**的，一条记录只进一个桶（[SummaryMode.PERSONAL]）：
 * 1. 勾选排除 + 本人互转语义（[SelfTransferProjection]：用户手动 [SelfTransferDecision.SELF]，
 *    v0.8 起还包括朝朝宝转入/转出的自动语义）-> `excludedSelfTransferCount`；
 *    手动 SELF 在两种口径都排除，朝朝宝自动语义只在个人收支口径排除；
 * 2. 已确认抵扣的退款（[RefundLinkRow.secondaryEventId]）-> `excludedReconciledCount`（不计收入）；
 * 3. 明确退款线索的未匹配入账（[RefundRecognition]）-> `pendingRefundCount`（不计收入，
 *    金额见 [CurrencySummary.pendingRefundDecimal]）；方向 UNKNOWN 的退款线索仍进
 *    `excludedUncertainCount`（待复核，不能直接算收入或自动抵扣）；
 * 4. 本金/账户间资金划转（[CapitalTransferRules]）：本身是可信流水 -> 按方向进
 *    `capitalIn/capitalOut`；摘要明确是本金但方向 UNKNOWN、状态已完成、金额/币种/日期有效 ->
 *    仍进 `excludedCapitalTransferCount`，金额记入 `capitalUnknownDecimal`（**不猜方向**）；
 *    其余（失败/无效日期币种金额/方向不明且无明确本金摘要）仍按不可信处理；
 *    v0.8：未勾选「排除本人互转」时，朝朝宝转入/转出仍落在这里（保持 v0.7 口径，
 *    不会因为去掉自动语义就虚增个人收支）；
 * 5. 否则不可信（[StatementFlowEligibility] / [ReconciliationRules.refundParentAmount] 返回 null）
 *    -> `excludedUncertainCount`；
 * 6. 其余 -> `includedCount`，并按方向/币种精确累加。有退款抵扣的原消费按**净支出**
 *    累加（全退 = 0，仍然计入 `includedCount`），抵扣额同时记入
 *    [CurrencySummary.refundOffsetDecimal]。
 *
 * [SummaryMode.CASH_FLOW] 是**去重后的资金流水**：不排除本金，已确认退款也按原始方向
 * 分别计入（消费 OUT 100 + 退款 IN 20，而不是净 OUT 80），因此
 * `excludedReconciledCount` / `excludedCapitalTransferCount` / `pendingRefundCount` 恒为 0，
 * 三个解释金额也恒为 `"0.00"`；已确认退款的原消费按**原额**（不净额抵扣）计入，
 * 只有它的状态歧义（如「已全额退款」）在**已确认关联**时才按已支付原额纳入。
 * 「排除本人账户互转」勾选在两种口径下都仍然生效：手动 SELF 两种口径都排除，
 * v0.8 的朝朝宝自动语义只在个人收支口径排除（资金流水按原始方向计入，一笔不丢）。
 *
 * v0.5 补充：退款抵扣额来自**全部**已确认退款（跨月也算），因此与当前列表可见范围无关；
 * 匹配到的退款行本身不再计收入。
 */
object TransactionSummaryCalculator {
    /**
     * @param refunds 全部已确认退款关联（[RefundLinkRow]，金额是原始十进制文本）；
     *   退款行的抵扣额归原消费，未匹配退款不在这个列表里。
     * @param deduplicatedSourceCount 当前范围被省去的银行影子记录数（独立参考计数）。
     * @param mode v0.6 统计口径；默认 [SummaryMode.PERSONAL]（个人收支）。
     *   放在取消钩子之前，保留既有 `calculate(rows, excludeSelfTransfers = false) { … }`
     *   尾随 lambda 调用源码兼容。
     * @param checkCancellation 协作取消钩子：默认 no-op（纯函数/单测可直接调用）；
     *   [com.relos.personalfinance.data.TransactionRepository.observeSummary] 传入
     *   `currentCoroutineContext().ensureActive()`，每 [CANCELLATION_CHECK_INTERVAL] 行检查一次，
     *   避免大历史下 `flowOn + map` 的同步循环长时间不可取消。
     */
    fun calculate(
        rows: List<TransactionSummaryRow>,
        excludeSelfTransfers: Boolean,
        refunds: List<RefundLinkRow> = emptyList(),
        deduplicatedSourceCount: Int = 0,
        mode: SummaryMode = SummaryMode.PERSONAL,
        selfTransferOnly: Boolean = false,
        checkCancellation: () -> Unit = {},
        /**
         * v0.13.33：按事件 ID 提供**额外的**跨来源证据（银行扣款等）。
         *
         * 规格 §3.3 / §6：证据不能靠调用方自觉。退款原付款证据与重复来源裁决由本计算器
         * 从传入的 `rows` / `refunds` 自己推导（见 [evidenceSnapshotOf]），调用方只需要补充
         * 它独有的外部证据（例如同账户银行扣款）。默认 `null` = 没有额外证据。
         */
        evidenceOf: ((TransactionSummaryRow) -> EvidenceSnapshot)? = null,
        /** v0.13.33：用户拆分（事件 ID → 分类金额），只有合计精确相等时才参与分类维度。 */
        splitsOf: (String) -> Map<String, BigDecimal> = { emptyMap() },
    ): TransactionSummary = calculateInternal(
        rows = rows,
        excludeSelfTransfers = excludeSelfTransfers,
        refunds = refunds,
        deduplicatedSourceCount = deduplicatedSourceCount,
        mode = mode,
        selfTransferOnly = selfTransferOnly,
        checkCancellation = checkCancellation,
        evidenceOf = evidenceOf,
        splitsOf = splitsOf,
    )

    internal fun calculateInternal(
        rows: List<TransactionSummaryRow>,
        excludeSelfTransfers: Boolean,
        refunds: List<RefundLinkRow> = emptyList(),
        deduplicatedSourceCount: Int = 0,
        mode: SummaryMode = SummaryMode.PERSONAL,
        selfTransferOnly: Boolean = false,
        checkCancellation: () -> Unit = {},
        evidenceOf: ((TransactionSummaryRow) -> EvidenceSnapshot)? = null,
        splitsOf: (String) -> Map<String, BigDecimal> = { emptyMap() },
        onExcludedSelfTransfer: ((row: TransactionSummaryRow, eligible: EligibleFlow?) -> Unit)? = null,
        onIncluded: ((row: TransactionSummaryRow, currency: String, income: BigDecimal, expense: BigDecimal) -> Unit)? = null,
    ): TransactionSummary {
        var included = 0
        var excludedSelf = 0
        var uncertain = 0
        var reconciled = 0
        var capital = 0
        var pendingRefund = 0
        var notPosted = 0
        var needsReview = 0
        val byCurrency = sortedMapOf<String, CurrencyTotals>()
        val refundsByParent = if (refunds.isEmpty()) emptyMap() else refunds.groupBy { it.primaryEventId }
        val refundParentBySecondary = if (refunds.isEmpty()) emptyMap() else refunds.associate { it.secondaryEventId to it.primaryEventId }
        val cashFlow = mode == SummaryMode.CASH_FLOW

        for (index in rows.indices) {
            if (index % CANCELLATION_CHECK_INTERVAL == 0) checkCancellation()
            val row = rows[index]
            val ctx = RowRuleContext(row)
            val isConfirmedRefund = refundParentBySecondary.containsKey(row.eventId)
            val parentRefunds = refundsByParent[row.eventId]
            val hasParentRefunds = !parentRefunds.isNullOrEmpty()
            val extraEvidence = evidenceOf?.invoke(row) ?: EvidenceSnapshot.EMPTY
            val evidence = if (!hasParentRefunds && extraEvidence === EvidenceSnapshot.EMPTY && row.duplicateSourceCanonicalId == null) {
                EvidenceSnapshot.EMPTY
            } else {
                evidenceSnapshotOf(
                    row = row,
                    refundParentEventIds = if (hasParentRefunds) listOf(row.eventId) else emptyList(),
                    extra = extraEvidence,
                )
            }
            val refundOffset = if (hasParentRefunds) refundOffsetOf(parentRefunds!!, row.currency) else BigDecimal.ZERO
            // 资金发生事实先于显示筛选、本人互转和退款投影：确认没有发生的记录只保留审计展示，
            // 有退款原付款 / 银行扣款等硬证据时按已发生处理；只是「状态写着关闭」仍然待核对，
            // 不会自动变成 0，也不会自动变成已入账（v0.13.33 spec §3.3 / §6）。
            // v0.14.0：有确认退款的原付款必须以「已付款」作为资金事实——
            // 支付宝把「支付后全额退款」的原单导出成「不计收支/交易关闭」，
            // 若先按关闭判定就会落到 NOT_POSTED，原消费和退款两笔一起消失（现金口径也看不到）。
            val contribution = AccountingContributionResolver.resolveInternal(
                ctx = ctx,
                evidence = evidence,
                confirmedRefund = isConfirmedRefund,
                refundParent = hasParentRefunds,
                refundParentConfirmed = hasParentRefunds,
                confirmedRefundLink = hasParentRefunds,
                refundOffset = refundOffset,
                splitCategories = splitsOf(row.eventId),
            )
            if (contribution.posting.requiresReview) needsReview++
            if (contribution.posting.truth == com.relos.personalfinance.data.ledger.PostingTruth.NOT_POSTED) {
                notPosted++
                continue
            }
            if (evidence.isDuplicateSource && evidence.duplicateSourceCanonicalId != row.eventId) {
                uncertain++
                continue
            }
            // v0.8：本人互转语义统一由 [SelfTransferProjection] 判定（手动 SELF 或朝朝宝自动语义）。
            // 勾选排除时：手动 SELF 两种口径都排除；朝朝宝自动语义只在个人收支口径排除，
            // 资金流水仍按原方向计入（见 excludedFromSummary）。
            val selfStatus = ctx.selfStatus
            if (SelfTransferProjection.excludedFromSummary(selfStatus, excludeSelfTransfers, mode)) {
                excludedSelf++
                onExcludedSelfTransfer?.invoke(row, ctx.eligibleFlow)
                continue
            }
            val currency = row.currency.trim()

            if (cashFlow) {
                // 资金流水：本金与退款都按原始方向计入，不做净额抵扣。
                if (isConfirmedRefund) {
                    val amount = cashFlowRefundInflow(ctx)
                    if (amount == null) {
                        uncertain++
                        continue
                    }
                    included++
                    val currencyTotals = byCurrency.getOrPut(currency) { CurrencyTotals() }
                    currencyTotals.count++
                    currencyTotals.income = currencyTotals.income.add(amount)
                    onIncluded?.invoke(row, currency, amount, BigDecimal.ZERO)
                    continue
                }
                if (hasParentRefunds) {
                    // 已确认退款的原消费：按已支付原额计入（不显示净 OUT）。
                    val gross = ReconciliationRules.refundParentAmount(row, allowNeedsReview = true, confirmedRefundLink = true)
                    if (gross == null) {
                        uncertain++
                        continue
                    }
                    included++
                    val currencyTotals = byCurrency.getOrPut(currency) { CurrencyTotals() }
                    currencyTotals.count++
                    currencyTotals.expense = currencyTotals.expense.add(gross)
                    onIncluded?.invoke(row, currency, BigDecimal.ZERO, gross)
                    continue
                }
                val eligible = ctx.eligibleFlow
                if (eligible == null) {
                    uncertain++
                    continue
                }
                included++
                val currencyTotals = byCurrency.getOrPut(currency) { CurrencyTotals() }
                currencyTotals.count++
                when (eligible.direction) {
                    FlowDirection.IN -> {
                        currencyTotals.income = currencyTotals.income.add(eligible.amount)
                        onIncluded?.invoke(row, currency, eligible.amount, BigDecimal.ZERO)
                    }
                    FlowDirection.OUT -> {
                        currencyTotals.expense = currencyTotals.expense.add(eligible.amount)
                        onIncluded?.invoke(row, currency, BigDecimal.ZERO, eligible.amount)
                    }
                }
                continue
            }

            // 只看本人互转时，未勾选排除的自动/手动本人互转按原始方向汇总，
            // 保证筛选后的列表与顶部金额一致；全量个人收支仍把本金循环单列。
            if (selfTransferOnly && !excludeSelfTransfers && selfStatus.isSelf) {
                val eligibleSelf = ctx.eligibleFlow
                if (eligibleSelf != null) {
                    included++
                    val currencyTotals = byCurrency.getOrPut(currency) { CurrencyTotals() }
                    currencyTotals.count++
                    when (eligibleSelf.direction) {
                        FlowDirection.IN -> {
                            currencyTotals.income = currencyTotals.income.add(eligibleSelf.amount)
                            onIncluded?.invoke(row, currency, eligibleSelf.amount, BigDecimal.ZERO)
                        }
                        FlowDirection.OUT -> {
                            currencyTotals.expense = currencyTotals.expense.add(eligibleSelf.amount)
                            onIncluded?.invoke(row, currency, BigDecimal.ZERO, eligibleSelf.amount)
                        }
                    }
                    continue
                }
            }
            if (isConfirmedRefund) {
                // 已确认抵扣的退款：不计收入、不计支出，抵扣额已在原消费上扣除。
                reconciled++
                continue
            }
            // v0.14.0：被候选「重复来源」标记、但尚未确认的记录按不确定处理（不计金额）。
            if (contribution.isDuplicateSource) {
                uncertain++
                continue
            }
            if (hasParentRefunds) {
                // 有确认退款的原消费：净支出 = 原支出 − 累计退款（退款额归本期原消费月份）。
                val gross = ReconciliationRules.refundParentAmount(row, allowNeedsReview = true, confirmedRefundLink = true)
                if (gross == null) {
                    uncertain++
                    continue
                }
                val offset = refundOffset.min(gross)
                val net = gross.subtract(offset)
                included++
                val currencyTotals = byCurrency.getOrPut(currency) { CurrencyTotals() }
                currencyTotals.count++
                currencyTotals.expense = currencyTotals.expense.add(net)
                currencyTotals.refundOffset = currencyTotals.refundOffset.add(offset)
                onIncluded?.invoke(row, currency, BigDecimal.ZERO, net)
                continue
            }
            val eligible = ctx.eligibleFlow
            if (RefundRecognition.isRefund(row)) {
                // 未匹配但明确退款线索：有效入账放 pendingRefund（不再当普通收入）；
                // 方向 UNKNOWN（支付宝把退款记为不计收支）仍按待复核处理。
                if (eligible != null && eligible.direction == FlowDirection.IN) {
                    pendingRefund++
                    val currencyTotals = byCurrency.getOrPut(currency) { CurrencyTotals() }
                    currencyTotals.pendingRefund = currencyTotals.pendingRefund.add(eligible.amount)
                    continue
                }
                uncertain++
                continue
            }
            // v0.14.0（黄金用例 S02）：个人口径的本金/理财判定统一交给 [AccountingContributionResolver]——
            // 它已经处理了「用户亲手标了『不是本人互转』→ 本金语义让位」与「方向未知的本金单列」，
            // 旧分支只看摘要文字，会把用户的决定覆盖掉。
            if (contribution.isCapitalTransfer) {
                when {
                    contribution.cashIn.signum() != 0 -> {
                        capital++
                        val currencyTotals = byCurrency.getOrPut(currency) { CurrencyTotals() }
                        currencyTotals.capitalIn = currencyTotals.capitalIn.add(contribution.cashIn)
                    }
                    contribution.cashOut.signum() != 0 -> {
                        capital++
                        val currencyTotals = byCurrency.getOrPut(currency) { CurrencyTotals() }
                        currencyTotals.capitalOut = currencyTotals.capitalOut.add(contribution.cashOut)
                    }
                    else -> {
                        // 摘要明确是本金划转，但账单没给方向：单列本金、金额单独解释，不猜方向。
                        // 金额是否可核由 [unknownDirectionCapitalAmount] 自己把关
                        // （失败状态、非法日期、零金额、空币种一律拒绝，留在待核对里）。
                        val unknownAmount = unknownDirectionCapitalAmount(row)
                        if (unknownAmount != null) {
                            capital++
                            val currencyTotals = byCurrency.getOrPut(currency) { CurrencyTotals() }
                            currencyTotals.capitalUnknown = currencyTotals.capitalUnknown.add(unknownAmount)
                        } else {
                            // 什么都没记入，就不要凭空建一个币种分桶（否则会出现金额全零的空桶）。
                            uncertain++
                        }
                    }
                }
                continue
            }
            if (eligible == null) {
                uncertain++
                continue
            }
            included++
            val currencyTotals = byCurrency.getOrPut(currency) { CurrencyTotals() }
            currencyTotals.count++
            when (eligible.direction) {
                FlowDirection.IN -> {
                    currencyTotals.income = currencyTotals.income.add(eligible.amount)
                    onIncluded?.invoke(row, currency, eligible.amount, BigDecimal.ZERO)
                }
                FlowDirection.OUT -> {
                    currencyTotals.expense = currencyTotals.expense.add(eligible.amount)
                    onIncluded?.invoke(row, currency, BigDecimal.ZERO, eligible.amount)
                }
            }
        }

        return TransactionSummary(
            matchingCount = rows.size,
            includedCount = included,
            excludedSelfTransferCount = excludedSelf,
            excludedUncertainCount = uncertain,
            excludedReconciledCount = reconciled,
            deduplicatedSourceCount = deduplicatedSourceCount,
            excludedCapitalTransferCount = capital,
            pendingRefundCount = pendingRefund,
            notPostedCount = notPosted,
            needsReviewCount = needsReview,
            currencies = byCurrency.map { (currency, totals) ->
                CurrencySummary(
                    currency = currency,
                    incomeDecimal = formatDecimal(totals.income),
                    expenseDecimal = formatDecimal(totals.expense),
                    includedCount = totals.count,
                    refundOffsetDecimal = formatDecimal(totals.refundOffset),
                    capitalInDecimal = formatDecimal(totals.capitalIn),
                    capitalOutDecimal = formatDecimal(totals.capitalOut),
                    pendingRefundDecimal = formatDecimal(totals.pendingRefund),
                    capitalUnknownDecimal = formatDecimal(totals.capitalUnknown),
                )
            },
        )
    }

    /**
     * v0.13.33（规格 §3.3 / §6）：从**行本身**推导资金证据，调用方不需要知道细节。
     *
     * 1. 已确认退款的原付款 → `refundParentEventIds`：退款只可能发生在已经付款之后，
     *    这是携程 ¥996「支付宝导出状态后来变成交易关闭，但钱确实扣了、也退了」的唯一证据链；
     * 2. `duplicate_source_decisions` → `duplicateSourceCanonicalId`：同一物理资金事实的重复来源
     *    只在列表里保留审计展示，不再贡献第二笔金额；
     * 3. [extra] 由调用方补充的外部证据（例如银行同账户扣款），逐项合并、去重。
     */
    fun evidenceSnapshotOf(
        row: TransactionSummaryRow,
        refundParentEventIds: List<String> = emptyList(),
        extra: EvidenceSnapshot = EvidenceSnapshot.EMPTY,
    ): EvidenceSnapshot = EvidenceSnapshot(
        bankPostedEventIds = extra.bankPostedEventIds.distinct(),
        refundParentEventIds = (refundParentEventIds + extra.refundParentEventIds).distinct(),
        crossSourceEqualAmountEventIds = extra.crossSourceEqualAmountEventIds.distinct(),
        duplicateSourceCanonicalId = extra.duplicateSourceCanonicalId ?: row.duplicateSourceCanonicalId,
    )

    /**
     * 现金口径下的已确认退款入账金额。
     *
     * 正常退款是方向 IN 的可信流水；支付宝把退款记成「不计收支」时会留下
     * 方向 UNKNOWN + 待复核的记录——用户**确认关联**后角色解释为退款入账
     * （只解释角色，**不改**原始方向/质量），因此这里按退款入账计入资金流入。
     */
    private fun cashFlowRefundInflow(ctx: RowRuleContext): BigDecimal? {
        ctx.eligibleFlow?.let { eligible ->
            return if (eligible.direction == FlowDirection.IN) eligible.amount else null
        }
        return ReconciliationRules.refundSecondaryAmount(ctx.row, allowReviewException = true)
    }

    /**
     * v0.6：「摘要明确是本金/账户间资金划转，但方向未注明」的金额。
     *
     * 只有同时满足以下条件才单列（**绝不猜方向**，也不放行坏数据）：
     * 方向 `UNKNOWN`、状态是明确完成措辞（白名单，失败/处理中/关闭一律拒绝）、
     * 金额可解析且 > 0、币种非空、日期可确认；摘要必须由 [CapitalTransferRules] 明确命中。
     * `quality = NEEDS_REVIEW` 不阻止这条**解释性**分桶，但原质量与原因完全保留。
     */
    private fun unknownDirectionCapitalAmount(row: TransactionSummaryRow): BigDecimal? {
        if (row.direction != "UNKNOWN") return null
        if (!StatementFlowEligibility.isExplicitlyCompleted(row.status)) return null
        val amount = StatementFlowEligibility.parseAmount(row.amountDecimal) ?: return null
        if (amount.signum() <= 0) return null
        if (row.currency.isBlank()) return null
        if (ReconciliationRules.instant(row.occurredAtText) == null) return null
        return amount
    }

    /** 同一币种的退款合计（币种不同的关联会被 confirm 拒绝，这里再防御一次）。 */
    private fun refundOffsetOf(refunds: List<RefundLinkRow>, currency: String): BigDecimal {
        val code = currency.trim()
        return refunds
            .filter { it.currency.trim().equals(code, ignoreCase = true) }
            .fold(BigDecimal.ZERO) { acc, row ->
                acc + (StatementFlowEligibility.parseAmount(row.amountDecimal) ?: BigDecimal.ZERO)
            }
    }

    /** 精确十进制输出：至少两位小数，不做任何舍入（只补零）。 */
    fun formatDecimal(value: BigDecimal): String =
        if (value.scale() < MONEY_SCALE) value.setScale(MONEY_SCALE).toPlainString() else value.toPlainString()

    private const val MONEY_SCALE = 2

    /** 每处理这么多行检查一次协程取消（约几百条一次，开销可忽略）。 */
    const val CANCELLATION_CHECK_INTERVAL = 256

    private class CurrencyTotals {
        var income: BigDecimal = BigDecimal.ZERO
        var expense: BigDecimal = BigDecimal.ZERO
        var refundOffset: BigDecimal = BigDecimal.ZERO
        var capitalIn: BigDecimal = BigDecimal.ZERO
        var capitalOut: BigDecimal = BigDecimal.ZERO
        var capitalUnknown: BigDecimal = BigDecimal.ZERO
        var pendingRefund: BigDecimal = BigDecimal.ZERO
        var count: Int = 0
    }
}

enum class FlowDirection { IN, OUT }

/** 一条记录「是否可以计入流水统计」的判定结果：方向 + 精确金额。 */
data class EligibleFlow(val direction: FlowDirection, val amount: BigDecimal)

/**
 * 单行统计判定期间的临时复用缓存（纯内存、生命周期仅限单次循环迭代）。
 *
 * 同一条不可变 [TransactionSummaryRow] 在一次汇总中原本会分别被
 * `PostingFactResolver`、`AccountingContributionResolver`、`SelfTransferProjection`、
 * `CapitalTransferRules`、`StatementFlowEligibility` 与 `TransactionSummaryCalculator`
 * 反复调用 4~10 次；这里保证每项纯规则判定至多执行一次，结果与逐次计算完全一致。
 */
internal class RowRuleContext(val row: TransactionSummaryRow) {
    val fields: RuleFields by lazy(LazyThreadSafetyMode.NONE) {
        RuleFields(
            merchant = row.merchant,
            product = row.product,
            note = row.note,
            transactionType = row.transactionType,
            sourceCategory = row.sourceCategory,
            paymentMethod = row.paymentMethod,
        )
    }

    private var incomeRuleComputed = false
    private var cachedIncomeRule: AutoRule? = null
    val incomeRule: AutoRule?
        get() {
            if (!incomeRuleComputed) {
                cachedIncomeRule = AutoRuleRegistry.match(AutoRuleAction.INCOME, fields, row.direction)
                incomeRuleComputed = true
            }
            return cachedIncomeRule
        }

    private var expenseRuleComputed = false
    private var cachedExpenseRule: AutoRule? = null
    val expenseRule: AutoRule?
        get() {
            if (!expenseRuleComputed) {
                cachedExpenseRule = AutoRuleRegistry.match(AutoRuleAction.EXPENSE, fields, row.direction)
                expenseRuleComputed = true
            }
            return cachedExpenseRule
        }

    private var explicitIncomeComputed = false
    private var cachedExplicitIncome = false
    val explicitIncome: Boolean
        get() {
            if (!explicitIncomeComputed) {
                cachedExplicitIncome = CapitalTransferRules.isExplicitIncomeCredit(
                    fields = fields,
                    direction = row.direction,
                    matchIncomeRule = { incomeRule },
                )
                explicitIncomeComputed = true
            }
            return cachedExplicitIncome
        }

    val explicitExpense: Boolean
        get() = expenseRule != null

    private var eligibleComputed = false
    private var cachedEligible: EligibleFlow? = null
    val eligibleFlow: EligibleFlow?
        get() {
            if (!eligibleComputed) {
                cachedEligible = StatementFlowEligibility.evaluateInternal(this)
                eligibleComputed = true
            }
            return cachedEligible
        }

    private var selfStatusComputed = false
    private var cachedSelfStatus: SelfTransferStatus? = null
    val selfStatus: SelfTransferStatus
        get() {
            if (!selfStatusComputed) {
                cachedSelfStatus = SelfTransferProjection.ofInternal(this)
                selfStatusComputed = true
            }
            return cachedSelfStatus!!
        }

    private var capitalComputed = false
    private var cachedCapital = false
    val isCapitalTransfer: Boolean
        get() {
            if (!capitalComputed) {
                cachedCapital = if (explicitIncome || explicitExpense) {
                    false
                } else {
                    CapitalTransferRules.reasonForTransaction(
                        merchant = row.merchant,
                        transactionType = row.transactionType,
                        product = row.product,
                        note = row.note,
                    ) != null
                }
                capitalComputed = true
            }
            return cachedCapital
        }
}

/**
 * 统计口径的**唯一**判定实现（保守优先：说不清就不计入，进「不可信」桶）。
 *
 * 计入统计需要同时满足：
 * - `quality != NEEDS_REVIEW`（跨文件重复候选/待复核行一律不计）；
 * - 方向必须是明确的 `IN` 或 `OUT`（`UNKNOWN` 不计）；
 * - 金额必须能解析成十进制且 `> 0`（非数字、负数、零都不计）；
 * - 币种非空（不做汇率换算，也不假设默认币种）；
 * - 状态必须是**明确的已完成**措辞，且不含失败/待处理等矛盾词。
 *
 * 状态口径（**明确白名单 + 逐字匹配**，绝不用「包含成功」这类模糊判断）：
 * - 白名单：支付成功 / 交易成功 / 已收钱 / 对方已收钱 / 收款成功 / 转账成功 /
 *   充值成功 / 提现成功 / 退款成功 / 成功 / 已完成；
 * - 白名单之外的任何状态一律进「不可信」桶，例如「提交成功」「申请成功」「受理成功」
 *   「不成功」「成功率未知」「部分成功」都**不是**已完成的资金流水证据；
 * - v0.7 钱包**入账**完成措辞（只在 `direction = IN` 且 `providerId` 是微信/支付宝时生效）：
 *   微信账单把「转账/红包已入账到零钱」写成 `已存入零钱`，另有 `已领取` / `已到账`
 *   这类只描述「钱已到我账上」的措辞。它们不含失败/待处理/部分等矛盾词，方向又必须是 IN，
 *   因此可以安全地计入收入。这条**不放宽出账方向**：`已转账` 等出账措辞仍按不可信处理，
 *   避免把「转账给他人」凭空变成消费；`UNKNOWN` 方向与 `NEEDS_REVIEW` 质量一律不计；
 * - 矛盾词（失败 / 关闭 / 取消 / 撤销 / 待 / 处理中 / 进行中 / 未成功 / 未支付 /
 *   未完成 / 未到账 / 冻结 / 异常 / 部分）作为纵深防御再拦一次；
 * - 招商银行 CSV 常没有状态列，解析器写成「未知」：**仅** `providerId = CMB` 且方向、
 *   金额、币种都有效时，按「银行流水已发生的资金移动」计入（本例外在测试与报告中显式记录）；
 * - 退款语义：入账方向且状态明确成功的退款**本身是可信流水**（v0.6 起由
 *   [TransactionSummaryCalculator] 在个人口径下放进 `pendingRefund` 桶，而不是当普通收入）；
 *   **出账**方向若状态提到退款、或 `eventType = REFUND` 却没有可靠的入账语义，一律不计
 *   （不把原支出重新解释成收入）。
 */
object StatementFlowEligibility {
    private val COMPLETED_EXACT = setOf(
        "支付成功", "交易成功", "已收钱", "对方已收钱", "收款成功", "转账成功",
        "充值成功", "提现成功", "退款成功", "成功", "已完成",
    )

    private val CONTRADICTORY_WORDS = listOf(
        "失败", "关闭", "取消", "撤销", "待", "处理中", "进行中",
        "未成功", "未支付", "未完成", "未到账", "冻结", "异常", "部分",
    )

    /**
     * 钱包（微信/支付宝）账单里**只描述「钱已经进到我账上」**的完成措辞。
     *
     * 微信个人账单把「转账/红包已入账」写成 `已存入零钱`；`已领取` / `已到账` 同理。
     * 这些措辞都逐字匹配、且只在 `direction = IN` 且来源是微信/支付宝时生效
     * （`已收钱` 同时也在主白名单里，这里重复列出只为说明入账语义）：
     * - 出账方向（如微信转出后显示 `已转账`）不在这个集合里，仍按不可信处理；
     * - 任何含失败/待处理/部分等矛盾词的文本先被 [containsContradictoryWording] 拦掉；
     * - 方向 UNKNOWN 或质量 NEEDS_REVIEW 的记录在 [evaluate] 里已经提前返回 null。
     */
    private val WALLET_INFLOW_COMPLETED = setOf(
        "已存入零钱", "已领取", "已到账", "已收钱",
    )

    /** 招商银行无状态列时的解析器占位值。 */
    const val CMB_ABSENT_STATUS = "未知"

    fun evaluate(row: TransactionSummaryRow): EligibleFlow? =
        evaluateInternal(RowRuleContext(row))

    internal fun evaluateInternal(ctx: RowRuleContext): EligibleFlow? {
        val row = ctx.row
        val explicitIncome = ctx.explicitIncome
        val explicitExpense = ctx.explicitExpense
        // 旧版本已落库的支付宝/微信收益行可能因“收/支=不计收支”被标成
        // UNKNOWN + NEEDS_REVIEW。明确收益/支出规则可以修正的仅是方向问题；
        // 日期、币种等其它待复核原因仍然保持不计入。
        if (row.quality == DataQuality.NEEDS_REVIEW.name &&
            !(row.direction == "UNKNOWN" && (explicitIncome || explicitExpense))
        ) return null
        val direction = when {
            explicitIncome -> FlowDirection.IN
            explicitExpense -> FlowDirection.OUT
            row.direction == "IN" -> FlowDirection.IN
            row.direction == "OUT" -> FlowDirection.OUT
            else -> return null
        }
        val amount = parseAmount(row.amountDecimal) ?: return null
        if (amount.signum() <= 0) return null
        if (row.currency.isBlank()) return null
        if (!statusAllowsStatementFlow(row, direction)) return null
        return EligibleFlow(direction, amount)
    }

    /**
     * v0.13.14：**跨来源同笔**配对专用的金额。
     *
     * 与 [evaluate] 的唯一区别：允许状态里出现「关闭」。
     *
     * 为什么必须放宽：「交易关闭」在支付宝里有两层含义，但对跨来源配对来说它只表示
     * 「这笔订单成立了又被关掉」，钱**已经扣过**（随后可能原路退回），银行账单里那一笔
     * 是真实的扣款。如果这里把关闭单拒之门外，钱包侧副本进不了配对，银行侧副本就会
     * 单独留在账本里被当成一笔真实支出 —— 用户看到的就是「996 的消费怎么还在，
     * 明明已经退款了」，而且总额会凭空多出一笔。
     *
     * 失败 / 取消 / 撤销 / 处理中 等其它矛盾词**仍然拒绝**，不放宽。
     */
    fun evaluateForSameTransaction(row: TransactionSummaryRow): EligibleFlow? {
        evaluate(row)?.let { return it }
        // 钱包原付款在退款后常被导出为「已全额退款/已部分退款」。这描述的是
        // 当前订单状态，不是否认先前发生过扣款；只要原始行仍是 OUT 且不是独立退款行，
        // 跨来源配对应允许它与银行实际扣款建立证据关系。退款入账仍必须是 IN。
        paymentWithCompletedRefundStatus(row)?.let { return it }
        if (!row.status.contains("关闭")) return null
        if (CONTRADICTORY_WORDS.any { it != "关闭" && row.status.contains(it) }) return null
        val direction = when (row.direction) {
            "IN" -> FlowDirection.IN
            "OUT" -> FlowDirection.OUT
            else -> return null
        }
        val amount = parseAmount(row.amountDecimal) ?: return null
        if (amount.signum() <= 0) return null
        if (row.currency.isBlank()) return null
        return EligibleFlow(direction, amount)
    }

    /**
     * 将“付款已完成、后来全额/部分退款”的订单状态与退款事件本身区分开。
     * `RefundRecognition.isRefund` 会把这些状态识别为退款线索，这对 IN 退款行是正确的，
     * 但不能因此把 OUT 原付款从跨来源支付事实中抹掉。
     */
    private fun paymentWithCompletedRefundStatus(row: TransactionSummaryRow): EligibleFlow? {
        if (row.direction != "OUT" || row.eventType == RefundRecognition.REFUND_TYPE) return null
        val status = row.status.trim()
        if (status !in setOf("已退款", "已全额退款", "已部分退款", "全额退款", "部分退款")) return null
        if (RefundRecognition.hasRefundLabel(row.merchant) ||
            RefundRecognition.hasRefundLabel(row.product) ||
            RefundRecognition.hasRefundLabel(row.note) ||
            RefundRecognition.isRefundTypeWording(row.transactionType) ||
            RefundRecognition.isRefundTypeWording(row.sourceCategory)
        ) return null
        val amount = parseAmount(row.amountDecimal) ?: return null
        if (amount.signum() <= 0 || row.currency.isBlank()) return null
        return EligibleFlow(FlowDirection.OUT, amount)
    }

    /** 状态是否代表「已发生的、可计入流水的资金移动」。 */
    fun statusAllowsStatementFlow(row: TransactionSummaryRow, direction: FlowDirection): Boolean {
        val status = row.status.trim()
        val absentStatus = status.isEmpty() || status == CMB_ABSENT_STATUS
        if (absentStatus) {
            // 唯一例外：招行文件没有状态列时按已发生的银行流水计入。
            return row.providerId == ProviderKey.CMB.name && status == CMB_ABSENT_STATUS
        }
        // 退款入账的完成状态与普通支付完成状态不是同一套文案：
        // 「已全额退款 / 已部分退款 / 退款完成 / 退款已到账」表示退款已入账，
        // 但不能加入普通 COMPLETED_EXACT（它们也可能出现在原消费的状态列）。
        val completedRefundInflow = direction == FlowDirection.IN &&
            RefundRecognition.isRefund(row) &&
            RefundRecognition.isCompletedRefundStatus(status)
        if (!isExplicitlyCompleted(status) &&
            !isWalletInflowCompleted(row, status, direction) &&
            !isWalletOutflowCompleted(row, status, direction) &&
            !completedRefundInflow
        ) return false
        val refundWording = status.contains("退款") || row.eventType == "REFUND"
        if (refundWording && direction != FlowDirection.IN) return false
        return true
    }

    /**
     * 钱包入账方向的完成措辞（见 [WALLET_INFLOW_COMPLETED]）。
     *
     * 只对微信/支付宝的 **IN** 记录生效，所以不会把「转账给他人」的出账、未知方向或
     * 待复核记录当成收入；文本仍要过一遍矛盾词防线。
     */
    fun isWalletInflowCompleted(
        row: TransactionSummaryRow,
        status: String,
        direction: FlowDirection,
    ): Boolean {
        if (direction != FlowDirection.IN) return false
        if (row.providerId != ProviderKey.WECHAT.name && row.providerId != ProviderKey.ALIPAY.name) {
            return false
        }
        val text = status.trim()
        if (text.isEmpty() || containsContradictoryWording(text)) return false
        return text in WALLET_INFLOW_COMPLETED
    }

    /** 微信账单把已完成的扫码/转账出账写成「已转账」，这是已发生的支出。 */
    fun isWalletOutflowCompleted(
        row: TransactionSummaryRow,
        status: String,
        direction: FlowDirection,
    ): Boolean {
        if (direction != FlowDirection.OUT) return false
        if (row.providerId != ProviderKey.WECHAT.name && row.providerId != ProviderKey.ALIPAY.name) return false
        return status.trim() == "已转账"
    }

    /**
     * 明确的完成措辞：**只认白名单逐字匹配**（trim 后完全相等）。
     *
     * 不做「包含成功」这类模糊判断，因为「提交成功 / 申请成功 / 受理成功 / 不成功 /
     * 成功率未知」都含有「成功」却不代表资金已到账；未识别的状态一律按不可信处理。
     */
    fun isExplicitlyCompleted(status: String): Boolean {
        val text = status.trim()
        if (text.isEmpty()) return false
        // 纵深防御：即使将来白名单写错，含矛盾词的文本也不会被当成已完成。
        if (containsContradictoryWording(text)) return false
        return text in COMPLETED_EXACT
    }

    /**
     * 状态文本是否含失败/取消/待处理等矛盾词（纵深防御，v0.5 退款原消费例外也复用它，
     * 因此「退款失败」「部分退款」「退款处理中」都不会被当成有效原消费）。
     */
    fun containsContradictoryWording(text: String): Boolean =
        CONTRADICTORY_WORDS.any { text.contains(it) }

    /** 只接受十进制数字面量；`null` 表示非数字（绝不回退成 0 参与合计）。 */
    fun parseAmount(text: String): BigDecimal? {
        val trimmed = text.trim()
        if (trimmed.isEmpty()) return null
        return try {
            BigDecimal(trimmed)
        } catch (_: NumberFormatException) {
            null
        }
    }
}
