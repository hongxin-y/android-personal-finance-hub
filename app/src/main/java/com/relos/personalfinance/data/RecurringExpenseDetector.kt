package com.relos.personalfinance.data

import java.math.BigDecimal
import java.math.RoundingMode
import java.time.LocalDate
import java.time.temporal.ChronoUnit

enum class RecurringCadence(val label: String, val monthlyDivisor: BigDecimal) {
    MONTHLY("按月", BigDecimal.ONE),
    YEARLY("按年", BigDecimal(12)),
}

/** 单条识别出的固定支出 / 订阅项。 */
data class RecurringExpenseItem(
    val merchant: String,
    val categoryId: String,
    val currency: String,
    val cadence: RecurringCadence,
    val typicalAmount: BigDecimal,
    val latestAmount: BigDecimal,
    val occurrenceCount: Int,
    val lastChargedDate: LocalDate,
    val nextEstimatedDate: LocalDate,
    /** 最新一期相对历史中位数的变动金额（超过 ±5% 才标记，否则 null）。 */
    val priceChangeDelta: BigDecimal? = null,
    val priceChangePercent: Int? = null,
    /** 同周期内（3 天内同商户同金额 ≥2 笔）疑似重复扣费提醒。 */
    val duplicateChargeDate: LocalDate? = null,
) {
    val monthlyEquivalent: BigDecimal
        get() = typicalAmount.divide(cadence.monthlyDivisor, 2, RoundingMode.HALF_UP)
}

data class CurrencyRecurringTotal(
    val currency: String,
    val monthlyTotal: BigDecimal,
    val itemCount: Int,
)

data class RecurringExpensesSnapshot(
    val items: List<RecurringExpenseItem> = emptyList(),
    val monthlyTotals: List<CurrencyRecurringTotal> = emptyList(),
) {
    val isEmpty: Boolean get() = items.isEmpty()
    val priceAlertCount: Int get() = items.count { it.priceChangeDelta != null && it.priceChangeDelta.signum() > 0 }
    val duplicateAlertCount: Int get() = items.count { it.duplicateChargeDate != null }
}

/**
 * 固定支出 / 订阅自动识别器（纯函数、无数据库依赖）。
 *
 * 判定保守、可解释：
 * - 只看个人消费口径下真实计入的支出（自动跳过本人互转、本金划转、已全额退款和无效记录）；
 * - 按规范商户名（含用户商户合并别名）与币种分组；
 * - 忽略商户为空或单笔小于 1 元的零碎扣款；
 * - 相邻扣款间隔中位数落在 25~35 天 → 按月订阅（至少 2 次，且近 65 天内仍有扣款或出现 ≥3 次）；
 * - 相邻扣款间隔中位数落在 350~380 天 → 按年订阅（至少 2 次）；
 * - 金额稳定性：主体金额在历史中位数 ±15% 以内（或允许最新一期涨价/降价后单列提示）；
 * - 3 天内同商户同金额 ≥2 笔 → 标出「疑似重复扣费」。
 */
object RecurringExpenseDetector {
    private val MIN_AMOUNT = BigDecimal("1.00")
    private val STABLE_TOLERANCE = BigDecimal("0.15")
    private val PRICE_CHANGE_THRESHOLD = BigDecimal("0.05")
    private val MAX_PRICE_CHANGE_RATIO = BigDecimal("2.50")

