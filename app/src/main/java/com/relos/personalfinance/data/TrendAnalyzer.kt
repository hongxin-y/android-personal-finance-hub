package com.relos.personalfinance.data

import java.math.BigDecimal
import java.math.RoundingMode
import java.time.YearMonth

/** 单个月份或年份的收支统计点（单一币种）。 */
data class TrendPeriodPoint(
    val periodKey: String,
    val label: String,
    val currency: String,
    val income: BigDecimal = BigDecimal.ZERO,
    val expense: BigDecimal = BigDecimal.ZERO,
    val count: Int = 0,
) {
    val netIncome: BigDecimal get() = income.subtract(expense)
}

/** 引起某周期支出变化的分类/商户归因条目。 */
data class TrendDriver(
    val key: String,
    val label: String,
    val currentAmount: BigDecimal,
    val previousAmount: BigDecimal,
    val delta: BigDecimal,
    val deltaPercent: Int?,
    val topMerchants: List<TrendMerchantDelta> = emptyList(),
)

data class TrendMerchantDelta(
    val merchant: String,
    val delta: BigDecimal,
)

/** 环比（上月）或同比（去年同月）对比结果。 */
data class PeriodDelta(
    val baselinePeriod: String,
    val currentExpense: BigDecimal,
    val baselineExpense: BigDecimal,
    val expenseDelta: BigDecimal,
    val expenseDeltaPercent: Int?,
    val currentIncome: BigDecimal,
    val baselineIncome: BigDecimal,
    val incomeDelta: BigDecimal,
    val incomeDeltaPercent: Int?,
)

/** 月度/年度趋势与收支复盘完整结果（单一主币种，不跨币种相加）。 */
data class TrendComparisonSnapshot(
    val currency: String = "CNY",
    val availableCurrencies: List<String> = emptyList(),
    val focusMonth: String = "",
    val recent6Months: List<TrendPeriodPoint> = emptyList(),
    val recent12Months: List<TrendPeriodPoint> = emptyList(),
    val yearly: List<TrendPeriodPoint> = emptyList(),
    val mom: PeriodDelta? = null,
    val yoy: PeriodDelta? = null,
    val topIncreaseCategories: List<TrendDriver> = emptyList(),
    val topDecreaseCategories: List<TrendDriver> = emptyList(),
) {
    val isEmpty: Boolean get() = recent12Months.isEmpty() && yearly.isEmpty()
}

/**
 * 月度/年度趋势与环比/同比复盘纯计算器。
 *
 * 复用 [TransactionSummaryCalculator.calculateInternal] 逐行判定，
 * 与账单汇总、统计页保持 100% 同一套会计口径（个人收支/资金流水、本人互转、退款净额、多分类拆分）。
 */
