package com.relos.personalfinance.data

import java.math.BigDecimal
import java.math.RoundingMode
import java.time.LocalDate
import java.time.YearMonth

enum class BudgetHealth(val label: String) {
    ON_TRACK("进度正常"),
    FAST_PACE("进度偏快"),
    PROJECTED_OVER("预计超支"),
    EXCEEDED("已超预算"),
}

data class BudgetProgress(
    val key: String,
    val label: String,
    val currency: String,
    val spent: BigDecimal,
    val limit: BigDecimal,
    val projectedMonthEnd: BigDecimal,
    val ratio: Float,
    val health: BudgetHealth,
) {
    val remaining: BigDecimal get() = limit.subtract(spent)
}

enum class SpendingAlertKind {
    LARGE_EXPENSE,
    CATEGORY_SURGE,
}

data class SpendingAlert(
    val kind: SpendingAlertKind,
    val title: String,
    val detail: String,
    val amount: BigDecimal,
    val currency: String,
    /** 点提醒可下钻的目标（商户或分类 ID）。 */
    val merchant: String? = null,
    val categoryId: String? = null,
    val date: String? = null,
)

data class BudgetAnalysisSnapshot(
    val month: String = "",
    val currency: String = "CNY",
    val dayOfMonth: Int = 1,
    val daysInMonth: Int = 30,
    val currentMonthSpent: BigDecimal = BigDecimal.ZERO,
    val projectedMonthEndSpent: BigDecimal = BigDecimal.ZERO,
    val overall: BudgetProgress? = null,
    val categories: List<BudgetProgress> = emptyList(),
    val alerts: List<SpendingAlert> = emptyList(),
    val effectiveLargeThreshold: BigDecimal = BigDecimal("500.00"),
)

/**
 * 月度预算进度、月底预测与大额/异常消费提醒计算器（纯函数）。
 *
 * - 使用与统计页一致的个人消费口径（含退款净额与多分类拆分）；
 * - 按本月已过天数推算「按当前节奏月底预计支出」；
 * - 单笔大额消费：超过用户自定义阈值，或超过自动基线 `max(500, 历史中位数 × 3)`；
 * - 分类突增：本月某分类支出超过近 3 个月均值的 1.5 倍且增幅 ≥ 200。
 */
object BudgetAnalyzer {
    private val DEFAULT_LARGE_FLOOR = BigDecimal("500.00")
    private val SURGE_MULTIPLIER = BigDecimal("1.50")
    private val SURGE_MIN_DELTA = BigDecimal("200.00")

