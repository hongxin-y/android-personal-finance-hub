package com.relos.personalfinance.data

import java.math.BigDecimal
import java.time.DayOfWeek
import java.time.LocalDate
import java.time.YearMonth
import java.time.format.DateTimeParseException

/**
 * v0.8 统计页的时间段选项（纯数据 + 纯函数，便于单测）。
 *
 * 只提供「能落地」的区间：全部 / 最近 7 天 / 最近 30 天 / 本月 / 上月 / 自定义起止日期。
 * 区间一律是**闭区间** `from..to`（含首尾两天），格式 `yyyy-MM-dd`，直接下推到 SQL。
 */
enum class StatisticsRange(val label: String) {
    ALL("全部"),
    LAST_7_DAYS("最近 7 天"),
    LAST_30_DAYS("最近 30 天"),
    THIS_MONTH("本月"),
    LAST_MONTH("上月"),
    CUSTOM("自定义"),
}

/** 热力图的显示指标；金额指标始终限定在所选币种内。 */
enum class StatisticsHeatmapMetric(val label: String) {
    COUNT("笔数"),
    AMOUNT("金额"),
    NET_INCOME("净收支"),
    INCOME("收入"),
    EXPENSE("支出"),
}

/** 统计页使用的闭区间日期范围（`yyyy-MM-dd`）。 */
data class StatisticsDateRange(val from: String, val to: String) {
    /** 面向用户的简短说明；起止日期相同时只写一次。 */
    val label: String get() = if (from == to) from else "$from 至 $to"
}

/**
 * 统计页筛选条件。
 *
 * - 全部字段都有默认值，旧调用方（v0.7 及以前）无需改动即可编译；
 * - [range] 决定下推到 SQL 的起止日期；[CUSTOM] 用 [customFrom] / [customTo]；
 * - [direction] 只接受 `IN` / `OUT`（null = 全部），与 DAO 的 `e.direction` 逐字比较；
 * - [merchant] 是**商户字段**的大小写不敏感子串匹配（DAO 用 `instr(lower(...))`）；
 * - [excludeSelfTransfers] / [mode] 与顶部统计卡使用同一套语义（[TransactionSummaryCalculator]）。
 */
data class StatisticsFilters(
    val range: StatisticsRange = StatisticsRange.ALL,
    val customFrom: String = "",
    val customTo: String = "",
    val providerId: String? = null,
    val direction: String? = null,
    val merchant: String = "",
    val categoryId: String? = null,
    val excludeSelfTransfers: Boolean = true,
    val mode: SummaryMode = SummaryMode.PERSONAL,
    val heatmapMetric: StatisticsHeatmapMetric = StatisticsHeatmapMetric.COUNT,
    val heatmapCurrency: String? = null,
    /** 热力图独立时间段；null = 跟随统计页整体时间段。 */
    val heatmapRange: StatisticsRange? = null,
    val heatmapCustomFrom: String = "",
    val heatmapCustomTo: String = "",
) {
    /** 下推到 SQL 的日期范围；`null` = 全部（不做日期过滤）。 */
    fun resolvedRange(today: LocalDate = LocalDate.now()): StatisticsDateRange? =
        StatisticsRanges.resolve(this, today)

    /** 自定义区间当前是否有效（起止都能解析且 from <= to）。 */
    fun customRangeValid(): Boolean =
        StatisticsRanges.parseIso(customFrom)?.let { from ->
            StatisticsRanges.parseIso(customTo)?.let { to -> !from.isAfter(to) }
        } ?: false

    /** 热力图自定义日期是否有效。 */
    fun heatmapCustomRangeValid(): Boolean =
        StatisticsRanges.parseIso(heatmapCustomFrom)?.let { from ->
            StatisticsRanges.parseIso(heatmapCustomTo)?.let { to -> !from.isAfter(to) }
        } ?: false

    /** 热力图实际使用的日期范围；独立范围为空时沿用统计页范围。 */
    fun resolvedHeatmapRange(
        today: LocalDate = LocalDate.now(),
        fallback: StatisticsDateRange? = resolvedRange(today),
    ): StatisticsDateRange? = heatmapRange?.let {
        StatisticsRanges.resolve(
            StatisticsFilters(
                range = it,
                customFrom = heatmapCustomFrom,
                customTo = heatmapCustomTo,
            ),
            today,
        )
    } ?: fallback

    /** 有实际作用的筛选项数量（用于「清除筛选」按钮的可见性）。 */
    fun activeCount(today: LocalDate = LocalDate.now()): Int {
        var count = 0
        if (range != StatisticsRange.ALL) count++
        if (!providerId.isNullOrBlank()) count++
        if (!direction.isNullOrBlank()) count++
        if (merchant.isNotBlank()) count++
        if (!categoryId.isNullOrBlank()) count++
        return count
    }
}

