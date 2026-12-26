package com.relos.personalfinance.data

import com.relos.personalfinance.backup.EncryptedBackupCodec
import com.relos.personalfinance.backup.LedgerCsvExporter
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import java.math.BigDecimal
import java.time.LocalDate

/**
 * 新功能 1~4 纯 JVM 回归单测（全合成数据）：
 * 1. TrendAnalyzer：月度/年度趋势、环比/同比与分类/商户拉动归因；
 * 2. RecurringExpenseDetector：按月/按年订阅识别、折合月支出、涨价与疑似重复扣费提醒；
 * 3. BudgetStore / BudgetAnalyzer：预算进度、月底预测、大额消费与分类突增提醒；
 * 4. EncryptedBackupCodec / LedgerCsvExporter：AES-256-GCM 加解密完整性校验与标准 CSV 导出。
 */
class NewFeaturesUnitTest {

    @Before
    fun setUp() {
        AutoRuleRegistry.replace(AutoRuleDefaults.rules, useFallback = true)
    }

    @After
    fun tearDown() {
        AutoRuleRegistry.replace(AutoRuleDefaults.rules, useFallback = true)
    }

    @Test
    fun trendAnalyzerComputesMonthlyYearlyMomYoyAndDrivers() {
        val rows = listOf(
            // 去年同月（2025-04）
            tx("t-yoy-1", "OUT", "500.00", "2025-04-10 12:00:00", "示例餐厅A", "FOOD"),
            tx("t-yoy-inc", "IN", "10000.00", "2025-04-01 09:00:00", "示例公司", "INCOME"),
            // 上月（2026-03）
            tx("t-prev-food", "OUT", "400.00", "2026-03-12 12:00:00", "示例餐厅A", "FOOD"),
            tx("t-prev-shop", "OUT", "300.00", "2026-03-15 18:00:00", "示例商城", "SHOPPING"),
            tx("t-prev-inc", "IN", "12000.00", "2026-03-01 09:00:00", "示例公司", "INCOME"),
            // 本月（2026-04）：餐饮暴涨 +600，购物减少 -200
            tx("t-cur-food1", "OUT", "750.00", "2026-04-05 12:00:00", "示例餐厅A", "FOOD"),
            tx("t-cur-food2", "OUT", "250.00", "2026-04-08 19:00:00", "示例咖啡B", "FOOD"),
            tx("t-cur-shop", "OUT", "100.00", "2026-04-09 14:00:00", "示例商城", "SHOPPING"),
            tx("t-cur-inc", "IN", "12500.00", "2026-04-01 09:00:00", "示例公司", "INCOME"),
            // 本人互转必须被排除，不得影响趋势
            tx("t-self", "OUT", "5000.00", "2026-04-09 15:00:00", "朝朝宝", "OTHER", txType = "朝朝宝转入"),
        )

        val trend = TrendAnalyzer.analyze(rows = rows, excludeSelfTransfers = true, mode = SummaryMode.PERSONAL)
        assertEquals("CNY", trend.currency)
        assertEquals("2026-04", trend.focusMonth)
        assertEquals(6, trend.recent6Months.size)
        assertEquals(12, trend.recent12Months.size)
        assertEquals(2, trend.yearly.size)

        // 环比：2026-04 支出 1100 vs 2026-03 支出 700 -> +400 (+57%)
        val mom = trend.mom
        assertNotNull(mom)
        assertEquals("2026-03", mom!!.baselinePeriod)
        assertEquals(BigDecimal("1100.00"), mom.currentExpense)
        assertEquals(BigDecimal("700.00"), mom.baselineExpense)
        assertEquals(BigDecimal("400.00"), mom.expenseDelta)
        assertEquals(57, mom.expenseDeltaPercent)

        // 同比：2026-04 支出 1100 vs 2025-04 支出 500 -> +600 (+120%)
        val yoy = trend.yoy
        assertNotNull(yoy)
        assertEquals("2025-04", yoy!!.baselinePeriod)
        assertEquals(BigDecimal("600.00"), yoy.expenseDelta)
        assertEquals(120, yoy.expenseDeltaPercent)

        // 归因：FOOD 增加 +600（+150%），拉动商户包含 示例餐厅A(+350) 与 示例咖啡B(+250)
        assertEquals("FOOD", trend.topIncreaseCategories.first().key)
        assertEquals(BigDecimal("600.00"), trend.topIncreaseCategories.first().delta)
        assertEquals("示例餐厅A", trend.topIncreaseCategories.first().topMerchants.first().merchant)
        // 归因：SHOPPING 减少 -200
        assertEquals("SHOPPING", trend.topDecreaseCategories.first().key)
        assertEquals(BigDecimal("-200.00"), trend.topDecreaseCategories.first().delta)
    }

