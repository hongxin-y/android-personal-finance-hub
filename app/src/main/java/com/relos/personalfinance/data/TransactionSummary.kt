package com.relos.personalfinance.data

import java.math.BigDecimal

/**
 * 单一币种的流水汇总。**不做汇率换算、不做跨币种合计**：
 * 每个币种单独一行，UI 只能逐币种展示。
 *
 * - [incomeDecimal] / [expenseDecimal]：该币种「计入统计」记录的精确十进制合计，
 *   由 [BigDecimal] 累加得出（**绝不用 Double/Float/SQLite SUM REAL**）；
 *   输出为普通十进制字符串，至少两位小数（例如 `"0.30"`、`"12.35"`、`"100.00"`）；
 * - [includedCount]：该币种计入统计的记录条数。
 */
data class CurrencySummary(
    val currency: String,
    val incomeDecimal: String,
    val expenseDecimal: String,
    val includedCount: Int,
    /**
     * v0.5：归本期**原消费所在月份**的退款抵扣额（已经从 [expenseDecimal] 里扣除，
     * 这里只是给界面解释「已退多少」）。没有退款关联时为 `"0.00"`。
     */
    val refundOffsetDecimal: String = "0.00",
)

/**
 * 「流水汇总 / 按导入记录统计，未对账」的结果。
 *
 * 这不是对账、不是净消费、也不是投资收益：它只按导入的账单记录统计收支流水，
 * 不假设两份平台账单可以互相配对去重。
 *
 * 计数恒等式（对任意筛选条件成立）：
 * `matchingCount = includedCount + excludedSelfTransferCount + excludedUncertainCount +
 * excludedReconciledCount`
 *
 * - [matchingCount]：与交易列表**完全相同筛选条件**命中的全部记录数（不受列表展示条数
 *   / 200 或 2000 上限影响；已确认「同一笔交易」的银行影子不计入，它们只出现在
 *   [deduplicatedSourceCount] 这个独立参考计数里）；
 * - [includedCount]：计入收支统计的记录数；
 * - [excludedSelfTransferCount]：因用户勾选「排除本人账户互转」且该记录被用户手动标记为
 *   本人互转而排除的条数（未标记 / 仅提示的记录**永远**不进这个桶）；
 * - [excludedUncertainCount]：状态、方向、金额或币种不可信的记录数（见
 *   [StatementFlowEligibility]）；
 * - [excludedReconciledCount]：v0.5 已确认抵扣的退款记录数（不计收入、不计支出，
 *   抵扣额归原消费所在月份，见 [CurrencySummary.refundOffsetDecimal]）。
 */
data class TransactionSummary(
    val matchingCount: Int = 0,
    val includedCount: Int = 0,
    val excludedSelfTransferCount: Int = 0,
    val excludedUncertainCount: Int = 0,
    val currencies: List<CurrencySummary> = emptyList(),
    /** v0.5：已确认抵扣的退款记录数（不计收入）。 */
    val excludedReconciledCount: Int = 0,
    /** v0.5：当前范围省去的资金来源（银行影子）记录数；独立参考计数，不进恒等式。 */
    val deduplicatedSourceCount: Int = 0,
)

/**
 * 汇总用的紧凑投影行：只取判定与金额累加需要的字段。
 *
 * 刻意不取完整 [EventWithProvenance]，避免为了汇总把商户/商品/证据等富字段全部读进内存。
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
)

/**
 * 流水汇总的纯计算器（无数据库、无 Android 依赖，便于逐条验证边界）。
 *
 * 分桶是**顺序**的，一条记录只进一个桶：
 * 1. 勾选排除 + 用户手动 [SelfTransferDecision.SELF] -> `excludedSelfTransferCount`；
 * 2. 已确认抵扣的退款（[RefundLinkRow.secondaryEventId]）-> `excludedReconciledCount`（不计收入）；
 * 3. 否则不可信（[StatementFlowEligibility] / [ReconciliationRules.refundParentAmount] 返回 null）
 *    -> `excludedUncertainCount`；
 * 4. 其余 -> `includedCount`，并按方向/币种精确累加。有退款抵扣的原消费按**净支出**
 *    累加（全退 = 0，仍然计入 `includedCount`），抵扣额同时记入
 *    [CurrencySummary.refundOffsetDecimal]。
 *
 * v0.5 补充：退款抵扣额来自**全部**已确认退款（跨月也算），因此与当前列表可见范围无关；
 * 匹配到的退款行本身不再计收入。
 */