/** 时间段解析（纯函数；`today` 由调用方注入，测试可固定日期）。 */
object StatisticsRanges {
    fun parseIso(text: String): LocalDate? {
        val trimmed = text.trim()
        if (trimmed.isEmpty()) return null
        return try {
            LocalDate.parse(trimmed)
        } catch (_: DateTimeParseException) {
            null
        }
    }

    fun iso(date: LocalDate): String = date.toString()

    fun resolve(filters: StatisticsFilters, today: LocalDate): StatisticsDateRange? =
        when (filters.range) {
            StatisticsRange.ALL -> null
            StatisticsRange.LAST_7_DAYS -> StatisticsDateRange(iso(today.minusDays(6)), iso(today))
            StatisticsRange.LAST_30_DAYS -> StatisticsDateRange(iso(today.minusDays(29)), iso(today))
            StatisticsRange.THIS_MONTH -> monthRange(YearMonth.from(today))
            StatisticsRange.LAST_MONTH -> monthRange(YearMonth.from(today).minusMonths(1))
            StatisticsRange.CUSTOM -> custom(filters.customFrom, filters.customTo)
        }

    /** 自定义区间：任一端无法解析或起止倒置时返回 null（不猜测、不放宽）。 */
    fun custom(from: String, to: String): StatisticsDateRange? {
        val start = parseIso(from) ?: return null
        val end = parseIso(to) ?: return null
        if (start.isAfter(end)) return null
        return StatisticsDateRange(iso(start), iso(end))
    }

    fun monthRange(month: YearMonth): StatisticsDateRange =
        StatisticsDateRange(iso(month.atDay(1)), iso(month.atEndOfMonth()))
}

/** 单一币种的统计金额（**绝不跨币种相加**）。 */
data class StatisticsAmount(
    val currency: String,
    val incomeDecimal: String = "0.00",
    val expenseDecimal: String = "0.00",
    val count: Int = 0,
) {
    val isEmpty: Boolean
        get() = count == 0 &&
            (BigDecimal(incomeDecimal).signum() == 0) &&
            (BigDecimal(expenseDecimal).signum() == 0)
}

/** 按天聚合：热力图的一格。 */
data class StatisticsDay(
    val date: String,
    val includedCount: Int,
    val amounts: List<StatisticsAmount> = emptyList(),
) {
    val hasKnownDate: Boolean get() = date != StatisticsCalculator.UNKNOWN_DATE_LABEL
}

/** 按分类或商户聚合：柱状/列表图的一行。 */
data class StatisticsGroup(
    val key: String,
    val label: String,
    val includedCount: Int,
    val amounts: List<StatisticsAmount> = emptyList(),
) {
    /** 主币种（第一行）的支出，用于排序与柱长。 */
    val primaryExpense: BigDecimal
        get() = amounts.firstOrNull()?.let { BigDecimal(it.expenseDecimal) } ?: BigDecimal.ZERO

    val primaryIncome: BigDecimal
        get() = amounts.firstOrNull()?.let { BigDecimal(it.incomeDecimal) } ?: BigDecimal.ZERO
}

/** 统计柱状图的分组维度。渠道按「来源 · 支付方式」两级合并。 */
enum class StatisticsGroupMode(val label: String) {
    CATEGORY("按分类"),
    MERCHANT("按商户"),
    CHANNEL("按渠道"),
}

/** 分组柱状图的金额口径。 */
enum class StatisticsChartMetric(val label: String) {
    INCOME("收入"),
    EXPENSE("支出"),
    NET_INCOME("净收入"),
}