    fun analyze(
        rows: List<TransactionSummaryRow>,
        config: BudgetConfig,
        refunds: List<RefundLinkRow> = emptyList(),
        splitsByEvent: Map<String, List<EventAmountSplitEntity>> = emptyMap(),
        merchantAliases: Map<String, String> = emptyMap(),
        today: LocalDate = LocalDate.now(),
        checkCancellation: () -> Unit = {},
    ): BudgetAnalysisSnapshot {
        val currentYm = YearMonth.from(today)
        val dayOfMonth = today.dayOfMonth.coerceAtLeast(1)
        val daysInMonth = currentYm.lengthOfMonth()
        val targetCurrency = config.currency.trim().ifEmpty { "CNY" }
        val hasAliases = merchantAliases.isNotEmpty()
        val hasSplits = splitsByEvent.isNotEmpty()

        val trailingMonths = setOf(
            currentYm.minusMonths(1),
            currentYm.minusMonths(2),
            currentYm.minusMonths(3),
        )
        var currentMonthTotal = BigDecimal.ZERO
        val currentCatSpent = HashMap<String, BigDecimal>()
        val trailingCatSpent = HashMap<String, HashMap<YearMonth, BigDecimal>>()
        val allExpenseAmounts = ArrayList<BigDecimal>()
        val currentMonthExpenses = ArrayList<CurrentExpenseEntry>()

        TransactionSummaryCalculator.calculateInternal(
            rows = rows,
            excludeSelfTransfers = true,
            refunds = refunds,
            mode = SummaryMode.PERSONAL,
            checkCancellation = checkCancellation,
            onIncluded = { row, currency, _, expense ->
                if (!currency.equals(targetCurrency, ignoreCase = true) || expense.signum() <= 0) return@calculateInternal
                val date = EventTimeParser.parse(row.occurredAtText)?.date ?: return@calculateInternal
                val ym = YearMonth.of(date.year, date.monthValue)
                allExpenseAmounts.add(expense)

                val validParts = if (hasSplits) {
                    splitsByEvent[row.eventId]?.let { AmountSplitRules.validParts(row.amountDecimal, it) }
                } else null
                val catParts = if (!validParts.isNullOrEmpty()) {
                    AmountSplitRules.allocate(expense, validParts).map { part ->
                        part.categoryId.trim().ifBlank { TransactionCategory.UNCATEGORIZED.name } to part.amount
                    }
                } else {
                    listOf(row.effectiveCategory.trim().ifBlank { TransactionCategory.UNCATEGORIZED.name } to expense)
                }

                if (ym == currentYm) {
                    currentMonthTotal = currentMonthTotal.add(expense)
                    for ((catId, amt) in catParts) {
                        currentCatSpent[catId] = (currentCatSpent[catId] ?: BigDecimal.ZERO).add(amt)
                    }
                    val rawMerchant = row.merchant.trim()
                    val merchant = if (hasAliases) merchantAliases[rawMerchant.lowercase()] ?: rawMerchant else rawMerchant
                    currentMonthExpenses.add(
                        CurrentExpenseEntry(
                            merchant = merchant.ifBlank { StatisticsCalculator.UNKNOWN_MERCHANT_LABEL },
                            categoryId = catParts.first().first,
                            date = date.toString(),
                            amount = expense,
                        ),
                    )
                } else if (ym in trailingMonths) {
                    for ((catId, amt) in catParts) {
                        val byMonth = trailingCatSpent.getOrPut(catId) { HashMap() }
                        byMonth[ym] = (byMonth[ym] ?: BigDecimal.ZERO).add(amt)
                    }
                }
            },
        )

        val projectedTotal = projectMonthEnd(currentMonthTotal, dayOfMonth, daysInMonth)
        val overall = config.monthlyTotalLimit?.takeIf { it.signum() > 0 }?.let { limit ->
            progressOf(
                key = "TOTAL",
                label = "本月总预算",
                currency = targetCurrency,
                spent = currentMonthTotal,
                limit = limit,
                dayOfMonth = dayOfMonth,
                daysInMonth = daysInMonth,
            )
        }

        val categoryProgress = config.categoryLimits.entries
            .filter { it.value.signum() > 0 }
            .map { (catId, limit) ->
                progressOf(
                    key = catId,
                    label = catId,
                    currency = targetCurrency,
                    spent = currentCatSpent[catId] ?: BigDecimal.ZERO,
                    limit = limit,
                    dayOfMonth = dayOfMonth,
                    daysInMonth = daysInMonth,
                )
            }
            .sortedWith(compareByDescending<BudgetProgress> { it.ratio }.thenBy { it.key })

        // 计算大额消费阈值（用户自定义优先，否则历史中位数 3 倍且至少 500）
        val effectiveLargeThreshold = config.largeExpenseThreshold?.takeIf { it.signum() > 0 }
            ?: run {
                if (allExpenseAmounts.size < 5) {
                    DEFAULT_LARGE_FLOOR
                } else {
                    val sorted = allExpenseAmounts.sorted()
                    val median = sorted[sorted.size / 2]
                    median.multiply(BigDecimal(3)).max(DEFAULT_LARGE_FLOOR).setScale(2, RoundingMode.HALF_UP)
                }
            }

        val alerts = ArrayList<SpendingAlert>()

        // 1) 本月分类突增提醒（对比近 3 个月活跃月份均值）
        for ((catId, spent) in currentCatSpent) {
            val hist = trailingCatSpent[catId] ?: continue
            if (hist.isEmpty()) continue
            val avg = hist.values.fold(BigDecimal.ZERO) { acc, v -> acc.add(v) }
                .divide(BigDecimal(hist.size), 2, RoundingMode.HALF_UP)
            val delta = spent.subtract(avg)
            if (avg.signum() > 0 && spent >= avg.multiply(SURGE_MULTIPLIER) && delta >= SURGE_MIN_DELTA) {
                val pct = delta.multiply(BigDecimal(100)).divide(avg, 0, RoundingMode.HALF_UP).toInt()
                alerts.add(
                    SpendingAlert(
                        kind = SpendingAlertKind.CATEGORY_SURGE,
                        title = "分类支出突增",
                        detail = "较近 ${hist.size} 月均值多花 ${TransactionSummaryCalculator.formatDecimal(delta)}（+$pct%）",
                        amount = spent,
                        currency = targetCurrency,
                        categoryId = catId,
                    ),
                )
            }
        }

        // 2) 本月单笔大额消费提醒（按金额降序，最多展示前 3 笔）
        currentMonthExpenses
            .filter { it.amount >= effectiveLargeThreshold }
            .sortedByDescending { it.amount }
            .take(3)
            .forEach { entry ->
                alerts.add(
                    SpendingAlert(
                        kind = SpendingAlertKind.LARGE_EXPENSE,
                        title = "单笔大额消费 · ${entry.merchant}",
                        detail = "${entry.date} 单笔超过大额阈值 ${TransactionSummaryCalculator.formatDecimal(effectiveLargeThreshold)}",
                        amount = entry.amount,
                        currency = targetCurrency,
                        merchant = entry.merchant,
                        date = entry.date,
                    ),
                )
            }

        return BudgetAnalysisSnapshot(
            month = currentYm.toString(),
            currency = targetCurrency,
            dayOfMonth = dayOfMonth,
            daysInMonth = daysInMonth,
            currentMonthSpent = currentMonthTotal,
            projectedMonthEndSpent = projectedTotal,
            overall = overall,
            categories = categoryProgress,
            alerts = alerts,
            effectiveLargeThreshold = effectiveLargeThreshold,
        )
    }

