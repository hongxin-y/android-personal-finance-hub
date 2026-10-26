package com.relos.personalfinance

import com.relos.personalfinance.forex.FX_SOURCE_BLENDED
import com.relos.personalfinance.forex.FX_SOURCE_ECB
import com.relos.personalfinance.forex.FxContribution
import com.relos.personalfinance.forex.FxConversionResult
import com.relos.personalfinance.forex.FxHttpException
import com.relos.personalfinance.forex.FxTransport
import com.relos.personalfinance.forex.HistoricalFxRepository
import com.relos.personalfinance.forex.OkHttpFxTransport
import java.io.File
import java.io.IOException
import java.time.LocalDate
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import okhttp3.OkHttpClient
import okhttp3.Call
import okhttp3.EventListener
import okhttp3.Response
import okhttp3.Protocol
import okhttp3.ResponseBody.Companion.toResponseBody
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

/**
 * v0.6 历史汇率模块契约测试（纯 JVM，不联网、不用 Robolectric）。
 *
 * 覆盖任务书验收项：方向（除 rate 而非乘）、逐日取价、周末回退、未来行不用、7 天缺失、
 * 跨年、不同目标币种、DECIMAL128 中间精度 + 合计 HALF_UP、本币/零值免请求、
 * 无效日期/币种/表头/HTML/base-quote/零负汇率/重复冲突不伪造总额、混合源仅在 ECB 不支持时回退、
 * 缓存离线复用、HTTP 失败回退缓存、取消不产生假成功、URL 无个人字段。
 */