/**
 * 统计页的一次计算结果（纯数据）。
 *
 * 恒等式：`sampleCount = includedCount + 各类排除数`，其中 `sampleCount` 是**与列表完全
 * 相同的 SQL 筛选**命中的原始记录数；`includedCount` 与顶部统计卡的同口径 `includedCount`
 * 一致（都来自 [TransactionSummaryCalculator]）。
 */
data class StatisticsSnapshot(
    val sampleCount: Int = 0,
    val includedCount: Int = 0,
    val excludedSelfTransferCount: Int = 0,
    /** 被排除的本人互转金额（按币种、按原始方向；解释用，不混币）。 */
    val selfTransferAmounts: List<StatisticsAmount> = emptyList(),
    val days: List<StatisticsDay> = emptyList(),
    val categories: List<StatisticsGroup> = emptyList(),
    val merchants: List<StatisticsGroup> = emptyList(),
    val channels: List<StatisticsGroup> = emptyList(),
    val currencies: List<CurrencySummary> = emptyList(),
    val summary: TransactionSummary = TransactionSummary(),
    /** 样本里能识别的最早/最晚日期（`yyyy-MM-dd`，无法识别时为空串）。 */
    val minDate: String = "",
    val maxDate: String = "",
) {
    /** 没有任何命中记录（界面显示可读的空状态）。 */
    val isEmpty: Boolean get() = sampleCount == 0

    /** 有命中记录、但全部被排除或不可信。 */
    val hasNoIncluded: Boolean get() = sampleCount > 0 && includedCount == 0
}

/**
 * 统计页的纯计算器（无数据库、无 Android 依赖）。
 *
 * 复用 [TransactionSummaryCalculator] 做**逐条**判定，因此：
 * - 个人收支 / 资金流水两种口径、本人互转排除（含 v0.8 朝朝宝自动语义）、退款抵扣
 *   都与顶部统计卡逐条一致，不会出现「卡片 100、统计页 120」；
 * - 金额全部 [BigDecimal]，**币种分别累计**：每个币种一行，绝不跨币种相加；
 * - 只统计 `includedCount` 计入的记录；被排除的本人互转单独累计条数与金额（解释用）。
 */
object StatisticsCalculator {
    /** 商户为空时的分组标签。 */
    const val UNKNOWN_MERCHANT_LABEL = "（未提供商户）"

    /** 日期无法识别时的分组标签（这类记录不进热力图，但仍在样本里）。 */
    const val UNKNOWN_DATE_LABEL = "（日期无法识别）"

    /** 与 [TransactionSummaryCalculator] 相同的取消检查间隔。 */
    const val CANCELLATION_CHECK_INTERVAL = TransactionSummaryCalculator.CANCELLATION_CHECK_INTERVAL

    private val PROVIDER_LABELS: Map<String, String> = ProviderKey.entries.associate { it.name to it.label }

