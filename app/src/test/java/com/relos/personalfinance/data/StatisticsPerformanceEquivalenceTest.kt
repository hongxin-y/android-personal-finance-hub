package com.relos.personalfinance.data

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.math.BigDecimal
import java.time.LocalDate
import java.time.LocalTime
import kotlin.system.measureTimeMillis

/**
 * 性能优化等价性与基准回归测试（纯 JVM，全合成数据）：
 * 验证单遍统计、规则上下文缓存、预编译正则、日期快路径和热力图 O(N) 索引
 * 在所有会计口径与边界场景下与原行为完全一致，且大账本统计耗时显著受控。
 */
class StatisticsPerformanceEquivalenceTest {

    @Before
    fun setUp() {
        AutoRuleRegistry.replace(AutoRuleDefaults.rules, useFallback = true)
    }

    @After
    fun tearDown() {
        AutoRuleRegistry.replace(AutoRuleDefaults.rules, useFallback = true)
    }

    @Test
    fun `single pass statistics matches TransactionSummary and accounting invariants across all edge cases`() {
        val rows = listOf(
            // 普通支出（支付宝）
            row(
                id = "e-coffee",
                providerId = "ALIPAY",
                direction = "OUT",
                amount = "32.50",
                occurredAt = "2026-04-01 09:15:20",
                merchant = "示例咖啡馆",
                product = "美式咖啡",
                paymentMethod = "招商银行储蓄卡",
                category = "DINING",
            ),
            // 普通收入（工资）
            row(
                id = "e-salary",
                providerId = "CMB",
                direction = "IN",
                amount = "15000.00",
                status = "未知",
                occurredAt = "20260401",
                merchant = "示例科技有限公司",
                transactionType = "代发工资",
                category = "SALARY",
            ),
            // 余额宝收益发放（方向被导出为 UNKNOWN + NEEDS_REVIEW，依赖显式收益规则修正）
            row(
                id = "e-yuebao-income",
                providerId = "ALIPAY",
                direction = "UNKNOWN",
                quality = DataQuality.NEEDS_REVIEW.name,
                amount = "6.88",
                occurredAt = "2026-04-02 06:00:00",
                merchant = "余额宝",
                product = "余额宝-收益发放",
                category = "INCOME",
            ),
            // 朝朝宝转入（自动本人互转）
            row(
                id = "e-ccb-self",
                providerId = "CMB",
                direction = "OUT",
                status = "未知",
                amount = "2000.00",
                occurredAt = "2026-04-02",
                merchant = "朝朝宝",
                transactionType = "朝朝宝转入",
            ),
            // 朝朝宝转出手续费（费用保护 -> 真实支出，不能被本金/互转吞掉）
            row(
                id = "e-ccb-fee",
                providerId = "CMB",
                direction = "OUT",
                status = "未知",
                amount = "1.50",
                occurredAt = "2026-04-03",
                merchant = "招商银行",
                transactionType = "朝朝宝转出手续费",
                category = "OTHER",
            ),
            // 本金划转（用户否认本人互转后仍按本金单列）
            row(
                id = "e-capital-not-self",
                providerId = "ALIPAY",
                direction = "OUT",
                amount = "1000.00",
                occurredAt = "2026-04-03 14:20",
                merchant = "基金销售机构",
                transactionType = "基金申购",
                selfTransferDecision = SelfTransferDecision.NOT_SELF.name,
                selfTransferOrigin = DeterminationOrigin.MANUAL.name,
            ),
            // 手动本人互转
            row(
                id = "e-manual-self",
                providerId = "WECHAT",
                direction = "OUT",
                amount = "500.00",
                occurredAt = "2026-04-04 10:00:00",
                merchant = "零钱通",
                selfTransferDecision = SelfTransferDecision.SELF.name,
                selfTransferOrigin = DeterminationOrigin.MANUAL.name,
            ),
            // 部分退款原消费 + 多分类拆分
            row(
                id = "e-split-parent",
                providerId = "ALIPAY",
                direction = "OUT",
                amount = "100.00",
                occurredAt = "2026-04-05 18:30:00",
                merchant = "示例商超",
                category = "SHOPPING",
            ),
            // 对应部分退款
            row(
                id = "e-split-refund",
                providerId = "ALIPAY",
                direction = "IN",
                amount = "25.00",
                status = "退款成功",
                eventType = "REFUND",
                occurredAt = "2026-04-06 09:00:00",
                merchant = "退款-示例商超",
            ),
            // 全额退款原消费（交易关闭 + 确认退款链 -> 净支出 0.00，仍计入 includedCount）
            row(
                id = "e-full-refund-parent",
                providerId = "ALIPAY",
                direction = "OUT",
                status = "交易关闭",
                amount = "99.00",
                occurredAt = "2026-04-06 11:00:00",
                merchant = "示例出行",
                category = "TRAVEL",
            ),
            row(
                id = "e-full-refund-child",
                providerId = "ALIPAY",
                direction = "IN",
                status = "退款成功",
                eventType = "REFUND",
                amount = "99.00",
                occurredAt = "2026-04-06 12:00:00",
                merchant = "退款-示例出行",
            ),
            // 未匹配退款线索（pendingRefund）
            row(
                id = "e-pending-refund",
                providerId = "WECHAT",
                direction = "IN",
                status = "退款成功",
                amount = "18.00",
                occurredAt = "2026-04-07 15:00:00",
                merchant = "退款-示例外送",
            ),
            // 人工确认无效（NOT_POSTED）
            row(
                id = "e-invalid",
                providerId = "ALIPAY",
                direction = "OUT",
                status = "交易关闭",
                amount = "888.00",
                occurredAt = "2026-04-07 16:00:00",
                merchant = "示例未支付",
                validityDecision = InvalidTransactionDecision.INVALID.name,
                validityOrigin = DeterminationOrigin.MANUAL.name,
            ),
            // 重复来源记录
            row(
                id = "e-dup",
                providerId = "CMB",
                direction = "OUT",
                status = "未知",
                amount = "32.50",
                occurredAt = "2026-04-01",
                merchant = "示例咖啡馆",
                duplicateSourceCanonicalId = "e-coffee",
            ),
            // 外币消费（USD）
            row(
                id = "e-usd",
                providerId = "CMB",
                direction = "OUT",
                status = "未知",
                currency = "USD",
                amount = "12.00",
                occurredAt = "2026/04/08",
                merchant = "Example Cloud",
                category = "DIGITAL",
            ),
        )

        val refunds = listOf(
            RefundLinkRow(linkId = "lnk-1", primaryEventId = "e-split-parent", secondaryEventId = "e-split-refund", amountDecimal = "25.00", currency = "CNY"),
            RefundLinkRow(linkId = "lnk-2", primaryEventId = "e-full-refund-parent", secondaryEventId = "e-full-refund-child", amountDecimal = "99.00", currency = "CNY"),
        )
        val splitsByEvent = mapOf(
            "e-split-parent" to listOf(
                EventAmountSplitEntity("s1", "e-split-parent", "DINING", "60.00", "", 0, 1L),
                EventAmountSplitEntity("s2", "e-split-parent", "DAILY", "40.00", "", 1, 1L),
            ),
        )
        val aliases = mapOf("示例咖啡馆" to "合并咖啡品牌")

        for (mode in SummaryMode.entries) {
            for (excludeSelf in listOf(true, false)) {
                val expectedSummary = TransactionSummaryCalculator.calculate(
                    rows = rows,
                    excludeSelfTransfers = excludeSelf,
                    refunds = refunds,
                    mode = mode,
                )
                val snapshot = StatisticsCalculator.calculate(
                    rows = rows,
                    refunds = refunds,
                    excludeSelfTransfers = excludeSelf,
                    mode = mode,
                    merchantAliases = aliases,
                    splitsByEvent = splitsByEvent,
                )

                assertEquals("Summary mismatch for mode=$mode excludeSelf=$excludeSelf", expectedSummary, snapshot.summary)
                assertEquals(expectedSummary.includedCount, snapshot.includedCount)
                assertEquals(expectedSummary.excludedSelfTransferCount, snapshot.excludedSelfTransferCount)
                assertEquals(expectedSummary.currencies, snapshot.currencies)

                // 所有日期汇总的笔数与金额合计必须严格等于 summary 的各币种合计
                assertEquals(expectedSummary.includedCount, snapshot.days.sumOf { it.includedCount })
                for (cs in expectedSummary.currencies) {
                    val dayIncome = snapshot.days
                        .flatMap { it.amounts }
                        .filter { it.currency == cs.currency }
                        .fold(BigDecimal.ZERO) { acc, a -> acc.add(BigDecimal(a.incomeDecimal)) }
                    val dayExpense = snapshot.days
                        .flatMap { it.amounts }
                        .filter { it.currency == cs.currency }
                        .fold(BigDecimal.ZERO) { acc, a -> acc.add(BigDecimal(a.expenseDecimal)) }
                    assertEquals(BigDecimal(cs.incomeDecimal), dayIncome)
                    assertEquals(BigDecimal(cs.expenseDecimal), dayExpense)

                    // 分类拆分守恒：分类总收入/支出 == 币种总收入/支出
                    val catIncome = snapshot.categories
                        .flatMap { it.amounts }
                        .filter { it.currency == cs.currency }
                        .fold(BigDecimal.ZERO) { acc, a -> acc.add(BigDecimal(a.incomeDecimal)) }
                    val catExpense = snapshot.categories
                        .flatMap { it.amounts }
                        .filter { it.currency == cs.currency }
                        .fold(BigDecimal.ZERO) { acc, a -> acc.add(BigDecimal(a.expenseDecimal)) }
                    assertEquals(BigDecimal(cs.incomeDecimal), catIncome)
                    assertEquals(BigDecimal(cs.expenseDecimal), catExpense)
                }

                // 商户别名合并验证
                assertTrue(snapshot.merchants.any { it.key == "合并咖啡品牌" })
                assertFalse(snapshot.merchants.any { it.key == "示例咖啡馆" })
            }
        }

        // 验证 PERSONAL + excludeSelf=true 下的拆分净额分摊（100 - 25 = 75 -> 60% = 45.00, 40% = 30.00）
        val personal = StatisticsCalculator.calculate(
            rows = rows,
            refunds = refunds,
            excludeSelfTransfers = true,
            mode = SummaryMode.PERSONAL,
            merchantAliases = aliases,
            splitsByEvent = splitsByEvent,
        )
        val dailyGroup = personal.categories.first { it.key == "DAILY" }
        assertEquals("30.00", dailyGroup.amounts.single { it.currency == "CNY" }.expenseDecimal)
        val diningGroup = personal.categories.first { it.key == "DINING" }
        // 32.50 (coffee) + 45.00 (60% of 75.00) = 77.50
        assertEquals("77.50", diningGroup.amounts.single { it.currency == "CNY" }.expenseDecimal)
        assertEquals("2026-04-01", personal.minDate)
        assertEquals("2026-04-08", personal.maxDate)
    }

