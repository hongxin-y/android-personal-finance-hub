package com.relos.personalfinance

import android.app.Application
import com.relos.personalfinance.data.CategoryOrigin
import com.relos.personalfinance.data.DataQuality
import com.relos.personalfinance.data.FinanceDatabase
import com.relos.personalfinance.data.LinkKind
import com.relos.personalfinance.data.NormalizedEventEntity
import com.relos.personalfinance.data.ProviderKey
import com.relos.personalfinance.data.ReconciliationRepository
import com.relos.personalfinance.data.SelfTransferDecision
import com.relos.personalfinance.data.TransactionCategory
import com.relos.personalfinance.data.TransactionRepository
import com.relos.personalfinance.data.TransactionSummary
import com.relos.personalfinance.importer.ConfirmOutcome
import com.relos.personalfinance.importer.ImportRepository
import com.relos.personalfinance.importer.PrepareOutcome
import com.relos.personalfinance.importer.StatementInput
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.File

/**
 * v0.7 统计口径回归：**微信确实有收入时，顶部「收入」不能再是 0**。
 *
 * 用户反馈：微信账单里有入账记录，但顶部统计卡收入一直是 0.00。
 * 根因是状态白名单只认「支付成功/交易成功/已收钱…」，而微信个人账单把
 * 「转账、红包已入账」写成 `已存入零钱`，于是这些明确的入账被当成「未完成」排除。
 *
 * 本测试锁定修复后的口径，并同时锁住不能被放松的边界：
 * - 只有**方向 IN + 微信/支付宝 + 明确入账措辞**才算收入；
 * - 方向 UNKNOWN（账单收/支为「/」）与待复核质量一律不计；
 * - 待入账 / 已转账等未完成或出账措辞不计（不把转账给他人凭空变成支出）；
 * - 本人互转勾选、资本划转、已确认退款抵扣、跨来源同笔去重的口径不变。
 *
 * 全部为虚构合成账单，不对应任何真实账户或交易。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class V07WechatIncomeSummaryTest {
    private lateinit var context: Application
    private lateinit var db: FinanceDatabase
    private lateinit var sourceDirectory: File
    private lateinit var importer: ImportRepository
    private lateinit var transactions: TransactionRepository
    private lateinit var reconciliation: ReconciliationRepository
    private var now = 1_760_000_000_000L

    @Before
    fun setUp() {
        context = RuntimeEnvironment.getApplication()
        db = FinanceDatabase.inMemory(context)
        sourceDirectory = File(context.cacheDir, "v07-income-${System.nanoTime()}").apply { mkdirs() }
        importer = ImportRepository(db, sourceDirectory) { now }
        transactions = TransactionRepository(db)
        reconciliation = ReconciliationRepository(db)
    }

    @After
    fun tearDown() {
        db.close()
        sourceDirectory.deleteRecursively()
    }

    @Test
    fun wechatInflowRowsWithExplicitCompletionStatusesCountAsIncome() = runBlocking {
        importCsv(
            wechatCsv(
                WechatRow("2026-10-01 09:00:00", "微信转账", "示例收款人甲（虚构）", "收入", "¥100.00", "/", "已存入零钱", "wx-in-1"),
                WechatRow("2026-10-02 09:00:00", "微信红包", "示例好友乙（虚构）", "收入", "20.00", "/", "已存入零钱", "wx-in-2"),
                WechatRow("2026-10-03 09:00:00", "商户消费", "示例便利店（虚构）", "支出", "30.00", "零钱", "支付成功", "wx-out-1"),
            ),
        )

        val summary = summary()
        val cny = summary.currencies.single()

        // 关键验收：微信明确入账 -> 收入 > 0（100.00 + 20.00）。
        assertEquals("120.00", cny.incomeDecimal)
        assertTrue(cny.incomeDecimal.toBigDecimal().signum() > 0)
        assertEquals("30.00", cny.expenseDecimal)
        assertEquals(3, cny.includedCount)
        assertEquals(0, summary.excludedUncertainCount)
    }

    @Test
    fun unknownDirectionPendingAndOutflowTransferRowsAreNotCountedAsIncome() = runBlocking {
        importCsv(
            wechatCsv(
                // 收/支 是「/」：方向未知，即使状态写着已存入零钱也不计。
                WechatRow("2026-10-04 09:00:00", "微信转账", "示例收款人丙（虚构）", "/", "50.00", "/", "已存入零钱", "wx-unknown-direction"),
                // 未完成措辞：待入账。
                WechatRow("2026-10-05 09:00:00", "微信转账", "示例收款人丁（虚构）", "收入", "60.00", "/", "待入账", "wx-pending"),
                // 出账方向的「已转账」仍按未完成处理，不凭空变成支出。
                WechatRow("2026-10-06 09:00:00", "微信转账", "示例收款人戊（虚构）", "支出", "70.00", "零钱", "已转账", "wx-out-transfer"),
            ),
        )

        val summary = summary()

        // 全部被排除时不产生任何币种合计行，收入/支出都必须是 0。
        assertEquals("0.00", incomeOf(summary))
        assertEquals("0.00", expenseOf(summary))
        assertEquals(3, summary.excludedUncertainCount)
    }

    @Test
    fun selfTransferIncomeIsExcludedOnlyWhenTheToggleIsOn() = runBlocking {
        importCsv(
            wechatCsv(
                WechatRow("2026-10-07 09:00:00", "微信转账", "示例本人账户（虚构）", "收入", "200.00", "/", "已存入零钱", "wx-self"),
            ),
        )
        val event = db.dao().eventsOnce(10).single()
        transactions.setSelfTransfer(event.eventId, SelfTransferDecision.SELF)

        val excluded = summary(excludeSelfTransfers = true)
        assertEquals("0.00", incomeOf(excluded))
        assertEquals(1, excluded.excludedSelfTransferCount)

        val included = summary(excludeSelfTransfers = false)
        assertEquals("200.00", incomeOf(included))
        assertEquals(0, included.excludedSelfTransferCount)
    }

    @Test
    fun confirmedRefundOffsetStillKeepsRefundOutOfIncome() = runBlocking {
        val payment = event("pay-1", ProviderKey.ALIPAY, "OUT", "100.00", "交易成功", "TRANSACTION", "演示商店（虚构）", "2026-10-01 12:00:00")
        val refund = event("refund-1", ProviderKey.ALIPAY, "IN", "100.00", "退款成功", "REFUND", "演示商店（虚构）", "2026-10-02 12:00:00")
        insert(payment, refund)
        reconciliation.confirm(LinkKind.REFUND, payment.eventId, refund.eventId)

        val summary = summary()
        val cny = summary.currencies.single()

        // 已确认抵扣的退款不计收入，原消费净支出为 0。
        assertEquals("0.00", cny.incomeDecimal)
        assertEquals("0.00", cny.expenseDecimal)
        assertEquals(1, summary.excludedReconciledCount)
    }

    @Test
    fun crossSourceDuplicateIsCountedOnceAfterAutoMatch() = runBlocking {
        val wallet = event(
            id = "wallet-1",
            provider = ProviderKey.WECHAT,
            direction = "OUT",
            amount = "88.00",
            status = "支付成功",
            eventType = "TRANSACTION",
            merchant = "演示咖啡店（虚构）",
            occurredAt = "2026-10-08 12:00:00",
            paymentMethod = "招商银行储蓄卡(9805)",
        )
        val bank = event(
            id = "bank-1",
            provider = ProviderKey.CMB,
            direction = "OUT",
            amount = "88.00",
            status = "未知",
            eventType = "TRANSACTION",
            merchant = "财付通（虚构渠道名）",
            occurredAt = "2026-10-08 12:00:00",
        )
        insert(wallet, bank)

        assertEquals("176.00", summary().currencies.single().expenseDecimal)

        val result = reconciliation.autoMatchSameTransactions()

        assertEquals(1, result.matchedPairs)
        val matched = summary()
        assertEquals("88.00", matched.currencies.single().expenseDecimal)
        assertEquals(1, matched.deduplicatedSourceCount)
        // 幂等：第二次不会再写入。
        assertEquals(0, reconciliation.autoMatchSameTransactions().matchedPairs)
        assertEquals(1, db.dao().eventLinkCount())
    }

    // ------------------------------------------------------------- helpers

    private data class WechatRow(
        val time: String,
        val type: String,
        val merchant: String,
        val flow: String,
        val amount: String,
        val paymentMethod: String,
        val status: String,
        val orderId: String,
    )

    private fun wechatCsv(vararg rows: WechatRow): ByteArray = buildString {
        appendLine("交易时间,交易类型,交易对方,商品,收/支,金额(元),支付方式,当前状态,交易单号,商户单号,备注")
        rows.forEach { row ->
            appendLine(
                "${row.time},${row.type},${row.merchant},/,${row.flow},${row.amount},${row.paymentMethod}," +
                    "${row.status},${row.orderId},/,/",
            )
        }
    }.trimEnd().toByteArray()

    private fun importCsv(bytes: ByteArray): Unit = runBlocking {
        val prepared = importer.prepare(ProviderKey.WECHAT, StatementInput("wechat_v07.csv", bytes))
        val ready = prepared as PrepareOutcome.Ready
        val confirmed = importer.confirm(ready.preview.attemptId)
        assertTrue("确认导入应成功：$confirmed", confirmed is ConfirmOutcome.Committed)
        now += 1_000
    }

    private fun event(
        id: String,
        provider: ProviderKey,
        direction: String,
        amount: String,
        status: String,
        eventType: String,
        merchant: String,
        occurredAt: String,
        paymentMethod: String = "",
    ) = NormalizedEventEntity(
        eventId = id,
        providerId = provider.name,
        accountId = "default-${provider.name.lowercase()}",
        nativeId = null,
        eventFingerprint = "FP|$id",
        eventType = eventType,
        direction = direction,
        amountDecimal = amount,
        currency = "CNY",
        occurredAtText = occurredAt,
        status = status,
        quality = DataQuality.AUTHORITATIVE_UNRECONCILED.name,
        rawId = "raw-$id",
        merchant = merchant,
        product = "",
        note = "",
        paymentMethod = paymentMethod,
        transactionType = if (eventType == "REFUND") "退款" else "商户消费",
        sourceCategory = "",
        suggestedCategory = TransactionCategory.UNCATEGORIZED.name,
        categoryOrigin = CategoryOrigin.NONE,
        metadataVersion = 1,
    )

    private fun insert(vararg events: NormalizedEventEntity) = runBlocking {
        db.dao().insertEvents(events.toList())
    }

    private suspend fun summary(excludeSelfTransfers: Boolean = true): TransactionSummary =
        transactions.observeSummary(null, null, null, "", excludeSelfTransfers).first()

    /** 没有任何币种合计行时按 0.00 处理（被排除的记录不会生成币种行）。 */
    private fun incomeOf(summary: TransactionSummary): String =
        summary.currencies.firstOrNull()?.incomeDecimal ?: "0.00"

    private fun expenseOf(summary: TransactionSummary): String =
        summary.currencies.firstOrNull()?.expenseDecimal ?: "0.00"
}