    fun calculate(
        rows: List<TransactionSummaryRow>,
        refunds: List<RefundLinkRow> = emptyList(),
        excludeSelfTransfers: Boolean = true,
        mode: SummaryMode = SummaryMode.PERSONAL,
        merchantAliases: Map<String, String> = emptyMap(),
        checkCancellation: () -> Unit = {},
        /** v0.6 多分类拆分：eventId -> 已保存拆分项。金额守恒的拆分是**分类维度**的事实来源。 */
        splitsByEvent: Map<String, List<EventAmountSplitEntity>> = emptyMap(),
    ): StatisticsSnapshot {
        val dayTotals = LinkedHashMap<String, MutableTotals>()
        val categoryTotals = LinkedHashMap<String, MutableTotals>()
        val merchantTotals = LinkedHashMap<String, MutableTotals>()
        val channelTotals = LinkedHashMap<String, MutableTotals>()
        val selfTotals = LinkedHashMap<String, MutableTotals>()
        val hasAliases = merchantAliases.isNotEmpty()
        val hasSplits = splitsByEvent.isNotEmpty()

        // 单遍扫描同时产出顶部汇总与按天/分类/商户/渠道/互转分桶：
        // 复用同一份逐行资金事实与规则判定，彻底消除此前 N 次单行 calculate + 第二遍全量 calculate
        // 及 BigDecimal -> String -> BigDecimal 往返开销，结果逐字段完全等价。
        val summary = TransactionSummaryCalculator.calculateInternal(
            rows = rows,
            excludeSelfTransfers = excludeSelfTransfers,
            refunds = refunds,
            mode = mode,
            checkCancellation = checkCancellation,
            onExcludedSelfTransfer = { row, eligible ->
                if (eligible != null) {
                    val currency = row.currency.trim()
                    selfTotals.getOrPut(currency) { MutableTotals() }
                        .add(currency, eligible.direction, eligible.amount)
                }
            },
            onIncluded = { row, currency, income, expense ->
                val date = EventTimeParser.parse(row.occurredAtText)?.date?.toString().orEmpty()
                    .ifBlank { UNKNOWN_DATE_LABEL }
                dayTotals.getOrPut(date) { MutableTotals() }.add(currency, income, expense)
                // v0.6 多分类拆分：金额守恒的有效拆分是**分类维度**的唯一事实来源。
                // 每一条拆分项按原金额方向计入对应分类（各分类 count++），合计仍 == 原金额；
                // 日统计与顶部汇总卡保持整笔（不被拆分影响）。
                val validParts = if (hasSplits) {
                    splitsByEvent[row.eventId]?.let { AmountSplitRules.validParts(row.amountDecimal, it) }
                } else {
                    null
                }
                if (validParts != null && validParts.isNotEmpty()) {
                    val outbound = expense.signum() != 0
                    // 退款/冲正可能使实际净额小于原始订单金额，按原拆分比例确定性分摊净额。
                    for (part in AmountSplitRules.allocate(if (outbound) expense else income, validParts)) {
                        val partIncome = if (outbound) BigDecimal.ZERO else part.amount
                        val partExpense = if (outbound) part.amount else BigDecimal.ZERO
                        categoryTotals
                            .getOrPut(part.categoryId.trim().ifBlank { TransactionCategory.UNCATEGORIZED.name }) {
                                MutableTotals()
                            }
                            .add(currency, partIncome, partExpense)
                    }
                } else {
                    val category = row.effectiveCategory.trim()
                    categoryTotals.getOrPut(category.ifBlank { TransactionCategory.UNCATEGORIZED.name }) { MutableTotals() }
                        .add(currency, income, expense)
                }
                val rawMerchant = row.merchant.trim()
                val merchant = if (hasAliases) merchantAliases[rawMerchant.lowercase()] ?: rawMerchant else rawMerchant
                merchantTotals.getOrPut(merchant.ifBlank { UNKNOWN_MERCHANT_LABEL }) { MutableTotals() }
                    .add(currency, income, expense)
                val providerLabel = PROVIDER_LABELS[row.providerId] ?: row.providerId
                val paymentLabel = row.paymentMethod.trim().ifBlank { "未标注支付方式" }
                val channelKey = "$providerLabel · $paymentLabel"
                channelTotals.getOrPut(channelKey) { MutableTotals() }.add(currency, income, expense)
            },
        )

        val days = dayTotals.entries
            .sortedBy { it.key }
            .map { (date, totals) ->
                StatisticsDay(date = date, includedCount = totals.count, amounts = totals.toAmounts())
            }
        var minDate = ""
        var maxDate = ""
        for (day in days) {
            if (!day.hasKnownDate) continue
            if (minDate.isEmpty()) minDate = day.date
            maxDate = day.date
        }

        return StatisticsSnapshot(
            sampleCount = rows.size,
            includedCount = summary.includedCount,
            excludedSelfTransferCount = summary.excludedSelfTransferCount,
            selfTransferAmounts = selfTotals.map { (currency, totals) -> totals.toAmount(currency) },
            days = days,
            categories = sortedGroupsOf(categoryTotals),
            merchants = sortedGroupsOf(merchantTotals),
            channels = sortedGroupsOf(channelTotals),
            currencies = summary.currencies,
            summary = summary,
            minDate = minDate,
            maxDate = maxDate,
        )
    }