    @Test
    fun `EventTimeParser fast path matches standard and edge date formats`() {
        assertEquals(EventInstant(LocalDate.of(2026, 4, 15), LocalTime.of(12, 34, 56)), EventTimeParser.parse("2026-04-15 12:34:56"))
        assertEquals(EventInstant(LocalDate.of(2026, 4, 15), LocalTime.of(12, 34, 56)), EventTimeParser.parse("2026-04-15T12:34:56"))
        assertEquals(EventInstant(LocalDate.of(2026, 4, 15), LocalTime.of(9, 5, 0)), EventTimeParser.parse("2026/04/15 09:05"))
        assertEquals(EventInstant(LocalDate.of(2026, 4, 15), null), EventTimeParser.parse("2026-04-15"))
        assertEquals(EventInstant(LocalDate.of(2026, 4, 15), null), EventTimeParser.parse("20260415"))
        assertEquals(EventInstant(LocalDate.of(2026, 4, 5), LocalTime.of(8, 30, 0)), EventTimeParser.parse("2026年4月5日 8:30"))
        assertNull(EventTimeParser.parse("2026-02-30 10:00:00"))
        assertNull(EventTimeParser.parse("2026-04-15 25:00:00"))
        assertNull(EventTimeParser.parse(""))
        assertNull(EventTimeParser.parse("not-a-date"))
    }