    private fun projectMonthEnd(spent: BigDecimal, dayOfMonth: Int, daysInMonth: Int): BigDecimal {
        if (spent.signum() <= 0 || dayOfMonth <= 0) return BigDecimal.ZERO
        return spent.multiply(BigDecimal(daysInMonth))
            .divide(BigDecimal(dayOfMonth), 2, RoundingMode.HALF_UP)
    }

    private fun progressOf(
        key: String,
        label: String,
        currency: String,
        spent: BigDecimal,
        limit: BigDecimal,
        dayOfMonth: Int,
        daysInMonth: Int,
    ): BudgetProgress {
        val projected = projectMonthEnd(spent, dayOfMonth, daysInMonth)
        val ratio = if (limit.signum() > 0) {
            spent.divide(limit, 4, RoundingMode.HALF_UP).toFloat().coerceAtLeast(0f)
        } else 0f
        val calendarRatio = dayOfMonth.toFloat() / daysInMonth.toFloat()
        val health = when {
            spent > limit -> BudgetHealth.EXCEEDED
            projected > limit && dayOfMonth >= 3 -> BudgetHealth.PROJECTED_OVER
            ratio > calendarRatio + 0.15f && spent.signum() > 0 -> BudgetHealth.FAST_PACE
            else -> BudgetHealth.ON_TRACK
        }
        return BudgetProgress(
            key = key,
            label = label,
            currency = currency,
            spent = spent,
            limit = limit,
            projectedMonthEnd = projected,
            ratio = ratio,
            health = health,
        )
    }

    private class CurrentExpenseEntry(
        val merchant: String,
        val categoryId: String,
        val date: String,
        val amount: BigDecimal,
    )
}