    @Test
    fun recurringExpenseDetectorFindsMonthlyYearlyPriceHikeAndDuplicateCharge() {
        val today = LocalDate.of(2026, 4, 20)
        val rows = listOf(
            // 按月视频会员：前 3 期 25.00，第 4 期涨价到 30.00 (+20%)
            tx("r-vid-1", "OUT", "25.00", "2026-01-10 10:00:00", "示例视频会员", "ENTERTAINMENT"),
            tx("r-vid-2", "OUT", "25.00", "2026-02-10 10:00:00", "示例视频会员", "ENTERTAINMENT"),
            tx("r-vid-3", "OUT", "25.00", "2026-03-10 10:00:00", "示例视频会员", "ENTERTAINMENT"),
            tx("r-vid-4", "OUT", "30.00", "2026-04-10 10:00:00", "示例视频会员", "ENTERTAINMENT"),
            // 按月云存储：3 期 68.00，且 4 月出现 1 天内同额重复扣费
            tx("r-cld-1", "OUT", "68.00", "2026-02-15 08:00:00", "示例云存储", "UTILITIES"),
            tx("r-cld-2", "OUT", "68.00", "2026-03-15 08:00:00", "示例云存储", "UTILITIES"),
            tx("r-cld-3", "OUT", "68.00", "2026-04-15 08:00:00", "示例云存储", "UTILITIES"),
            tx("r-cld-dup", "OUT", "68.00", "2026-04-16 08:00:00", "示例云存储", "UTILITIES"),
            // 按年保险：2 期 1200.00 -> 折合每月 100.00
            tx("r-ins-1", "OUT", "1200.00", "2025-03-01 09:00:00", "示例年缴会员", "OTHER"),
            tx("r-ins-2", "OUT", "1200.00", "2026-03-01 09:00:00", "示例年缴会员", "OTHER"),
            // 偶发随机消费（不应被识别为固定支出）
            tx("r-rand-1", "OUT", "42.00", "2026-04-02 12:00:00", "示例偶发小店", "FOOD"),
            tx("r-rand-2", "OUT", "198.00", "2026-04-09 12:00:00", "示例偶发小店", "FOOD"),
        )

        val snapshot = RecurringExpenseDetector.detect(rows = rows, today = today)
        assertEquals(3, snapshot.items.size)
        assertEquals(1, snapshot.priceAlertCount)
        assertEquals(1, snapshot.duplicateAlertCount)

        val video = snapshot.items.first { it.merchant == "示例视频会员" }
        assertEquals(RecurringCadence.MONTHLY, video.cadence)
        assertEquals(BigDecimal("5.00"), video.priceChangeDelta)
        assertEquals(20, video.priceChangePercent)
        assertEquals(LocalDate.of(2026, 5, 10), video.nextEstimatedDate)

        val cloud = snapshot.items.first { it.merchant == "示例云存储" }
        assertEquals(LocalDate.of(2026, 4, 16), cloud.duplicateChargeDate)

        val yearly = snapshot.items.first { it.merchant == "示例年缴会员" }
        assertEquals(RecurringCadence.YEARLY, yearly.cadence)
        assertEquals(BigDecimal("100.00"), yearly.monthlyEquivalent)
        assertEquals(LocalDate.of(2027, 3, 1), yearly.nextEstimatedDate)
    }

    @Test
    fun budgetAnalyzerComputesPaceProjectionSurgeAndLargeExpenseAlerts() {
        val today = LocalDate.of(2026, 4, 10)
        val rows = listOf(
            // 历史 3 个月餐饮均值 300.00
            tx("b-h1", "OUT", "300.00", "2026-01-12 12:00:00", "示例食堂", "FOOD"),
            tx("b-h2", "OUT", "300.00", "2026-02-12 12:00:00", "示例食堂", "FOOD"),
            tx("b-h3", "OUT", "300.00", "2026-03-12 12:00:00", "示例食堂", "FOOD"),
            // 本月前 10 天餐饮已花 800.00（超均值 2.67 倍且增幅 +500 >= 200 -> 触发分类突增）
            tx("b-c1", "OUT", "800.00", "2026-04-05 19:00:00", "示例大餐", "FOOD"),
            // 本月购物单笔 1500.00（超过自定义大额阈值 1000）
            tx("b-c2", "OUT", "1500.00", "2026-04-08 14:00:00", "示例数码店", "SHOPPING"),
        )
        val config = BudgetConfig(
            currency = "CNY",
            monthlyTotalLimit = BigDecimal("4000.00"),
            categoryLimits = mapOf("FOOD" to BigDecimal("600.00")),
            largeExpenseThreshold = BigDecimal("1000.00"),
        )

        val analysis = BudgetAnalyzer.analyze(rows = rows, config = config, today = today)
        assertEquals("2026-04", analysis.month)
        assertEquals(BigDecimal("2300.00"), analysis.currentMonthSpent)
        // 第 10/30 天花 2300 -> 预计月底 6900 > 4000 -> PROJECTED_OVER
        assertEquals(BigDecimal("6900.00"), analysis.projectedMonthEndSpent)
        assertEquals(BudgetHealth.PROJECTED_OVER, analysis.overall!!.health)
        // FOOD 800 > 600 -> EXCEEDED
        assertEquals(BudgetHealth.EXCEEDED, analysis.categories.single { it.key == "FOOD" }.health)
        // 预警同时包含分类突增与单笔大额
        assertTrue(analysis.alerts.any { it.kind == SpendingAlertKind.CATEGORY_SURGE && it.categoryId == "FOOD" })
        assertTrue(analysis.alerts.any { it.kind == SpendingAlertKind.LARGE_EXPENSE && it.merchant == "示例数码店" })
    }