object TrendAnalyzer {
    fun analyze(
        rows: List<TransactionSummaryRow>,
        refunds: List<RefundLinkRow> = emptyList(),
        splitsByEvent: Map<String, List<EventAmountSplitEntity>> = emptyMap(),
        excludeSelfTransfers: Boolean = true,
        mode: SummaryMode = SummaryMode.PERSONAL,
        merchantAliases: Map<String, String> = emptyMap(),
        preferredCurrency: String? = null,
        focusMonthOverride: String? = null,
        checkCancellation: () -> Unit = {},
    ): TrendComparisonSnapshot {
        if (rows.isEmpty()) return TrendComparisonSnapshot()

        val hasAliases = merchantAliases.isNotEmpty()
        val hasSplits = splitsByEvent.isNotEmpty()
        val countByCurrency = LinkedHashMap<String, Int>()
        val includedRows = ArrayList<IncludedTrendRow>(rows.size)

        TransactionSummaryCalculator.calculateInternal(
            rows = rows,
            excludeSelfTransfers = excludeSelfTransfers,
            refunds = refunds,
            mode = mode,
            checkCancellation = checkCancellation,
            onIncluded = { row, currency, income, expense ->
                val date = EventTimeParser.parse(row.occurredAtText)?.date ?: return@calculateInternal
                countByCurrency[currency] = (countByCurrency[currency] ?: 0) + 1
                val rawMerchant = row.merchant.trim()
                val merchant = if (hasAliases) merchantAliases[rawMerchant.lowercase()] ?: rawMerchant else rawMerchant
                val merchantLabel = merchant.ifBlank { StatisticsCalculator.UNKNOWN_MERCHANT_LABEL }

                val categorySplits: List<Pair<String, BigDecimal>> = if (expense.signum() > 0) {
                    val validParts = if (hasSplits) {
                        splitsByEvent[row.eventId]?.let { AmountSplitRules.validParts(row.amountDecimal, it) }
                    } else null
                    if (!validParts.isNullOrEmpty()) {
                        AmountSplitRules.allocate(expense, validParts).map { part ->
                            part.categoryId.trim().ifBlank { TransactionCategory.UNCATEGORIZED.name } to part.amount
                        }
                    } else {
                        listOf(row.effectiveCategory.trim().ifBlank { TransactionCategory.UNCATEGORIZED.name } to expense)
                    }
                } else {
                    emptyList()
                }

                includedRows.add(
                    IncludedTrendRow(
                        ym = YearMonth.of(date.year, date.monthValue),
                        currency = currency,
                        income = income,
                        expense = expense,
                        merchant = merchantLabel,
                        categoryExpenses = categorySplits,
                    ),
                )
            },
        )

        if (includedRows.isEmpty()) return TrendComparisonSnapshot()

        val sortedCurrencies = countByCurrency.entries
            .sortedWith(
                compareByDescending<Map.Entry<String, Int>> { it.value }
                    .thenByDescending { if (it.key.equals("CNY", ignoreCase = true)) 1 else 0 }
                    .thenBy { it.key },
            )
            .map { it.key }
        val currency = preferredCurrency?.takeIf { it in sortedCurrencies } ?: sortedCurrencies.first()

        val monthlyMap = LinkedHashMap<YearMonth, MutablePeriod>()
        val yearlyMap = LinkedHashMap<Int, MutablePeriod>()
        // month -> categoryId -> total expense
        val monthCatExpense = HashMap<YearMonth, HashMap<String, BigDecimal>>()
        // month -> categoryId -> merchant -> total expense
        val monthCatMerchantExpense = HashMap<YearMonth, HashMap<String, HashMap<String, BigDecimal>>>()

        var latestMonth: YearMonth? = null
        for (item in includedRows) {
            if (item.currency != currency) continue
            if (latestMonth == null || item.ym > latestMonth) latestMonth = item.ym
            monthlyMap.getOrPut(item.ym) { MutablePeriod() }.add(item.income, item.expense)
            yearlyMap.getOrPut(item.ym.year) { MutablePeriod() }.add(item.income, item.expense)
            if (item.categoryExpenses.isNotEmpty()) {
                val catMap = monthCatExpense.getOrPut(item.ym) { HashMap() }
                val catMerchMap = monthCatMerchantExpense.getOrPut(item.ym) { HashMap() }
                for ((catId, amt) in item.categoryExpenses) {
                    catMap[catId] = (catMap[catId] ?: BigDecimal.ZERO).add(amt)
                    val merchMap = catMerchMap.getOrPut(catId) { HashMap() }
                    merchMap[item.merchant] = (merchMap[item.merchant] ?: BigDecimal.ZERO).add(amt)
                }
            }
        }

        val anchor = focusMonthOverride
            ?.let { runCatching { YearMonth.parse(it) }.getOrNull() }
            ?: latestMonth
            ?: return TrendComparisonSnapshot(currency = currency, availableCurrencies = sortedCurrencies)

        fun buildMonthSeries(count: Int): List<TrendPeriodPoint> {
            val start = anchor.minusMonths((count - 1).toLong())
            val result = ArrayList<TrendPeriodPoint>(count)
            for (i in 0 until count) {
                val ym = start.plusMonths(i.toLong())
                val bucket = monthlyMap[ym]
                result.add(
                    TrendPeriodPoint(
                        periodKey = ym.toString(),
                        label = "${ym.monthValue}月",
                        currency = currency,
                        income = bucket?.income ?: BigDecimal.ZERO,
                        expense = bucket?.expense ?: BigDecimal.ZERO,
                        count = bucket?.count ?: 0,
                    ),
                )
            }
            return result
        }

        val yearly = yearlyMap.entries
            .sortedBy { it.key }
            .map { (year, bucket) ->
                TrendPeriodPoint(
                    periodKey = year.toString(),
                    label = "${year}年",
                    currency = currency,
                    income = bucket.income,
                    expense = bucket.expense,
                    count = bucket.count,
                )
            }

        val currentBucket = monthlyMap[anchor] ?: MutablePeriod()
        val prevMonth = anchor.minusMonths(1)
        val prevYearMonth = anchor.minusYears(1)

        val mom = monthlyMap[prevMonth]?.let { prev ->
            buildDelta(prevMonth.toString(), currentBucket, prev)
        }
        val yoy = monthlyMap[prevYearMonth]?.let { prev ->
            buildDelta(prevYearMonth.toString(), currentBucket, prev)
        }

        // 环比分类归因（若上月有数据）
        val (increases, decreases) = if (monthlyMap.containsKey(prevMonth)) {
            buildCategoryDrivers(
                currentCats = monthCatExpense[anchor].orEmpty(),
                prevCats = monthCatExpense[prevMonth].orEmpty(),
                currentMerchants = monthCatMerchantExpense[anchor].orEmpty(),
                prevMerchants = monthCatMerchantExpense[prevMonth].orEmpty(),
            )
        } else {
            emptyList<TrendDriver>() to emptyList()
        }

        return TrendComparisonSnapshot(
            currency = currency,
            availableCurrencies = sortedCurrencies,
            focusMonth = anchor.toString(),
            recent6Months = buildMonthSeries(6),
            recent12Months = buildMonthSeries(12),
            yearly = yearly,
            mom = mom,
            yoy = yoy,
            topIncreaseCategories = increases,
            topDecreaseCategories = decreases,
        )
    }