    fun detect(
        rows: List<TransactionSummaryRow>,
        refunds: List<RefundLinkRow> = emptyList(),
        merchantAliases: Map<String, String> = emptyMap(),
        today: LocalDate = LocalDate.now(),
        checkCancellation: () -> Unit = {},
    ): RecurringExpensesSnapshot {
        if (rows.isEmpty()) return RecurringExpensesSnapshot()

        val hasAliases = merchantAliases.isNotEmpty()
        val byKey = LinkedHashMap<Pair<String, String>, ArrayList<ExpenseCharge>>()

        TransactionSummaryCalculator.calculateInternal(
            rows = rows,
            excludeSelfTransfers = true,
            refunds = refunds,
            mode = SummaryMode.PERSONAL,
            checkCancellation = checkCancellation,
            onIncluded = { row, currency, _, expense ->
                if (expense < MIN_AMOUNT) return@calculateInternal
                val rawMerchant = row.merchant.trim()
                if (rawMerchant.isEmpty()) return@calculateInternal
                val merchant = if (hasAliases) merchantAliases[rawMerchant.lowercase()] ?: rawMerchant else rawMerchant
                if (merchant.isEmpty()) return@calculateInternal
                val date = EventTimeParser.parse(row.occurredAtText)?.date ?: return@calculateInternal
                val category = row.effectiveCategory.trim().ifBlank { TransactionCategory.UNCATEGORIZED.name }
                byKey.getOrPut(merchant to currency) { ArrayList() }
                    .add(ExpenseCharge(date = date, amount = expense, categoryId = category))
            },
        )

        val detected = ArrayList<RecurringExpenseItem>()
        for ((key, rawCharges) in byKey) {
            if (rawCharges.size < 2) continue
            val (merchant, currency) = key
            rawCharges.sortBy { it.date }

            // 先检测同商户同金额 3 天内的疑似重复扣费，并去重成周期点用于周期判定。
            var duplicateDate: LocalDate? = null
            val cycleCharges = ArrayList<ExpenseCharge>(rawCharges.size)
            for (charge in rawCharges) {
                val prev = cycleCharges.lastOrNull()
                if (prev != null &&
                    ChronoUnit.DAYS.between(prev.date, charge.date) <= 3L &&
                    prev.amount.compareTo(charge.amount) == 0
                ) {
                    duplicateDate = charge.date
                    continue
                }
                cycleCharges.add(charge)
            }
            if (cycleCharges.size < 2) continue

            val intervals = ArrayList<Long>(cycleCharges.size - 1)
            for (i in 1 until cycleCharges.size) {
                val days = ChronoUnit.DAYS.between(cycleCharges[i - 1].date, cycleCharges[i].date)
                if (days > 0) intervals.add(days)
            }
            if (intervals.isEmpty()) continue
            val sortedIntervals = intervals.sorted()
            val medianInterval = sortedIntervals[sortedIntervals.size / 2]

            val cadence = when (medianInterval) {
                in 25L..35L -> RecurringCadence.MONTHLY
                in 350L..380L -> RecurringCadence.YEARLY
                else -> continue
            }

            // 校验大部分间隔符合该周期（至少一半间隔落在窗口内），避免偶发消费被误判为订阅。
            val matchingIntervals = intervals.count { days ->
                when (cadence) {
                    RecurringCadence.MONTHLY -> days in 24L..38L
                    RecurringCadence.YEARLY -> days in 345L..385L
                }
            }
            if (matchingIntervals * 2 < intervals.size) continue

            val latest = cycleCharges.last()
            val historyForBaseline = if (cycleCharges.size >= 3) cycleCharges.dropLast(1) else cycleCharges
            val baselineMedian = medianAmount(historyForBaseline.map { it.amount })
            if (baselineMedian.signum() <= 0) continue

            // 历史基线内部需要足够稳定：至少 2/3 的历史期在 ±15% 以内。
            val stableHistory = historyForBaseline.count { withinRatio(it.amount, baselineMedian, STABLE_TOLERANCE) }
            if (stableHistory * 3 < historyForBaseline.size * 2) continue

            // 最新一期如果偏离超过 2.5 倍，大概率不是同一档订阅而是临时大额消费，跳过。
            val latestRatioDiff = latest.amount.subtract(baselineMedian).abs()
                .divide(baselineMedian, 4, RoundingMode.HALF_UP)
            if (latestRatioDiff > MAX_PRICE_CHANGE_RATIO) continue

            // 过久未扣款的陈旧记录不再展示为「活跃固定支出」（按月超过 100 天 / 按年超过 430 天）。
            val daysSinceLast = ChronoUnit.DAYS.between(latest.date, today)
            val staleLimit = if (cadence == RecurringCadence.MONTHLY) 100L else 430L
            if (daysSinceLast > staleLimit) continue

            val typical = medianAmount(cycleCharges.map { it.amount })
            val priceDelta = if (cycleCharges.size >= 2 && !withinRatio(latest.amount, baselineMedian, PRICE_CHANGE_THRESHOLD)) {
                latest.amount.subtract(baselineMedian)
            } else {
                null
            }
            val pricePercent = priceDelta?.let { delta ->
                delta.multiply(BigDecimal(100)).divide(baselineMedian, 0, RoundingMode.HALF_UP).toInt()
            }

            var nextDate = when (cadence) {
                RecurringCadence.MONTHLY -> latest.date.plusMonths(1)
                RecurringCadence.YEARLY -> latest.date.plusYears(1)
            }
            while (nextDate.isBefore(today)) {
                nextDate = when (cadence) {
                    RecurringCadence.MONTHLY -> nextDate.plusMonths(1)
                    RecurringCadence.YEARLY -> nextDate.plusYears(1)
                }
            }

            detected.add(
                RecurringExpenseItem(
                    merchant = merchant,
                    categoryId = latest.categoryId,
                    currency = currency,
                    cadence = cadence,
                    typicalAmount = typical,
                    latestAmount = latest.amount,
                    occurrenceCount = cycleCharges.size,
                    lastChargedDate = latest.date,
                    nextEstimatedDate = nextDate,
                    priceChangeDelta = priceDelta,
                    priceChangePercent = pricePercent,
                    duplicateChargeDate = duplicateDate,
                ),
            )
        }

        detected.sortWith(
            compareByDescending<RecurringExpenseItem> { it.duplicateChargeDate != null }
                .thenByDescending { it.priceChangeDelta != null && it.priceChangeDelta.signum() > 0 }
                .thenByDescending { it.monthlyEquivalent }
                .thenBy { it.merchant },
        )

        val totalsByCurrency = LinkedHashMap<String, Pair<BigDecimal, Int>>()
        for (item in detected) {
            val prev = totalsByCurrency[item.currency] ?: (BigDecimal.ZERO to 0)
            totalsByCurrency[item.currency] = prev.first.add(item.monthlyEquivalent) to (prev.second + 1)
        }
        val totals = totalsByCurrency.entries
            .sortedByDescending { it.value.first }
            .map { (currency, pair) ->
                CurrencyRecurringTotal(currency = currency, monthlyTotal = pair.first, itemCount = pair.second)
            }

        return RecurringExpensesSnapshot(items = detected, monthlyTotals = totals)
    }

    private fun medianAmount(values: List<BigDecimal>): BigDecimal {
        val sorted = values.sorted()
        return sorted[sorted.size / 2]
    }

    private fun withinRatio(value: BigDecimal, baseline: BigDecimal, tolerance: BigDecimal): Boolean {
        if (baseline.signum() <= 0) return false
        val diff = value.subtract(baseline).abs()
        return diff <= baseline.multiply(tolerance)
    }

    private class ExpenseCharge(
        val date: LocalDate,
        val amount: BigDecimal,
        val categoryId: String,
    )
}