object TransactionSummaryCalculator {
    /**
     * @param refunds 全部已确认退款关联（[RefundLinkRow]，金额是原始十进制文本）；
     *   退款行的抵扣额归原消费，未匹配退款不在这个列表里，仍按当前入账口径统计。
     * @param deduplicatedSourceCount 当前范围被省去的银行影子记录数（独立参考计数）。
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
        checkCancellation: () -> Unit = {},
    ): TransactionSummary {
        var included = 0
        var excludedSelf = 0
        var uncertain = 0
        var reconciled = 0
        val byCurrency = sortedMapOf<String, CurrencyTotals>()
        val refundsByParent = refunds.groupBy { it.primaryEventId }
        val refundParentBySecondary = refunds.associate { it.secondaryEventId to it.primaryEventId }

        for (index in rows.indices) {
            if (index % CANCELLATION_CHECK_INTERVAL == 0) checkCancellation()
            val row = rows[index]
            val decision = SelfTransferDecision.fromIdOrNull(row.selfTransferDecision)
            if (excludeSelfTransfers && decision == SelfTransferDecision.SELF) {
                excludedSelf++
                continue
            }
            if (refundParentBySecondary.containsKey(row.eventId)) {
                // 已确认抵扣的退款：不计收入、不计支出，抵扣额已在原消费上扣除。
                reconciled++
                continue
            }
            val parentRefunds = refundsByParent[row.eventId]
            if (parentRefunds.isNullOrEmpty()) {
                val eligible = StatementFlowEligibility.evaluate(row)
                if (eligible == null) {
                    uncertain++
                    continue
                }
                included++
                val currency = row.currency.trim()
                val totals = byCurrency.getOrPut(currency) { CurrencyTotals() }
                totals.count++
                when (eligible.direction) {
                    FlowDirection.IN -> totals.income = totals.income.add(eligible.amount)
                    FlowDirection.OUT -> totals.expense = totals.expense.add(eligible.amount)
                }
                continue
            }
            // 有确认退款的原消费：净支出 = 原支出 − 累计退款（退款额归本期原消费月份）。
            val gross = ReconciliationRules.refundParentAmount(row)
            if (gross == null) {
                uncertain++
                continue
            }
            val offset = refundOffsetOf(parentRefunds, row.currency).min(gross)
            val net = gross.subtract(offset)
            included++
            val currency = row.currency.trim()
            val totals = byCurrency.getOrPut(currency) { CurrencyTotals() }
            totals.count++
            totals.expense = totals.expense.add(net)
            totals.refundOffset = totals.refundOffset.add(offset)
        }

        return TransactionSummary(
            matchingCount = rows.size,
            includedCount = included,
            excludedSelfTransferCount = excludedSelf,
            excludedUncertainCount = uncertain,
            excludedReconciledCount = reconciled,
            deduplicatedSourceCount = deduplicatedSourceCount,
            currencies = byCurrency.map { (currency, totals) ->
                CurrencySummary(
                    currency = currency,
                    incomeDecimal = formatDecimal(totals.income),
                    expenseDecimal = formatDecimal(totals.expense),
                    includedCount = totals.count,
                    refundOffsetDecimal = formatDecimal(totals.refundOffset),
                )
            },
        )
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
        var count: Int = 0
    }
}

enum class FlowDirection { IN, OUT }

/** 一条记录「是否可以计入流水统计」的判定结果：方向 + 精确金额。 */
data class EligibleFlow(val direction: FlowDirection, val amount: BigDecimal)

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
 * - 矛盾词（失败 / 关闭 / 取消 / 撤销 / 待 / 处理中 / 进行中 / 未成功 / 未支付 /
 *   未完成 / 未到账 / 冻结 / 异常 / 部分）作为纵深防御再拦一次；
 * - 招商银行 CSV 常没有状态列，解析器写成「未知」：**仅** `providerId = CMB` 且方向、
 *   金额、币种都有效时，按「银行流水已发生的资金移动」计入（本例外在测试与报告中显式记录）；
 * - 退款语义：入账方向且状态明确成功的退款计入收入流水；**出账**方向若状态提到退款、
 *   或 `eventType = REFUND` 却没有可靠的入账语义，一律不计（不把原支出重新解释成收入）。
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

    /** 招商银行无状态列时的解析器占位值。 */
    const val CMB_ABSENT_STATUS = "未知"

    fun evaluate(row: TransactionSummaryRow): EligibleFlow? {
        if (row.quality == DataQuality.NEEDS_REVIEW.name) return null
        val direction = when (row.direction) {
            "IN" -> FlowDirection.IN
            "OUT" -> FlowDirection.OUT
            else -> return null
        }
        val amount = parseAmount(row.amountDecimal) ?: return null
        if (amount.signum() <= 0) return null
        if (row.currency.isBlank()) return null
        if (!statusAllowsStatementFlow(row, direction)) return null
        return EligibleFlow(direction, amount)
    }

    /** 状态是否代表「已发生的、可计入流水的资金移动」。 */
    fun statusAllowsStatementFlow(row: TransactionSummaryRow, direction: FlowDirection): Boolean {
        val status = row.status.trim()
        val absentStatus = status.isEmpty() || status == CMB_ABSENT_STATUS
        if (absentStatus) {
            // 唯一例外：招行文件没有状态列时按已发生的银行流水计入。
            return row.providerId == ProviderKey.CMB.name && status == CMB_ABSENT_STATUS
        }
        if (!isExplicitlyCompleted(status)) return false
        val refundWording = status.contains("退款") || row.eventType == "REFUND"
        if (refundWording && direction != FlowDirection.IN) return false
        return true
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