    private fun buildDelta(baselineKey: String, current: MutablePeriod, baseline: MutablePeriod): PeriodDelta {
        val expDelta = current.expense.subtract(baseline.expense)
        val incDelta = current.income.subtract(baseline.income)
        return PeriodDelta(
            baselinePeriod = baselineKey,
            currentExpense = current.expense,
            baselineExpense = baseline.expense,
            expenseDelta = expDelta,
            expenseDeltaPercent = percentDelta(expDelta, baseline.expense),
            currentIncome = current.income,
            baselineIncome = baseline.income,
            incomeDelta = incDelta,
            incomeDeltaPercent = percentDelta(incDelta, baseline.income),
        )
    }

    private fun buildCategoryDrivers(
        currentCats: Map<String, BigDecimal>,
        prevCats: Map<String, BigDecimal>,
        currentMerchants: Map<String, Map<String, BigDecimal>>,
        prevMerchants: Map<String, Map<String, BigDecimal>>,
    ): Pair<List<TrendDriver>, List<TrendDriver>> {
        val allKeys = (currentCats.keys + prevCats.keys).toSet()
        val drivers = allKeys.mapNotNull { catId ->
            val cur = currentCats[catId] ?: BigDecimal.ZERO
            val prev = prevCats[catId] ?: BigDecimal.ZERO
            val delta = cur.subtract(prev)
            if (delta.signum() == 0) return@mapNotNull null
            val curM = currentMerchants[catId].orEmpty()
            val prevM = prevMerchants[catId].orEmpty()
            val allMerchants = (curM.keys + prevM.keys).toSet()
            val topMerchants = allMerchants.mapNotNull { merchant ->
                val mDelta = (curM[merchant] ?: BigDecimal.ZERO).subtract(prevM[merchant] ?: BigDecimal.ZERO)
                if (mDelta.signum() == 0) null
                else if (delta.signum() > 0 && mDelta.signum() > 0) TrendMerchantDelta(merchant, mDelta)
                else if (delta.signum() < 0 && mDelta.signum() < 0) TrendMerchantDelta(merchant, mDelta)
                else null
            }
                .sortedByDescending { it.delta.abs() }
                .take(2)
            TrendDriver(
                key = catId,
                label = catId,
                currentAmount = cur,
                previousAmount = prev,
                delta = delta,
                deltaPercent = percentDelta(delta, prev),
                topMerchants = topMerchants,
            )
        }
        val increases = drivers.filter { it.delta.signum() > 0 }.sortedByDescending { it.delta }.take(3)
        val decreases = drivers.filter { it.delta.signum() < 0 }.sortedBy { it.delta }.take(3)
        return increases to decreases
    }

    private fun percentDelta(delta: BigDecimal, baseline: BigDecimal): Int? {
        if (baseline.signum() <= 0) return null
        return delta.multiply(BigDecimal(100))
            .divide(baseline, 0, RoundingMode.HALF_UP)
            .toInt()
    }

    private class IncludedTrendRow(
        val ym: YearMonth,
        val currency: String,
        val income: BigDecimal,
        val expense: BigDecimal,
        val merchant: String,
        val categoryExpenses: List<Pair<String, BigDecimal>>,
    )

    private class MutablePeriod {
        var income: BigDecimal = BigDecimal.ZERO
        var expense: BigDecimal = BigDecimal.ZERO
        var count: Int = 0

        fun add(inc: BigDecimal, exp: BigDecimal) {
            if (inc.signum() != 0) income = income.add(inc)
            if (exp.signum() != 0) expense = expense.add(exp)
            count++
        }
    }
}