    private fun sortedGroupsOf(map: Map<String, MutableTotals>): List<StatisticsGroup> {
        if (map.isEmpty()) return emptyList()
        val entries = ArrayList<SortableGroup>(map.size)
        for ((key, totals) in map) {
            val amounts = totals.toAmounts()
            val primaryCurrency = amounts.firstOrNull()?.currency
            val primaryExpense = if (primaryCurrency != null) totals.expenseOf(primaryCurrency) else BigDecimal.ZERO
            val primaryIncome = if (primaryCurrency != null) totals.incomeOf(primaryCurrency) else BigDecimal.ZERO
            entries.add(
                SortableGroup(
                    group = StatisticsGroup(
                        key = key,
                        label = key,
                        includedCount = totals.count,
                        amounts = amounts,
                    ),
                    primaryExpense = primaryExpense,
                    primaryIncome = primaryIncome,
                ),
            )
        }
        entries.sortWith(SORTABLE_GROUP_ORDER)
        return entries.map { it.group }
    }

    private class SortableGroup(
        val group: StatisticsGroup,
        val primaryExpense: BigDecimal,
        val primaryIncome: BigDecimal,
    )

    /** 排序：先按支出（第一币种）降序，再按收入降序，再按笔数降序，最后按名称。 */
    private val SORTABLE_GROUP_ORDER = Comparator<SortableGroup> { left, right ->
        val byExpense = right.primaryExpense.compareTo(left.primaryExpense)
        if (byExpense != 0) return@Comparator byExpense
        val byIncome = right.primaryIncome.compareTo(left.primaryIncome)
        if (byIncome != 0) return@Comparator byIncome
        val byCount = right.group.includedCount.compareTo(left.group.includedCount)
        if (byCount != 0) return@Comparator byCount
        left.group.key.compareTo(right.group.key)
    }

    /** 柱状图长度比例（0f..1f）：金额 <= 0 或上限 <= 0 时为 0f。 */
    fun barFraction(amount: BigDecimal, max: BigDecimal): Float {
        if (max.signum() <= 0 || amount.signum() <= 0) return 0f
        val ratio = amount.divide(max, java.math.MathContext.DECIMAL64).toFloat()
        return ratio.coerceIn(0f, 1f)
    }

    private class MutableTotals {
        var count: Int = 0
        private val income = LinkedHashMap<String, BigDecimal>()
        private val expense = LinkedHashMap<String, BigDecimal>()

        fun add(currency: String, direction: FlowDirection, amount: BigDecimal) {
            when (direction) {
                FlowDirection.IN -> income[currency] = (income[currency] ?: BigDecimal.ZERO).add(amount)
                FlowDirection.OUT -> expense[currency] = (expense[currency] ?: BigDecimal.ZERO).add(amount)
            }
            count++
        }

        fun add(currency: String, incomeAmount: BigDecimal, expenseAmount: BigDecimal) {
            if (incomeAmount.signum() != 0) income[currency] = (income[currency] ?: BigDecimal.ZERO).add(incomeAmount)
            if (expenseAmount.signum() != 0) expense[currency] = (expense[currency] ?: BigDecimal.ZERO).add(expenseAmount)
            count++
        }

        fun incomeOf(currency: String): BigDecimal = income[currency] ?: BigDecimal.ZERO

        fun expenseOf(currency: String): BigDecimal = expense[currency] ?: BigDecimal.ZERO

        fun toAmounts(): List<StatisticsAmount> {
            val currencies = (income.keys + expense.keys).toSortedSet()
            return currencies.map { toAmount(it) }
        }

        fun toAmount(currency: String): StatisticsAmount = StatisticsAmount(
            currency = currency,
            incomeDecimal = TransactionSummaryCalculator.formatDecimal(income[currency] ?: BigDecimal.ZERO),
            expenseDecimal = TransactionSummaryCalculator.formatDecimal(expense[currency] ?: BigDecimal.ZERO),
            count = count,
        )
    }
}

/** 热力图一格。 */
data class HeatmapCell(
    val date: String,
    val count: Int,
    /** 0 = 无记录；1..4 为颜色分级（GitHub 风格）。 */
    val level: Int,
    val valueDecimal: String = "0.00",
    val currency: String? = null,
    val incomeDecimal: String = "0.00",
    val expenseDecimal: String = "0.00",
)

/** 热力图一列（一周，周一到周日；窗口外的日期为 null）。 */
data class HeatmapWeek(val index: Int, val cells: List<HeatmapCell?>)

