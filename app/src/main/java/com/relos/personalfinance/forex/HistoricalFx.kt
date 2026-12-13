package com.relos.personalfinance.forex

import java.io.File
import java.io.IOException
import java.math.BigDecimal
import java.math.MathContext
import java.math.RoundingMode
import java.time.LocalDate
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext

data class FxContribution(
    val eventId: String,
    val date: String,
    val currency: String,
    val incomeDecimal: String,
    val expenseDecimal: String,
)

data class FxRateUse(
    val currency: String,
    val requestedDate: String,
    val rateDate: String,
    val rateToTargetDecimal: String,
    val source: String,
    val fromCache: Boolean,
    val recordCount: Int,
)

data class FxMissing(
    val currency: String,
    val date: String,
    val recordCount: Int,
    val reason: String,
)

/** 统计分组在统一币种后的金额（收入/支出仍分开，绝不把它们混成净额）。 */
data class FxGroupAmount(
    val currency: String,
    val incomeDecimal: String = "0.00",
    val expenseDecimal: String = "0.00",
)

data class FxConversionResult(
    val targetCurrency: String,
    val incomeDecimal: String,
    val expenseDecimal: String,
    val convertedCount: Int,
    val missingCount: Int,
    val rates: List<FxRateUse>,
    val missing: List<FxMissing>,
    val warnings: List<String> = emptyList(),
    /** 每条交易折算后的绝对金额，供明细排序与原币金额旁的等值提示使用。 */
    val convertedAmountByEvent: Map<String, String> = emptyMap(),
    /** 每条交易折算后的收入金额，供统计分组重新聚合。 */
    val convertedIncomeByEvent: Map<String, String> = emptyMap(),
    /** 每条交易折算后的支出金额，供统计分组重新聚合。 */
    val convertedExpenseByEvent: Map<String, String> = emptyMap(),
    /** 统计页按分类/商户/渠道折算后的金额，key 由统计页使用原分组 key。 */
    val convertedCategoryAmounts: Map<String, FxGroupAmount> = emptyMap(),
    val convertedMerchantAmounts: Map<String, FxGroupAmount> = emptyMap(),
    val convertedChannelAmounts: Map<String, FxGroupAmount> = emptyMap(),
    // Excluded and zero-value rows can also have no equivalent. Only flag genuine failures.
    val missingEventIds: Set<String> = emptySet(),
)

fun interface FxTransport {
    suspend fun get(url: String): String
}

const val FX_SOURCE_ECB = "ECB via Frankfurter"
const val FX_SOURCE_BLENDED = "Frankfurter blended daily"

private const val FX_ENDPOINT = "https://api.frankfurter.dev/v2/rates.csv"
private const val PROVIDER_ECB = "ecb"
private const val PROVIDER_BLENDED = "blended"
private val FX_MATH = MathContext.DECIMAL128

/** FxRateUse 里展示用汇率的位数；金额计算仍用 DECIMAL128 全精度。 */
private const val FX_RATE_DISPLAY_SCALE = 10

/**
 * 按"交易日当天可用的日参考价"把各币种金额折算到目标币种。
 *
 * 只发送币种与日期范围；金额、eventId、商户、账号不会进入 URL。任一币种缺失只影响该笔，
 * 已折算部分照常汇总，缺失笔数单独计数。
 *
 * cacheDirectory 应为 app 私有目录（如 Context.cacheDir），缓存文件只含公开日参考价。
 */