    @Test
    fun `AutoRuleRegistry precompiled regex matches identically and handles invalid patterns safely`() {
        val custom = listOf(
            AutoRule(id = "bad-regex", matchType = AutoRuleMatchType.REGEX, pattern = "[unclosed", action = AutoRuleAction.SELF_TRANSFER),
            AutoRule(id = "disabled", enabled = false, matchType = AutoRuleMatchType.CONTAINS, pattern = "咖啡", action = AutoRuleAction.EXPENSE),
            AutoRule(id = "good-regex", matchType = AutoRuleMatchType.REGEX, pattern = "coffee|咖啡", action = AutoRuleAction.EXPENSE),
        )
        AutoRuleRegistry.rules = custom
        val fields = RuleFields(merchant = "Example Coffee Shop", product = "Latte")
        assertNull(AutoRuleRegistry.match(AutoRuleAction.SELF_TRANSFER, fields))
        val matched = AutoRuleRegistry.match(AutoRuleAction.EXPENSE, fields)
        assertNotNull(matched)
        assertEquals("good-regex", matched!!.id)
    }

    @Test
    fun `StatisticsHeatmapBuilder single pass handles all metrics and 53 week truncation`() {
        val days = (0 until 400).map { offset ->
            val date = LocalDate.of(2025, 1, 1).plusDays(offset.toLong()).toString()
            StatisticsDay(
                date = date,
                includedCount = (offset % 5) + 1,
                amounts = listOf(
                    StatisticsAmount(
                        currency = "CNY",
                        incomeDecimal = if (offset % 7 == 0) "500.00" else "0.00",
                        expenseDecimal = "${(offset % 10 + 1) * 10}.00",
                        count = (offset % 5) + 1,
                    ),
                ),
            )
        }
        for (metric in StatisticsHeatmapMetric.entries) {
            val map = StatisticsHeatmapBuilder.build(days, metric = metric, currency = "CNY")
            assertTrue(map.truncated)
            assertFalse(map.isEmpty)
            assertTrue(map.weeks.size <= StatisticsHeatmapBuilder.MAX_WEEKS + 1)
            assertEquals(days.sumOf { it.includedCount }, map.totalCount)
            val nonNullCells = map.weeks.flatMap { it.cells }.filterNotNull()
            assertEquals(StatisticsHeatmapBuilder.MAX_WEEKS * 7, nonNullCells.size)
            assertTrue(nonNullCells.any { it.level > 0 })
        }
    }