/** 热力图的月份标签：`weekIndex` 是标签所在的列。 */
data class HeatmapMonthLabel(val weekIndex: Int, val label: String)

/** 热力图模型（纯数据，Compose 只负责画）。 */
data class StatisticsHeatmap(
    val weeks: List<HeatmapWeek> = emptyList(),
    val monthLabels: List<HeatmapMonthLabel> = emptyList(),
    val maxCount: Int = 0,
    val totalCount: Int = 0,
    val firstDate: String = "",
    val lastDate: String = "",
    /** 窗口被截断（历史超过 [StatisticsHeatmapBuilder.MAX_WEEKS] 周）时为 true。 */
    val truncated: Boolean = false,
    val metric: StatisticsHeatmapMetric = StatisticsHeatmapMetric.COUNT,
    val currency: String? = null,
    val maxValueDecimal: String = "0.00",
) {
    val isEmpty: Boolean get() = weeks.isEmpty()
}

/**
 * GitHub 风格热力图的布局计算（纯函数）。
 *
 * - 颜色分级按**当日计入笔数**（多币种时金额不可相加，笔数是唯一可跨币种比较的量）；
 * - 周一开始，每周一列，最多 [MAX_WEEKS] 列（超出时保留最近的部分并标记 `truncated`）；
 * - 月份标签落在「该周包含某月 1 号」的列上，因此标签不会挤在一起。
 */
object StatisticsHeatmapBuilder {
    /** 4 级颜色 + 0 级（无记录）。 */
    const val LEVELS = 4

    /** 最多显示 53 周（约一年），更早的历史请在统计页选更窄的时间段。 */
    const val MAX_WEEKS = 53

    /** 当日笔数 -> 颜色级别：0 笔 = 0 级，最多的一档 = 4 级。 */
    fun levelOf(count: Int, maxCount: Int): Int {
        if (count <= 0) return 0
        if (maxCount <= 1) return 1
        val scaled = 1 + ((count - 1) * (LEVELS - 1)) / (maxCount - 1)
        return scaled.coerceIn(1, LEVELS)
    }