class HistoricalFxTest {
    @Test fun cancellingTheRealTransportCancelsItsHttpCallBeforeTheResponseReturns() = runBlocking {
        val started = CountDownLatch(1)
        val release = CountDownLatch(1)
        val activeCall = AtomicReference<Call>()
        val client = OkHttpClient.Builder().eventListener(object : EventListener() {
            override fun callStart(call: Call) { activeCall.set(call) }
        }).addInterceptor { chain ->
            started.countDown()
            release.await(3, TimeUnit.SECONDS)
            Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).code(200).message("OK").body("date,base,quote,rate\n".toResponseBody()).build()
        }.build()
        val transport = OkHttpFxTransport(client)
        val job = launch(Dispatchers.Default) { transport.get("https://rates.example.invalid/") }
        try {
            assertTrue(started.await(3, TimeUnit.SECONDS))
            job.cancelAndJoin()
            assertTrue("取消必须直接取消HTTP调用，而非等到20秒超时", activeCall.get().isCanceled())
        } finally {
            release.countDown()
            job.cancel()
            client.dispatcher.executorService.shutdown()
            client.connectionPool.evictAll()
        }
    }

    @get:Rule
    val temp = TemporaryFolder()

    private val fixedToday: LocalDate = LocalDate.of(2026, 9, 10)

    // ---------- 构造辅助 ----------

    private class FakeTransport(private val handler: (String) -> String) : FxTransport {
        val urls = mutableListOf<String>()

        override suspend fun get(url: String): String {
            urls += url
            return handler(url)
        }
    }

    private fun csvRows(vararg rows: String): String = buildString {
        append("date,base,quote,rate\n")
        rows.forEach { append(it).append('\n') }
    }

    private fun row(date: String, rate: String, base: String = "CNY", quote: String = "USD"): String =
        "$date,$base,$quote,$rate"

    private fun usd(
        date: String,
        income: String = "10.00",
        expense: String = "0",
        currency: String = "USD",
        eventId: String = "e-$date",
    ): FxContribution = FxContribution(eventId, date, currency, income, expense)

    private fun repository(
        transport: FxTransport,
        directory: File = temp.newFolder(),
        day: LocalDate = fixedToday,
    ): HistoricalFxRepository = HistoricalFxRepository(directory, transport, { day })

    // ---------- 方向与逐日取价 ----------

    @Test
    fun sourceAmountIsDividedByRateNotMultiplied() = runBlocking {
        val transport = FakeTransport { csvRows(row("2026-09-04", "0.2")) }
        val result = repository(transport).convert(listOf(usd("2026-09-04", income = "10.00")))

        // 1CNY = 0.2USD，所以 10USD = 50CNY；乘成 2CNY 即为方向错误。
        assertEquals("50.00", result.incomeDecimal)
        assertEquals("0.00", result.expenseDecimal)
        assertEquals(1, result.convertedCount)
        assertEquals(0, result.missingCount)
        assertEquals("5", result.rates.single().rateToTargetDecimal)
        assertEquals(FX_SOURCE_ECB, result.rates.single().source)
        assertFalse(result.rates.single().fromCache)
    }

    @Test
    fun twoDaysWithDifferentRatesAreConvertedSeparately() = runBlocking {
        val transport = FakeTransport { csvRows(row("2026-09-03", "0.2"), row("2026-09-04", "0.25")) }
        val result = repository(transport).convert(
            listOf(usd("2026-09-03", "10.00"), usd("2026-09-04", "10.00")),
        )

        assertEquals("90.00", result.incomeDecimal)
        assertEquals(2, result.convertedCount)
        assertEquals(listOf("2026-09-03", "2026-09-04"), result.rates.map { it.rateDate })
        assertEquals(listOf("2026-09-03", "2026-09-04"), result.rates.map { it.requestedDate })
        assertEquals("同币种同年只发一次范围请求", 1, transport.urls.size)
    }

    @Test
    fun weekendFallsBackToPreviousFridayAndKeepsRequestedDate() = runBlocking {
        val transport = FakeTransport { csvRows(row("2026-09-04", "0.2"), row("2026-09-07", "0.25")) }
        val result = repository(transport).convert(listOf(usd("2026-09-06", "10.00")))

        val use = result.rates.single()
        assertEquals("2026-09-06", use.requestedDate)
        assertEquals("2026-09-04", use.rateDate)
        assertEquals("50.00", result.incomeDecimal)
    }

    @Test
    fun futureRowsAreNeverUsedForAnEarlierTradeDate() = runBlocking {
        val transport = FakeTransport { csvRows(row("2026-09-04", "0.2"), row("2026-09-08", "0.5")) }
        val result = repository(transport).convert(listOf(usd("2026-09-07", "10.00")))

        assertEquals("2026-09-04", result.rates.single().rateDate)
        assertEquals("50.00", result.incomeDecimal)
    }

    @Test
    fun rateOlderThanSevenDaysIsMissing() = runBlocking {
        val transport = FakeTransport { csvRows(row("2026-08-20", "0.2")) }
        val result = repository(transport).convert(listOf(usd("2026-09-04", "10.00")))

        assertEquals("0.00", result.incomeDecimal)
        assertEquals(0, result.convertedCount)
        assertEquals(1, result.missingCount)
        assertEquals(1, result.missing.single().recordCount)
        assertEquals("2026-09-04", result.missing.single().date)
    }

    @Test
    fun yearsAreRequestedSeparatelyAndJanuaryCanUsePreviousYearEnd() = runBlocking {
        val transport = FakeTransport { url ->
            if (url.contains("from=2024-12-25")) csvRows(row("2025-12-30", "0.2")) else csvRows(row("2025-12-31", "0.25"))
        }
        val result = repository(transport).convert(
            listOf(usd("2025-12-30", "10.00"), usd("2026-01-02", "10.00")),
        )

        assertEquals("90.00", result.incomeDecimal)
        assertEquals(2, transport.urls.size)
        assertTrue(transport.urls.any { it.contains("from=2024-12-25") && it.contains("to=2025-12-31") })
        assertTrue(transport.urls.any { it.contains("from=2025-12-25") && it.contains("to=2026-09-10") })
        assertEquals(listOf("2025-12-30", "2025-12-31"), result.rates.map { it.rateDate })
    }

    @Test
    fun otherTargetCurrencyIsSentAsBase() = runBlocking {
        val transport = FakeTransport { url ->
            if (url.contains("base=HKD")) csvRows(row("2026-09-04", "0.15", base = "HKD")) else error("unexpected $url")
        }
        val result = repository(transport).convert(listOf(usd("2026-09-04", "10.00")), targetCurrency = "HKD")

        assertEquals("HKD", result.targetCurrency)
        assertEquals("66.67", result.incomeDecimal)
        val url = transport.urls.single()
        assertTrue(url.contains("base=HKD"))
        assertTrue(url.contains("quotes=USD"))
    }

    // ---------- BigDecimal 精度 ----------

    @Test
    fun amountsAreRoundedOnlyInTheFinalSum() = runBlocking {
        val transport = FakeTransport { csvRows(row("2026-09-04", "0.4")) }
        val result = repository(transport).convert(
            List(3) { usd("2026-09-04", "0.01", eventId = "e$it") },
        )

        // 每笔 0.01/0.4 = 0.025；逐笔四舍五入会得到 0.03*3 = 0.09。
        assertEquals("0.08", result.incomeDecimal)
        assertEquals(3, result.rates.single().recordCount)
        assertEquals(3, result.convertedCount)
    }

    @Test
    fun sameDateSameCurrencyRatesAreGroupedIntoOneRow() = runBlocking {
        val transport = FakeTransport { csvRows(row("2026-09-04", "0.2")) }
        val result = repository(transport).convert(
            listOf(usd("2026-09-04", "10.00"), usd("2026-09-04", "5.00")),
        )

        val use = result.rates.single()
        assertEquals(2, use.recordCount)
        assertEquals("75.00", result.incomeDecimal)
    }

    // ---------- 无需汇率的情况 ----------

    @Test
    fun targetCurrencyAndZeroAmountsNeedNoRequest() = runBlocking {
        val transport = FakeTransport { error("不应联网") }
        val result = repository(transport).convert(
            listOf(
                FxContribution("e1", "2026-09-04", "CNY", "100.00", "20.00"),
                FxContribution("e2", "2026-09-04", "USD", "0", "0.00"),
            ),
        )

        assertEquals("100.00", result.incomeDecimal)
        assertEquals("20.00", result.expenseDecimal)
        assertEquals(2, result.convertedCount)
        assertEquals(0, result.missingCount)
        assertTrue(result.rates.isEmpty())
        assertTrue(transport.urls.isEmpty())
    }

    // ---------- 不伪造总额 ----------

    @Test
    fun invalidDateAndInvalidCurrencyAreMissing() = runBlocking {
        val transport = FakeTransport { csvRows(row("2026-09-04", "0.2")) }
        val result = repository(transport).convert(
            listOf(
                FxContribution("e1", "2026-02-30", "USD", "10.00", "0"),
                FxContribution("e2", "2026-09-04", "US", "10.00", "0"),
                FxContribution("e3", "2026-09-04", "USD", "10.00", "0"),
            ),
        )

        assertEquals(1, result.convertedCount)
        assertEquals(2, result.missingCount)
        assertEquals("50.00", result.incomeDecimal)
        assertTrue(result.missing.any { it.date == "2026-02-30" })
        assertTrue(result.missing.any { it.currency == "US" })
    }

    @Test
    fun futureTradeDateIsMissingWithoutRequest() = runBlocking {
        val transport = FakeTransport { csvRows(row("2026-09-04", "0.2")) }
        val result = repository(transport).convert(listOf(usd("2026-09-20", "10.00")))

        assertEquals(1, result.missingCount)
        assertEquals("0.00", result.incomeDecimal)
        assertTrue(result.missing.single().reason.contains("未来日期"))
        assertTrue(transport.urls.isEmpty())
    }

    @Test
    fun htmlBodyIsNotTreatedAsZeroOrOne() = runBlocking {
        val transport = FakeTransport { "<html><body>rate limited</body></html>" }
        val result = repository(transport).convert(listOf(usd("2026-09-04", "10.00")))

        assertEquals("0.00", result.incomeDecimal)
        assertEquals(0, result.convertedCount)
        assertEquals(1, result.missingCount)
        assertTrue(result.missing.single().reason.contains("数据无效"))
    }

    @Test
    fun mismatchedBaseOrQuoteIsRejected() = runBlocking {
        val wrongBase = repository(FakeTransport { csvRows(row("2026-09-04", "0.2", base = "EUR")) })
            .convert(listOf(usd("2026-09-04", "10.00")))
        assertEquals(1, wrongBase.missingCount)
        assertTrue(wrongBase.missing.single().reason.contains("数据无效"))

        val wrongQuote = repository(FakeTransport { csvRows(row("2026-09-04", "0.2", quote = "JPY")) })
            .convert(listOf(usd("2026-09-04", "10.00")))
        assertEquals(1, wrongQuote.missingCount)
        assertEquals("0.00", wrongQuote.incomeDecimal)
    }

    @Test
    fun zeroOrNegativeRatesAreRejected() = runBlocking {
        for (badRate in listOf("0", "-0.2", "abc")) {
            val result = repository(FakeTransport { csvRows(row("2026-09-04", badRate)) })
                .convert(listOf(usd("2026-09-04", "10.00")))
            assertEquals("bad rate=$badRate", 1, result.missingCount)
            assertEquals("bad rate=$badRate", "0.00", result.incomeDecimal)
            assertEquals("bad rate=$badRate", 0, result.convertedCount)
        }
    }

    @Test
    fun conflictingDuplicateRowsAreRejected() = runBlocking {
        val transport = FakeTransport { csvRows(row("2026-09-04", "0.2"), row("2026-09-04", "0.25")) }
        val result = repository(transport).convert(listOf(usd("2026-09-04", "10.00")))

        assertEquals(1, result.missingCount)
        assertEquals("0.00", result.incomeDecimal)
        assertTrue(result.missing.single().reason.contains("冲突"))
    }

    @Test
    fun identicalDuplicateRowsAreAcceptedOnce() = runBlocking {
        val transport = FakeTransport { csvRows(row("2026-09-04", "0.2"), row("2026-09-04", "0.200")) }
        val result = repository(transport).convert(listOf(usd("2026-09-04", "10.00")))

        assertEquals(0, result.missingCount)
        assertEquals("50.00", result.incomeDecimal)
    }

    @Test
    fun currentYearRefreshesWhenCacheLacksTheNeededDate() = runBlocking {
        val directory = temp.newFolder()
        repository(
            FakeTransport { csvRows(row("2026-09-04", "0.2")) },
            directory,
            day = LocalDate.of(2026, 9, 4),
        ).convert(listOf(usd("2026-09-04", "10.00")))

        val refreshed = FakeTransport { csvRows(row("2026-09-04", "0.2"), row("2026-09-18", "0.25")) }
        val result = repository(refreshed, directory, day = LocalDate.of(2026, 9, 20))
            .convert(listOf(usd("2026-09-18", "10.00")))

        assertEquals(1, refreshed.urls.size)
        assertEquals("40.00", result.incomeDecimal)
        assertEquals("2026-09-18", result.rates.single().rateDate)
        assertFalse(result.rates.single().fromCache)
    }

    @Test
    fun staleCacheStillConvertsCoveredDatesAndOnlyReportsTheRest() = runBlocking {
        val directory = temp.newFolder()
        repository(
            FakeTransport { csvRows(row("2026-09-04", "0.2")) },
            directory,
            day = LocalDate.of(2026, 9, 4),
        ).convert(listOf(usd("2026-09-04", "10.00")))

        val offline = FakeTransport { throw IOException("离线") }
        val result = repository(offline, directory, day = LocalDate.of(2026, 9, 20))
            .convert(listOf(usd("2026-09-05", "10.00"), usd("2026-09-18", "10.00")))

        assertEquals("50.00", result.incomeDecimal)
        assertEquals(1, result.convertedCount)
        assertEquals(1, result.missingCount)
        assertEquals("2026-09-18", result.missing.single().date)
        assertTrue(result.rates.single().fromCache)
        assertTrue(result.warnings.any { it.contains("网络错误") })
    }

    @Test
    fun repeatedMissingRowsAreCountedOnce() = runBlocking {
        val transport = FakeTransport { csvRows(row("2026-08-20", "0.2")) }
        val result = repository(transport).convert(
            List(3) { usd("2026-09-04", "10.00", eventId = "e$it") },
        )

        assertEquals(3, result.missingCount)
        assertEquals(1, result.missing.size)
        assertEquals(3, result.missing.single().recordCount)
        assertEquals("0.00", result.incomeDecimal)
    }

    @Test
    fun continuityRowBeforeRequestedRangeIsIgnored() = runBlocking {
        // 官方 v2 在起点为非交易日时会附带起点前最近一行（实测 from=2025-12-25 返回 2025-12-24）。
        val transport = FakeTransport { csvRows(row("2025-12-24", "0.1"), row("2025-12-31", "0.2")) }
        val result = repository(transport).convert(listOf(usd("2026-01-02", "10.00")))

        assertEquals("50.00", result.incomeDecimal)
        assertEquals("2025-12-31", result.rates.single().rateDate)
    }

    @Test
    fun responseWithOnlyOutOfRangeDatesIsRejected() = runBlocking {
        val transport = FakeTransport { csvRows(row("2024-01-02", "0.2")) }
        val result = repository(transport).convert(listOf(usd("2026-09-04", "10.00")))

        assertEquals(1, result.missingCount)
        assertEquals("0.00", result.incomeDecimal)
        assertTrue(result.missing.single().reason.contains("超出请求范围"))
    }

    // ---------- 数据源回退 ----------

    @Test
    fun blendedSourceIsUsedOnlyWhenEcbLacksTheCurrency() = runBlocking {
        val transport = FakeTransport { url ->
            if (url.contains("providers=ecb")) throw FxHttpException(404, "HTTP 404")
            csvRows(row("2026-09-06", "0.2"))
        }
        val result = repository(transport).convert(listOf(usd("2026-09-06", "10.00")))

        assertEquals("50.00", result.incomeDecimal)
        assertEquals(FX_SOURCE_BLENDED, result.rates.single().source)
        assertEquals("2026-09-06", result.rates.single().rateDate)
        assertEquals(2, transport.urls.size)
        assertTrue(result.warnings.any { it.contains("ECB") && it.contains("混合") })
    }

    @Test
    fun networkErrorDoesNotSwitchToBlendedSource() = runBlocking {
        val transport = FakeTransport { url ->
            if (url.contains("providers=ecb")) throw FxHttpException(500, "HTTP 500") else csvRows(row("2026-09-04", "0.2"))
        }
        val result = repository(transport).convert(listOf(usd("2026-09-04", "10.00")))

        assertEquals(1, result.missingCount)
        assertEquals("0.00", result.incomeDecimal)
        assertEquals(1, transport.urls.size)
        assertTrue(result.missing.single().reason.contains("500"))
    }

    @Test
    fun currencyRejectedByBothSourcesIsMissingWithoutAffectingOthers() = runBlocking {
        val transport = FakeTransport { url ->
            if (url.contains("quotes=ZZZ")) throw FxHttpException(404, "HTTP 404") else csvRows(row("2026-09-04", "0.2"))
        }
        val result = repository(transport).convert(
            listOf(
                FxContribution("e1", "2026-09-04", "ZZZ", "10.00", "0"),
                FxContribution("e2", "2026-09-04", "USD", "10.00", "0"),
            ),
        )

        assertEquals("50.00", result.incomeDecimal)
        assertEquals(1, result.convertedCount)
        assertEquals(1, result.missingCount)
        assertEquals("ZZZ", result.missing.single().currency)
        assertTrue(result.missing.single().reason.contains("404"))
    }

    @Test
    fun partialMissingKeepsConvertedAmounts() = runBlocking {
        val transport = FakeTransport { url ->
            if (url.contains("quotes=USD")) csvRows(row("2026-09-04", "0.2")) else throw FxHttpException(500, "HTTP 500")
        }
        val result = repository(transport).convert(
            listOf(usd("2026-09-04", "10.00"), FxContribution("e2", "2026-09-04", "EUR", "20.00", "0")),
        )

        assertEquals("50.00", result.incomeDecimal)
        assertEquals(1, result.convertedCount)
        assertEquals(1, result.missingCount)
        assertTrue(result.warnings.any { it.contains("仅含已折算部分") })
    }

    // ---------- 缓存 ----------

    @Test
    fun cacheIsReusedOfflineAfterReopen() = runBlocking {
        val directory = temp.newFolder()
        val online = FakeTransport { csvRows(row("2026-09-04", "0.2")) }
        val first = repository(online, directory).convert(listOf(usd("2026-09-04", "10.00")))
        assertEquals("50.00", first.incomeDecimal)
        assertFalse(first.rates.single().fromCache)
        assertTrue(directory.listFiles().orEmpty().any { it.name.contains("2026_") || it.name.contains("-2026-") })

        val offline = FakeTransport { throw IOException("离线") }
        val second = repository(offline, directory).convert(listOf(usd("2026-09-04", "10.00")))

        assertEquals("50.00", second.incomeDecimal)
        assertTrue(second.rates.single().fromCache)
        assertTrue("缓存已覆盖所需日期时不应联网", offline.urls.isEmpty())
        assertTrue(second.warnings.any { it.contains("本地缓存") })
    }

    @Test
    fun pastYearCacheIsReusedWithoutNetwork() = runBlocking {
        val directory = temp.newFolder()
        val online = FakeTransport { csvRows(row("2025-12-30", "0.2")) }
        assertEquals(
            "50.00",
            repository(online, directory).convert(listOf(usd("2025-12-30", "10.00"))).incomeDecimal,
        )

        val offline = FakeTransport { throw IOException("离线") }
        val second = repository(offline, directory).convert(listOf(usd("2025-12-30", "10.00")))

        assertEquals("50.00", second.incomeDecimal)
        assertTrue(offline.urls.isEmpty())
    }

    @Test
    fun httpErrorFallsBackToValidatedCache() = runBlocking {
        val directory = temp.newFolder()
        repository(FakeTransport { csvRows(row("2026-09-04", "0.2")) }, directory)
            .convert(listOf(usd("2026-09-04", "10.00")))

        val failing = FakeTransport { throw FxHttpException(503, "HTTP 503") }
        val result = repository(failing, directory)
            .convert(listOf(usd("2026-09-04", "10.00")), forceRefresh = true)

        assertEquals("50.00", result.incomeDecimal)
        assertTrue(result.rates.single().fromCache)
        assertEquals(1, failing.urls.size)
        assertTrue(result.warnings.any { it.contains("503") })
        assertTrue(result.warnings.any { it.contains("本地缓存") })
    }

    @Test
    fun httpErrorWithoutCacheIsMissing() = runBlocking {
        val result = repository(FakeTransport { throw FxHttpException(500, "HTTP 500") })
            .convert(listOf(usd("2026-09-04", "10.00")))

        assertEquals(1, result.missingCount)
        assertEquals("0.00", result.incomeDecimal)
        assertEquals(0, result.convertedCount)
        assertTrue(result.missing.single().reason.contains("500"))
    }

    @Test
    fun offlineWithoutCacheIsMissingNotOneToOne() = runBlocking {
        val result = repository(FakeTransport { throw IOException("无网络") })
            .convert(listOf(usd("2026-09-04", "10.00")))

        assertEquals("0.00", result.incomeDecimal)
        assertEquals(1, result.missingCount)
        assertTrue(result.missing.single().reason.contains("网络错误"))
    }

    // ---------- 请求范围与隐私 ----------

    @Test
    fun requestRangeIsYearBoundedByToday() = runBlocking {
        val transport = FakeTransport { csvRows(row("2026-09-04", "0.2")) }
        repository(transport).convert(listOf(usd("2026-09-04", "10.00")))

        val url = transport.urls.single()
        assertTrue(url, url.contains("from=2025-12-25"))
        assertTrue(url, url.contains("to=2026-09-10"))
        assertTrue(url, url.contains("base=CNY"))
        assertTrue(url, url.contains("quotes=USD"))
        assertTrue(url, url.contains("providers=ecb"))
        assertTrue(url, url.startsWith("https://api.frankfurter.dev/v2/rates.csv?"))
    }

    @Test
    fun requestUrlCarriesNoPersonalFields() = runBlocking {
        val transport = FakeTransport { csvRows(row("2026-09-04", "0.2")) }
        repository(transport).convert(
            listOf(FxContribution("event-42", "2026-09-04", "USD", "123.45", "0")),
        )

        val url = transport.urls.single()
        listOf("event-42", "123.45", "eventId", "merchant", "account").forEach { leak ->
            assertFalse("URL 泄露 $leak：$url", url.contains(leak))
        }
        val query = url.substringAfter('?').split('&').toSet()
        assertEquals(
            setOf("from=2025-12-25", "to=2026-09-10", "base=CNY", "quotes=USD", "providers=ecb"),
            query,
        )
    }

    @Test
    fun progressMessagesArePlainStrings() = runBlocking {
        val transport = FakeTransport { csvRows(row("2026-09-04", "0.2")) }
        val messages = mutableListOf<String>()
        repository(transport).convert(listOf(usd("2026-09-04", "10.00")), onProgress = { messages += it })

        assertTrue(messages.isNotEmpty())
        assertTrue(messages.all { it.isNotBlank() })
        assertFalse(messages.any { it.contains("e-2026") })
    }

    // ---------- 取消 ----------

    @Test
    fun cancelledConversionDoesNotReportFakeSuccess() = runBlocking {
        val transport = FxTransport {
            delay(5_000)
            csvRows(row("2026-09-04", "0.2"))
        }
        val repository = repository(transport)
        var result: FxConversionResult? = null
        val job = launch(Dispatchers.Default) {
            result = repository.convert(listOf(usd("2026-09-04", "10.00")))
        }
        delay(200)
        job.cancelAndJoin()

        assertNull(result)
        assertTrue(job.isCancelled)
    }

    // ---------- 可选真实联网（默认跳过） ----------

    @Test
    fun livePublicRatesWhenEnabled() = runBlocking {
        assumeTrue("设置 FINANCE_FX_LIVE=1 才运行真实联网测试", System.getenv("FINANCE_FX_LIVE") == "1")
        val repository = HistoricalFxRepository(temp.newFolder(), OkHttpFxTransport()) { LocalDate.of(2026, 9, 10) }
        val result = repository.convert(
            listOf(
                FxContribution("live-usd", "2026-09-04", "USD", "100.00", "0"),
                FxContribution("live-hkd", "2026-09-04", "HKD", "100.00", "0"),
            ),
        )

        assertEquals(2, result.convertedCount)
        assertEquals(0, result.missingCount)
        assertEquals("CNY", result.targetCurrency)
        assertTrue(result.incomeDecimal.toBigDecimal().signum() > 0)
        assertEquals(setOf("USD", "HKD"), result.rates.map { it.currency }.toSet())
        result.rates.forEach { use ->
            assertEquals("2026-09-04", use.requestedDate)
            assertTrue("rateDate=${use.rateDate}", use.rateDate <= "2026-09-04")
            assertTrue("source=${use.source}", use.source == FX_SOURCE_ECB || use.source == FX_SOURCE_BLENDED)
            assertTrue(use.rateToTargetDecimal.toBigDecimal().signum() > 0)
        }
        assertEquals(FX_SOURCE_ECB, result.rates.first { it.currency == "USD" }.source)
    }
}