    @Test
    fun `large synthetic ledger statistics and heatmap stay fast`() {
        val merchants = listOf("示例咖啡", "示例外卖", "示例超市", "示例出行", "示例书店", "朝朝宝", "余额宝", "基金平台")
        val categories = listOf("DINING", "DAILY", "SHOPPING", "TRAVEL", "OTHER", "ENTERTAINMENT")
        val providers = listOf("ALIPAY", "WECHAT", "CMB")
        val baseDate = LocalDate.of(2025, 4, 1)
        val rows = (0 until 4_000).map { i ->
            val date = baseDate.plusDays((i % 365).toLong())
            val merchant = merchants[i % merchants.size]
            val txType = when (i % 20) {
                0 -> "朝朝宝转入"
                1 -> "基金申购"
                2 -> "余额宝-收益发放"
                else -> "消费"
            }
            row(
                id = "bench-$i",
                providerId = providers[i % providers.size],
                direction = if (i % 10 == 0) "IN" else "OUT",
                amount = "${(i % 200) + 1}.${(i % 90) + 10}",
                status = if (providers[i % providers.size] == "CMB") "未知" else "支付成功",
                occurredAt = "$date ${(i % 24).toString().padStart(2, '0')}:${(i % 60).toString().padStart(2, '0')}:00",
                merchant = merchant,
                product = "商品-$i",
                transactionType = txType,
                paymentMethod = if (i % 2 == 0) "招行储蓄卡" else "零钱",
                category = categories[i % categories.size],
            )
        }
        // 预热 JIT，再测稳定耗时
        StatisticsCalculator.calculate(rows)
        var snapshot: StatisticsSnapshot? = null
        var heatmap: StatisticsHeatmap? = null
        val elapsedMs = measureTimeMillis {
            snapshot = StatisticsCalculator.calculate(rows)
            heatmap = StatisticsHeatmapBuilder.build(snapshot!!.days, metric = StatisticsHeatmapMetric.NET_INCOME, currency = "CNY")
        }
        println("BENCHMARK 4000 rows StatisticsCalculator + Heatmap: ${elapsedMs}ms")
        assertNotNull(snapshot)
        assertNotNull(heatmap)
        assertEquals(4_000, snapshot!!.sampleCount)
        assertTrue("Expected 4000-row stats + heatmap under 1500ms, took ${elapsedMs}ms", elapsedMs < 1_500)
    }

    private fun row(
        id: String,
        providerId: String = "ALIPAY",
        direction: String = "OUT",
        amount: String = "10.00",
        currency: String = "CNY",
        status: String = "支付成功",
        eventType: String = "PAYMENT",
        quality: String = DataQuality.AUTHORITATIVE_UNRECONCILED.name,
        occurredAt: String = "2026-04-01 12:00:00",
        merchant: String = "示例商户",
        product: String = "",
        note: String = "",
        transactionType: String = "",
        paymentMethod: String = "",
        category: String = "OTHER",
        selfTransferDecision: String? = null,
        selfTransferOrigin: String? = null,
        validityDecision: String? = null,
        validityOrigin: String? = null,
        duplicateSourceCanonicalId: String? = null,
    ) = TransactionSummaryRow(
        eventId = id,
        providerId = providerId,
        amountDecimal = amount,
        currency = currency,
        direction = direction,
        status = status,
        eventType = eventType,
        quality = quality,
        occurredAtText = occurredAt,
        selfTransferDecision = selfTransferDecision,
        merchant = merchant,
        product = product,
        note = note,
        transactionType = transactionType,
        paymentMethod = paymentMethod,
        effectiveCategory = category,
        validityDecision = validityDecision,
        validityOrigin = validityOrigin,
        selfTransferOrigin = selfTransferOrigin,
        duplicateSourceCanonicalId = duplicateSourceCanonicalId,
    )
}