    fun build(
        days: List<StatisticsDay>,
        range: StatisticsDateRange? = null,
        today: LocalDate = LocalDate.now(),
        metric: StatisticsHeatmapMetric = StatisticsHeatmapMetric.COUNT,
        currency: String? = null,
    ): StatisticsHeatmap {
        // 单遍建索引：避免在最多 371 格的循环里反复线性扫描 days。
        val daysByDate = HashMap<String, StatisticsDay>(days.size * 2)
        val amountValues = HashMap<String, BigDecimal>(days.size * 2)
        var minKnown: String? = null
        var maxKnown: String? = null
        var maxCount = 0
        var totalCount = 0
        var maxMetric = BigDecimal.ZERO
        for (day in days) {
            if (!day.hasKnownDate) continue
            daysByDate[day.date] = day
            if (minKnown == null || day.date < minKnown) minKnown = day.date
            if (maxKnown == null || day.date > maxKnown) maxKnown = day.date
        }
        // 按去重后的日期表统计 maxCount / totalCount / amountValues（与旧 associate 保持重复键最后覆盖一致）。
        for ((date, day) in daysByDate) {
            if (day.includedCount > maxCount) maxCount = day.includedCount
            totalCount += day.includedCount
            val value = metricValue(day, metric, currency)
            amountValues[date] = value
            val absValue = value.abs()
            if (absValue > maxMetric) maxMetric = absValue
        }
        val window = when {
            range != null -> StatisticsRanges.parseIso(range.from) to StatisticsRanges.parseIso(range.to)
            minKnown != null && maxKnown != null -> StatisticsRanges.parseIso(minKnown) to StatisticsRanges.parseIso(maxKnown)
            else -> today.minusDays(29) to today
        }
        var start = window.first ?: return StatisticsHeatmap()
        var end = window.second ?: return StatisticsHeatmap()
        if (start.isAfter(end)) return StatisticsHeatmap()
        var truncated = false
        val totalDays = java.time.temporal.ChronoUnit.DAYS.between(start, end) + 1
        if (totalDays > MAX_WEEKS * 7) {
            start = end.minusDays(MAX_WEEKS * 7L - 1)
            truncated = true
        }
        val alignedStart = start.with(java.time.temporal.TemporalAdjusters.previousOrSame(DayOfWeek.MONDAY))
        val weeks = ArrayList<HeatmapWeek>()
        val labels = ArrayList<HeatmapMonthLabel>()
        var cursor = alignedStart
        var weekIndex = 0
        var lastLabelMonth: YearMonth? = null
        while (!cursor.isAfter(end)) {
            val cells = ArrayList<HeatmapCell?>(7)
            var labelMonth: YearMonth? = null
            for (offset in 0..6) {
                val date = cursor.plusDays(offset.toLong())
                if (date.isBefore(start) || date.isAfter(end)) {
                    cells += null
                    continue
                }
                val iso = date.toString()
                val day = daysByDate[iso]
                if (day == null) {
                    cells += HeatmapCell(
                        date = iso,
                        count = 0,
                        level = 0,
                        valueDecimal = "0.00",
                        currency = currency,
                        incomeDecimal = "0.00",
                        expenseDecimal = "0.00",
                    )
                } else {
                    val count = day.includedCount
                    val value = amountValues[iso] ?: BigDecimal.ZERO
                    val selectedAmount = day.amounts.firstOrNull { currency == null || it.currency == currency }
                    val level = if (metric == StatisticsHeatmapMetric.COUNT) levelOf(count, maxCount)
                    else levelOfAmount(value.abs(), maxMetric)
                    cells += HeatmapCell(
                        date = iso,
                        count = count,
                        level = level,
                        valueDecimal = TransactionSummaryCalculator.formatDecimal(value),
                        currency = currency,
                        incomeDecimal = selectedAmount?.incomeDecimal ?: "0.00",
                        expenseDecimal = selectedAmount?.expenseDecimal ?: "0.00",
                    )
                }
                if (date.dayOfMonth == 1) labelMonth = YearMonth.from(date)
            }
            // 第一列也补一个月份标签，否则开头可能没有月份说明。
            if (weekIndex == 0) labelMonth = labelMonth ?: YearMonth.from(cursor)
            val month = labelMonth
            if (month != null && month != lastLabelMonth) {
                labels += HeatmapMonthLabel(weekIndex, "${month.monthValue}月")
                lastLabelMonth = month
            }
            weeks += HeatmapWeek(weekIndex, cells)
            weekIndex++
            cursor = cursor.plusWeeks(1)
        }
        return StatisticsHeatmap(
            weeks = weeks,
            monthLabels = labels,
            maxCount = maxCount,
            totalCount = totalCount,
            firstDate = start.toString(),
            lastDate = end.toString(),
            truncated = truncated,
            metric = metric,
            currency = currency,
            maxValueDecimal = TransactionSummaryCalculator.formatDecimal(maxMetric),
        )
    }

    private fun metricValue(day: StatisticsDay, metric: StatisticsHeatmapMetric, currency: String?): BigDecimal {
        if (metric == StatisticsHeatmapMetric.COUNT) return BigDecimal(day.includedCount)
        val amount = day.amounts.firstOrNull { currency == null || it.currency == currency } ?: return BigDecimal.ZERO
        val income = BigDecimal(amount.incomeDecimal)
        val expense = BigDecimal(amount.expenseDecimal)
        return when (metric) {
            StatisticsHeatmapMetric.AMOUNT -> income.add(expense)
            StatisticsHeatmapMetric.NET_INCOME -> income.subtract(expense)
            StatisticsHeatmapMetric.INCOME -> income
            StatisticsHeatmapMetric.EXPENSE -> expense
            StatisticsHeatmapMetric.COUNT -> BigDecimal.ZERO
        }
    }

    private fun levelOfAmount(value: BigDecimal, max: BigDecimal): Int {
        if (value.signum() <= 0) return 0
        if (max.signum() <= 0) return 1
        val ratio = value.divide(max, java.math.MathContext.DECIMAL64).toDouble().coerceIn(0.0, 1.0)
        return (1 + (ratio * (LEVELS - 1)).toInt()).coerceIn(1, LEVELS)
    }
}