class HistoricalFxRepository(
    private val cacheDirectory: File,
    private val transport: FxTransport = OkHttpFxTransport(),
    private val today: () -> LocalDate = { LocalDate.now() },
) {
    private val cache = FxRateCache(cacheDirectory)

    suspend fun convert(
        contributions: List<FxContribution>,
        targetCurrency: String = "CNY",
        forceRefresh: Boolean = false,
        onProgress: (String) -> Unit = {},
    ): FxConversionResult {
        val currentDay = today()
        val target = targetCurrency.trim().uppercase()
        val warnings = LinkedHashSet<String>()
        val items = contributions.map { toItem(it, currentDay) }
        if (!isCurrencyCode(target)) {
            warnings.add("无效目标币种：$targetCurrency，未做任何折算")
            return invalidTargetResult(targetCurrency, items, warnings)
        }
        val pending = items.filter {
            it.problem == null && it.currency != target && (it.income.signum() != 0 || it.expense.signum() != 0)
        }
        val groups = LinkedHashMap<GroupKey, MutableList<Item>>()
        pending.forEach { item -> groups.getOrPut(GroupKey(item.currency, item.date.year)) { mutableListOf() }.add(item) }

        onProgress("准备折算 ${contributions.size} 笔交易")
        val seriesByGroup = LinkedHashMap<GroupKey, SeriesOutcome>()
        for ((key, groupItems) in groups) {
            currentCoroutineContext().ensureActive()
            val dates = groupItems.map { it.date }.distinct().sorted()
            seriesByGroup[key] = loadSeries(
                target = target,
                currency = key.currency,
                year = key.year,
                neededDates = dates,
                currentDay = currentDay,
                forceRefresh = forceRefresh,
                onProgress = onProgress,
                warnings = warnings,
            )
        }
        onProgress("汇总 ${contributions.size} 笔交易")
        return withContext(Dispatchers.Default) {
            aggregate(items, target, seriesByGroup, warnings.toList())
        }
    }

    private fun toItem(contribution: FxContribution, currentDay: LocalDate): Item {
        val currency = contribution.currency.trim().uppercase()
        val date = FxCsv.parseIsoDate(contribution.date.trim())
        val income = parseAmount(contribution.incomeDecimal)
        val expense = parseAmount(contribution.expenseDecimal)
        val problem = when {
            !isCurrencyCode(currency) -> "无效币种代码：${contribution.currency}"
            date == null -> "无效日期：${contribution.date}"
            date.isAfter(currentDay) -> "未来日期 $date 无历史参考价"
            income == null -> "无效收入金额：${contribution.incomeDecimal}"
            expense == null -> "无效支出金额：${contribution.expenseDecimal}"
            else -> null
        }
        return Item(
            eventId = contribution.eventId,
            rawCurrency = currency.ifBlank { contribution.currency.trim() },
            rawDate = contribution.date.trim(),
            date = date ?: currentDay,
            currency = currency,
            income = income ?: BigDecimal.ZERO,
            expense = expense ?: BigDecimal.ZERO,
            problem = problem,
        )
    }

    private fun parseAmount(text: String): BigDecimal? {
        val amount = try {
            BigDecimal(text.trim())
        } catch (e: NumberFormatException) {
            return null
        }
        return if (amount.signum() < 0) null else amount
    }

    private suspend fun loadSeries(
        target: String,
        currency: String,
        year: Int,
        neededDates: List<LocalDate>,
        currentDay: LocalDate,
        forceRefresh: Boolean,
        onProgress: (String) -> Unit,
        warnings: MutableSet<String>,
    ): SeriesOutcome {
        val from = LocalDate.of(year, 1, 1).minusDays(FX_MAX_GAP_DAYS)
        val to = minOf(LocalDate.of(year, 12, 31), currentDay)
        val ecb = attempt(
            provider = PROVIDER_ECB,
            source = FX_SOURCE_ECB,
            ecbOnly = true,
            target = target,
            currency = currency,
            year = year,
            from = from,
            to = to,
            neededDates = neededDates,
            currentDay = currentDay,
            forceRefresh = forceRefresh,
            onProgress = onProgress,
            warnings = warnings,
        )
        when (ecb) {
            is Attempt.Ok -> return SeriesOutcome.Ok(ecb.series)
            is Attempt.Error -> return SeriesOutcome.Fail(ecb.reason)
            is Attempt.Unsupported -> Unit
        }
        val blended = attempt(
            provider = PROVIDER_BLENDED,
            source = FX_SOURCE_BLENDED,
            ecbOnly = false,
            target = target,
            currency = currency,
            year = year,
            from = from,
            to = to,
            neededDates = neededDates,
            currentDay = currentDay,
            forceRefresh = forceRefresh,
            onProgress = onProgress,
            warnings = warnings,
        )
        return when (blended) {
            is Attempt.Ok -> {
                warnings.add("$currency→$target $year：ECB 无该币种日参考价（${ecb.detail}），改用混合日参考")
                SeriesOutcome.Ok(blended.series)
            }
            is Attempt.Error -> SeriesOutcome.Fail(blended.reason)
            is Attempt.Unsupported -> SeriesOutcome.Fail("数据源不支持 $currency 的日参考价（${blended.detail}）")
        }
    }

    private suspend fun attempt(
        provider: String,
        source: String,
        ecbOnly: Boolean,
        target: String,
        currency: String,
        year: Int,
        from: LocalDate,
        to: LocalDate,
        neededDates: List<LocalDate>,
        currentDay: LocalDate,
        forceRefresh: Boolean,
        onProgress: (String) -> Unit,
        warnings: MutableSet<String>,
    ): Attempt {
        val cached = withContext(Dispatchers.IO) { cache.read(target, currency, year, provider, source) }
        if (!forceRefresh && cached != null) {
            if (cached.unsupported) {
                return Attempt.Unsupported("已记录的源不支持结果")
            }
            if (cached.covers(neededDates)) {
                noteCacheUse(warnings, cached, currency, target, year)
                return Attempt.Ok(cached)
            }
        }
        onProgress("获取 $currency→$target $year 日参考汇率（$source）")
        val url = buildUrl(target, currency, from, to, ecbOnly)
        val rows = try {
            withContext(Dispatchers.IO) { FxCsv.parse(transport.get(url), target, currency, from, to) }
        } catch (e: CancellationException) {
            throw e
        } catch (e: FxHttpException) {
            if (ecbOnly && (e.statusCode == 404 || e.statusCode == 422)) {
                writeUnsupportedCache(target, currency, year, provider, source, currentDay, warnings)
                return Attempt.Unsupported("HTTP ${e.statusCode}")
            }
            return fallbackToCache(cached, currency, target, year, "HTTP ${e.statusCode}", warnings)
        } catch (e: Exception) {
            return fallbackToCache(cached, currency, target, year, describeFailure(e), warnings)
        }
        if (rows.isEmpty()) {
            if (ecbOnly) {
                writeUnsupportedCache(target, currency, year, provider, source, currentDay, warnings)
                return Attempt.Unsupported("有效空数据")
            }
            return fallbackToCache(cached, currency, target, year, "数据源无可用数据", warnings)
        }
        val fresh = FxSeries(provider, source, rows, unsupported = false, fromCache = false, fetchedOn = currentDay)
        withContext(Dispatchers.IO) {
            try {
                cache.write(target, currency, year, provider, source, currentDay, from, to, rows)
            } catch (e: IOException) {
                warnings.add("$currency→$target $year：缓存写入失败（${e.message}）")
            }
        }
        return Attempt.Ok(fresh)
    }

    private fun fallbackToCache(
        cached: FxSeries?,
        currency: String,
        target: String,
        year: Int,
        reason: String,
        warnings: MutableSet<String>,
    ): Attempt {
        if (cached == null) return Attempt.Error(reason)
        if (cached.unsupported) return Attempt.Unsupported("已记录的源不支持结果")
        warnings.add("$currency→$target $year：$reason，改用本地缓存（获取于 ${cached.fetchedOn}）")
        return Attempt.Ok(cached)
    }

    private fun writeUnsupportedCache(
        target: String,
        currency: String,
        year: Int,
        provider: String,
        source: String,
        currentDay: LocalDate,
        warnings: MutableSet<String>,
    ) {
        try {
            cache.writeUnsupported(target, currency, year, provider, source, currentDay)
        } catch (e: IOException) {
            warnings.add("$currency→$target $year：缓存写入失败（${e.message}）")
        }
    }

    private fun noteCacheUse(warnings: MutableSet<String>, series: FxSeries, currency: String, target: String, year: Int) {
        warnings.add("$currency→$target $year：使用本地缓存（获取于 ${series.fetchedOn}），未联网刷新")
    }

    private fun describeFailure(e: Exception): String = when (e) {
        is FxResponseException -> "数据无效（${e.message}）"
        is IOException -> "网络错误（${e.message ?: e.javaClass.simpleName}）"
        else -> "获取失败（${e.message ?: e.javaClass.simpleName}）"
    }

    private fun buildUrl(base: String, quote: String, from: LocalDate, to: LocalDate, ecbOnly: Boolean): String {
        val params = mutableListOf("from=$from", "to=$to", "base=$base", "quotes=$quote")
        if (ecbOnly) params.add("providers=$PROVIDER_ECB")
        return "$FX_ENDPOINT?" + params.joinToString("&")
    }

    private suspend fun aggregate(
        items: List<Item>,
        target: String,
        seriesByGroup: Map<GroupKey, SeriesOutcome>,
        warnings: List<String>,
    ): FxConversionResult {
        var incomeTotal = BigDecimal.ZERO
        var expenseTotal = BigDecimal.ZERO
        var convertedCount = 0
        var missingCount = 0
        val missingIds = mutableSetOf<String>()
        val rateUses = LinkedHashMap<RateKey, FxRateUse>()
        val missing = LinkedHashMap<MissingKey, Int>()
        val convertedByEvent = LinkedHashMap<String, String>()
        val convertedIncomeByEvent = LinkedHashMap<String, String>()
        val convertedExpenseByEvent = LinkedHashMap<String, String>()
        for ((index, item) in items.withIndex()) {
            if (index % 256 == 0) currentCoroutineContext().ensureActive()
            val problem = item.problem
            if (problem != null) {
                missingCount++
                missingIds.add(item.eventId)
                missing.merge(MissingKey(item.rawCurrency, item.rawDate, problem), 1, Int::plus)
                continue
            }
            if (item.currency == target) {
                incomeTotal = incomeTotal.add(item.income)
                expenseTotal = expenseTotal.add(item.expense)
                val amount = item.income.add(item.expense)
                if (amount.signum() != 0) convertedByEvent[item.eventId] = money(amount)
                if (item.income.signum() != 0) convertedIncomeByEvent[item.eventId] = money(item.income)
                if (item.expense.signum() != 0) convertedExpenseByEvent[item.eventId] = money(item.expense)
                convertedCount++
                continue
            }
            if (item.income.signum() == 0 && item.expense.signum() == 0) {
                convertedCount++
                continue
            }
            val outcome = seriesByGroup[GroupKey(item.currency, item.date.year)]
            if (outcome == null || outcome is SeriesOutcome.Fail) {
                val reason = (outcome as? SeriesOutcome.Fail)?.reason ?: "无该币种汇率数据"
                missingCount++
                missingIds.add(item.eventId)
                missing.merge(MissingKey(item.currency, item.date.toString(), reason), 1, Int::plus)
                continue
            }
            val series = (outcome as SeriesOutcome.Ok).series
            val row = series.pick(item.date)
            if (row == null) {
                missingCount++
                missingIds.add(item.eventId)
                val where = if (series.fromCache) "本地缓存" else series.source
                missing.merge(
                    MissingKey(item.currency, item.date.toString(), "$where 无该日期 ${FX_MAX_GAP_DAYS} 天内参考价"),
                    1,
                    Int::plus,
                )
                continue
            }
            val rateToTarget = BigDecimal.ONE.divide(row.rate, FX_MATH)
            incomeTotal = incomeTotal.add(item.income.multiply(rateToTarget, FX_MATH))
            expenseTotal = expenseTotal.add(item.expense.multiply(rateToTarget, FX_MATH))
            val amount = item.income.add(item.expense).multiply(rateToTarget, FX_MATH)
            if (amount.signum() != 0) convertedByEvent[item.eventId] = money(amount)
            val convertedIncome = item.income.multiply(rateToTarget, FX_MATH)
            val convertedExpense = item.expense.multiply(rateToTarget, FX_MATH)
            if (convertedIncome.signum() != 0) convertedIncomeByEvent[item.eventId] = money(convertedIncome)
            if (convertedExpense.signum() != 0) convertedExpenseByEvent[item.eventId] = money(convertedExpense)
            convertedCount++
            val key = RateKey(item.currency, item.date.toString(), row.date.toString(), series.source)
            val existing = rateUses[key]
            rateUses[key] = FxRateUse(
                currency = key.currency,
                requestedDate = key.requestedDate,
                rateDate = key.rateDate,
                rateToTargetDecimal = rateToTarget.stripTrailingZeros().toPlainString(),
                source = series.source,
                fromCache = series.fromCache,
                recordCount = (existing?.recordCount ?: 0) + 1,
            )
        }
        val resultWarnings = LinkedHashSet(warnings)
        if (missingCount > 0) {
            resultWarnings.add("有 $missingCount 笔交易缺少可用汇率，合计仅含已折算部分")
        }
        val rates = rateUses.values.sortedWith(
            compareBy({ it.currency }, { it.requestedDate }, { it.rateDate }, { it.source }),
        )
        val missingList = missing.entries
            .sortedWith(compareBy({ it.key.currency }, { it.key.date }, { it.key.reason }))
            .map { FxMissing(it.key.currency, it.key.date, it.value, it.key.reason) }
        return FxConversionResult(
            targetCurrency = target,
            incomeDecimal = money(incomeTotal),
            expenseDecimal = money(expenseTotal),
            convertedCount = convertedCount,
            missingCount = missingCount,
            missingEventIds = missingIds,
            rates = rates,
            missing = missingList,
            warnings = resultWarnings.toList(),
            convertedAmountByEvent = convertedByEvent,
            convertedIncomeByEvent = convertedIncomeByEvent,
            convertedExpenseByEvent = convertedExpenseByEvent,
        )
    }

    private fun invalidTargetResult(
        rawTarget: String,
        items: List<Item>,
        warnings: Set<String>,
    ): FxConversionResult {
        val missing = LinkedHashMap<MissingKey, Int>()
        items.forEach { item ->
            val reason = item.problem ?: "目标币种无效，未折算"
            missing.merge(MissingKey(item.rawCurrency, item.rawDate, reason), 1, Int::plus)
        }
        return FxConversionResult(
            targetCurrency = rawTarget,
            incomeDecimal = money(BigDecimal.ZERO),
            expenseDecimal = money(BigDecimal.ZERO),
            convertedCount = 0,
            missingCount = items.size,
            missingEventIds = items.mapTo(mutableSetOf()) { it.eventId },
            rates = emptyList(),
            missing = missing.entries
                .sortedWith(compareBy({ it.key.currency }, { it.key.date }, { it.key.reason }))
                .map { FxMissing(it.key.currency, it.key.date, it.value, it.key.reason) },
            warnings = warnings.toList(),
        )
    }

    private fun money(value: BigDecimal): String = value.setScale(2, RoundingMode.HALF_UP).toPlainString()

    private fun isCurrencyCode(code: String): Boolean = code.length == 3 && code.all { it in 'A'..'Z' }

    private data class GroupKey(val currency: String, val year: Int)

    private data class RateKey(val currency: String, val requestedDate: String, val rateDate: String, val source: String)

    private data class MissingKey(val currency: String, val date: String, val reason: String)

    private class Item(
        val eventId: String,
        val rawCurrency: String,
        val rawDate: String,
        val date: LocalDate,
        val currency: String,
        val income: BigDecimal,
        val expense: BigDecimal,
        val problem: String?,
    )

    private sealed interface Attempt {
        data class Ok(val series: FxSeries) : Attempt
        data class Unsupported(val detail: String) : Attempt
        data class Error(val reason: String) : Attempt
    }

    private sealed interface SeriesOutcome {
        data class Ok(val series: FxSeries) : SeriesOutcome
        data class Fail(val reason: String) : SeriesOutcome
    }
}