    @Test
    fun encryptedBackupCodecRoundtripsAndRejectsWrongPasswordOrTampering() {
        val entries = mapOf(
            "manifest.json" to """{"schemaVersion":1,"eventCount":42}""".toByteArray(Charsets.UTF_8),
            "database/finance_hub.db" to ("SQLite format 3\u0000" + "synthetic-payload").toByteArray(Charsets.UTF_8),
        )
        val zip = EncryptedBackupCodec.packZip(entries)
        val encrypted = EncryptedBackupCodec.encrypt(zip, "MySecret2026!")

        assertTrue(encrypted.copyOfRange(0, 6).contentEquals(EncryptedBackupCodec.MAGIC))
        val decrypted = EncryptedBackupCodec.decrypt(encrypted, "MySecret2026!")
        val unpacked = EncryptedBackupCodec.unpackZip(decrypted)
        assertEquals(2, unpacked.size)
        assertArrayEquals(entries["manifest.json"], unpacked["manifest.json"])
        assertArrayEquals(entries["database/finance_hub.db"], unpacked["database/finance_hub.db"])

        // 错密码必须被 GCM 认证拒绝
        try {
            EncryptedBackupCodec.decrypt(encrypted, "WrongPassphrase")
            fail("Expected wrong passphrase to fail")
        } catch (_: IllegalArgumentException) {
            // expected
        }

        // 篡改密文任意一字节必须被 GCM 认证拒绝
        val tampered = encrypted.copyOf()
        tampered[tampered.lastIndex] = (tampered[tampered.lastIndex].toInt() xor 0xFF).toByte()
        try {
            EncryptedBackupCodec.decrypt(tampered, "MySecret2026!")
            fail("Expected tampered ciphertext to fail")
        } catch (_: IllegalArgumentException) {
            // expected
        }
    }

    @Test
    fun ledgerCsvExporterProducesBomDeduplicatedNetAndFormulaSafeRows() {
        val rows = listOf(
            tx("c-1", "OUT", "100.00", "2026-04-12 10:00:00", "=EvilMerchant,Inc", "FOOD", note = "午餐"),
            tx("c-refund", "IN", "30.00", "2026-04-13 10:00:00", "退款-=EvilMerchant,Inc", "REFUND", status = "退款成功", eventType = "REFUND"),
        )
        val refunds = listOf(
            RefundLinkRow("lnk-1", primaryEventId = "c-1", secondaryEventId = "c-refund", amountDecimal = "30.00", currency = "CNY"),
        )
        val csv = LedgerCsvExporter.exportCsv(
            rows = rows,
            refunds = refunds,
            merchantAliases = mapOf("=evilmerchant,inc" to "规范餐饮店"),
        )
        assertTrue("CSV 应带 UTF-8 BOM 防止 Excel 乱码", csv.startsWith("\uFEFF日期,原始时间,"))
        assertTrue("原消费净支出应按退款抵扣后输出 -70.00", csv.contains(",-70.00,CNY,计入个人收支,餐饮,规范餐饮店,"))
        assertTrue("以 = 开头的原始商户名应做 CSV 公式注入转义", csv.contains("\"'=EvilMerchant,Inc\""))
        assertTrue("已抵扣退款行应标注已抵扣退款且净额 0.00", csv.contains(",0.00,CNY,已抵扣退款,"))
        assertFalse(csv.contains("NaN"))
    }

    private fun tx(
        id: String,
        direction: String,
        amount: String,
        occurredAt: String,
        merchant: String,
        category: String,
        status: String = "支付成功",
        eventType: String = "PAYMENT",
        txType: String = "消费",
        note: String = "",
    ) = TransactionSummaryRow(
        eventId = id,
        providerId = "ALIPAY",
        amountDecimal = amount,
        currency = "CNY",
        direction = direction,
        status = status,
        eventType = eventType,
        quality = DataQuality.AUTHORITATIVE_UNRECONCILED.name,
        occurredAtText = occurredAt,
        merchant = merchant,
        transactionType = txType,
        effectiveCategory = category,
        note = note,
    )
}
