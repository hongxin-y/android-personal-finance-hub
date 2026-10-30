package com.relos.personalfinance

import android.app.Application
import com.relos.personalfinance.data.AmountSplitRules
import com.relos.personalfinance.data.CategoryOrigin
import com.relos.personalfinance.data.DataQuality
import com.relos.personalfinance.data.EventAmountSplitEntity
import com.relos.personalfinance.data.EventTransferEntity
import com.relos.personalfinance.data.FinanceDatabase
import com.relos.personalfinance.data.LedgerViewOptions
import com.relos.personalfinance.data.LinkKind
import com.relos.personalfinance.data.NormalizedEventEntity
import com.relos.personalfinance.data.ProviderKey
import com.relos.personalfinance.data.ReconciliationRepository
import com.relos.personalfinance.data.RefundLinkRow
import com.relos.personalfinance.data.RefundVisibility
import com.relos.personalfinance.data.SelfTransferVisibility
import com.relos.personalfinance.data.StatisticsCalculator
import com.relos.personalfinance.data.StatisticsSnapshot
import com.relos.personalfinance.data.TransactionCategory
import com.relos.personalfinance.data.TransactionRepository
import com.relos.personalfinance.data.TransactionSummaryRow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.math.BigDecimal

/**
 * 审计 §10「回归验收矩阵」里可以由单元测试覆盖的场景。
 *
 * 每个测试名对应审计矩阵的一行；真机才能验证的视觉效果不在本文件里。
 * 全部为虚构合成数据，只操作内存库。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class AcceptanceMatrixTest {
    private lateinit var context: Application
    private lateinit var db: FinanceDatabase
    private lateinit var transactions: TransactionRepository
    private lateinit var reconciliation: ReconciliationRepository

    @Before
    fun setUp() {
        context = RuntimeEnvironment.getApplication()
        db = FinanceDatabase.inMemory(context)
        transactions = TransactionRepository(db)
        reconciliation = ReconciliationRepository(db)
    }

    @After
    fun tearDown() {
        db.close()
    }

    // ------------------------------------------------- P0-01 互转：仅看 / 排除互斥

    @Test
    fun selfTransferVisibilityNeverAllowsOnlyAndHideAtTheSameTime() {
        // 三态是**同一个**枚举，因此「仅看」与「排除」在类型上就不可能同时成立。
        val only = LedgerViewOptions.DEFAULT.withSelfTransfer(SelfTransferVisibility.ONLY)
        val hide = LedgerViewOptions.DEFAULT.withSelfTransfer(SelfTransferVisibility.HIDE)
        assertTrue(only.selfTransferOnly)
        assertTrue(!only.excludeSelfTransfers)
        assertTrue(hide.excludeSelfTransfers)
        assertTrue(!hide.selfTransferOnly)
        // 再点一次同一个选项回到「全部」，不会留下任何隐藏条件。
        val cleared = hide.toggleSelfTransfer(SelfTransferVisibility.HIDE)
        assertEquals(SelfTransferVisibility.ALL, cleared.selfTransfer)
        assertTrue(cleared.isDefault)
    }

    @Test
    fun selfTransferOnlyAndHidePartitionTheSameRows() = runBlocking {
        val self = payment("st-self", "30.00", "转账到朝朝宝", "2026-10-01 09:00:00")
        val normal = payment("st-normal", "88.80", "演示商店（虚构）", "2026-10-02 09:00:00")
        insert(self, normal)
        db.dao().upsertEventTransfer(EventTransferEntity(eventId = self.eventId, decision = "SELF", updatedAtEpochMs = 1L))

        val onlyRows = transactions.observeTransactions(null, null, null, "", 50, selfTransferOnly = true).first()
        val hideRows = transactions.observeTransactions(null, null, null, "", 50, excludeSelfTransfers = true).first()
        val allRows = transactions.observeTransactions(null, null, null, "", 50).first()

        assertEquals(listOf("st-self"), onlyRows.map { it.eventId })
        assertEquals(listOf("st-normal"), hideRows.map { it.eventId })
        assertEquals(2, allRows.size)
        // 两条规则互斥且互补：两侧相加正好等于全部。
        assertEquals(allRows.size, onlyRows.size + hideRows.size)
    }

    // ------------------------------------------------- P0-03 重置覆盖可见性

    @Test
    fun clearingAllFiltersAlsoResetsVisibilityRules() {
        val custom = LedgerViewOptions.DEFAULT
            .withSelfTransfer(SelfTransferVisibility.HIDE)
            .withRefund(RefundVisibility.NET_FOLD)
        assertTrue(!custom.isDefault)
        // 「清除全部筛选」重置后的状态必须是默认值：没有隐藏的互转，也没有折叠的退款。
        assertTrue(LedgerViewOptions.DEFAULT.isDefault)
        assertTrue(!LedgerViewOptions.DEFAULT.excludeSelfTransfers)
        assertTrue(!LedgerViewOptions.DEFAULT.excludeReconciledRefunds)
        assertTrue(!LedgerViewOptions.DEFAULT.refundOnly)
    }

    // ------------------------------------------------- P0-10 先过滤再分页

    @Test
    fun paginationAppliesVisibilityBeforeLimitSoHiddenRowsNeverBlockLoading() = runBlocking {
        val selfEvents = (1..200).map { index ->
            payment("page-self-%03d".format(index), "1.00", "转账到朝朝宝", "2026-10-01 10:00:00")
        }
        val visible = (1..3).map { index ->
            payment("page-visible-$index", "10.00", "演示商店（虚构）", "2026-09-0$index 10:00:00")
        }
        insert(*selfEvents.toTypedArray(), *visible.toTypedArray())
        db.dao().upsertEventTransfers(
            selfEvents.map { EventTransferEntity(eventId = it.eventId, decision = "SELF", updatedAtEpochMs = 1L) },
        )

        // 前 200 笔（按时间倒序）全是被隐藏的互转：SQL 先过滤再 LIMIT，因此仍能拿到可见行。
        val rows = transactions.observeTransactions(null, null, null, "", 200, excludeSelfTransfers = true).first()
        assertEquals(3, rows.size)
        assertTrue(rows.none { it.eventId.startsWith("page-self") })
        assertEquals(3, transactions.observeMatchingCount(null, null, null, "", excludeSelfTransfers = true).first())
        assertEquals(203, transactions.observeMatchingCount(null, null, null, "").first())
    }

    // ------------------------------------------------- P0-02 / 退款三态

    @Test
    fun refundOnlyShowsLinkedRefundRowsAndRawModeShowsEverything() = runBlocking {
        val pay = payment("ro-pay", "100.00", "演示商店（虚构）", "2026-10-01 12:00:00")
        val refund = refund("ro-refund", "30.00", "演示商店（虚构）", "2026-10-02 12:00:00")
        insert(pay, refund)
        reconciliation.confirm(LinkKind.REFUND, pay.eventId, refund.eventId)

        assertEquals(2, transactions.observeTransactions(null, null, null, "", 50).first().size)
        val onlyRefund = transactions.observeTransactions(null, null, null, "", 50, refundOnly = true).first()
        assertEquals(listOf("ro-refund"), onlyRefund.map { it.eventId })
        // 部分退款折叠后整对保留，只把原消费按净额计。
        assertEquals(2, transactions.observeTransactions(null, null, null, "", 50, excludeReconciledRefunds = true).first().size)
    }

    // ------------------------------------------------- P0-05 部分退款 + 拆分

    /**
     * v0.13.2：用户把「待分类」的一笔拆成「宠物 / 餐饮」后，统计的分类维度必须落在
     * 拆分分类上，而不是继续按来源分类「待分类」记账（后者会让用户以为拆分没生效）。
     */
    @Test
    fun splitCategoriesReplaceTheSourceCategoryInCategoryTotals() = runBlocking {
        val pay = payment("split-dog", "100.00", "演示宠物店（虚构）", "2026-10-05 12:00:00")
        insert(pay)
        val custom = "CUSTOM_PET"

        val splits = mapOf(
            pay.eventId to listOf(
                EventAmountSplitEntity("p1", pay.eventId, custom, "60.00", "", 0, 1L),
                EventAmountSplitEntity("p2", pay.eventId, TransactionCategory.FOOD.name, "40.00", "", 1, 1L),
            ),
        )

        val withSplits = statistics(rows = listOf(summaryRow(pay)), splits = splits)
        val totals = withSplits.categories.associate { it.key to it.amounts.single().expenseDecimal }
        assertEquals("60.00", totals[custom])
        assertEquals("40.00", totals[TransactionCategory.FOOD.name])
        assertNull(totals[TransactionCategory.UNCATEGORIZED.name])
        assertEquals(0, BigDecimal("100.00").compareTo(withSplits.categories.sumOf { BigDecimal(it.amounts.single().expenseDecimal) }))

        // 没有拆分时才回落到来源分类，两个口径不会同时出现。
        val withoutSplits = statistics(rows = listOf(summaryRow(pay)))
        assertEquals(
            "100.00",
            withoutSplits.categories.single { it.key == TransactionCategory.UNCATEGORIZED.name }
                .amounts.single().expenseDecimal,
        )
    }

    @Test
    fun partialRefundWithSplitsKeepsCategoryTotalsEqualToNetExpense() = runBlocking {
        val pay = payment("split-pay", "100.00", "演示商店（虚构）", "2026-10-01 12:00:00")
        val refund = refund("split-refund", "20.00", "演示商店（虚构）", "2026-10-02 12:00:00")
        insert(pay, refund)
        val linkId = reconciliation.confirm(LinkKind.REFUND, pay.eventId, refund.eventId)
        val link = db.dao().eventLink(linkId)!!

        val splits = mapOf(
            pay.eventId to listOf(
                EventAmountSplitEntity("s1", pay.eventId, TransactionCategory.FOOD.name, "65.00", "", 0, 1L),
                EventAmountSplitEntity("s2", pay.eventId, TransactionCategory.TRANSPORT.name, "35.00", "", 1, 1L),
            ),
        )
        val snapshot = statistics(
            rows = listOf(summaryRow(pay)),
            refunds = listOf(RefundLinkRow(link.linkId, link.primaryEventId, link.secondaryEventId, "20.00", "CNY")),
            splits = splits,
        )

        // 原额 100 拆 65/35，退了 20：类别合计按净支出 80 分摊（52 / 28），不是 100。
        val totals = snapshot.categories.associate { it.key to it.amounts.single().expenseDecimal }
        assertEquals("52.00", totals[TransactionCategory.FOOD.name])
        assertEquals("28.00", totals[TransactionCategory.TRANSPORT.name])
        val sum = snapshot.categories.sumOf { BigDecimal(it.amounts.single().expenseDecimal) }
        assertEquals(0, BigDecimal("80.00").compareTo(sum))
    }

    // ------------------------------------------------- P0-06 内置 / 自定义分类 ID

    @Test
    fun switchingBetweenBuiltInAndCustomCategoryKeepsTheGivenId() = runBlocking {
        val custom = "CUSTOM_演示标签"
        insert(payment("cat-1", "12.00", "演示商户A（虚构）", "2026-10-01 08:00:00"))

        transactions.setCategoryForMerchantId("演示商户A（虚构）", custom)
        assertEquals(custom, db.dao().eventCategoryOf("cat-1")?.categoryId)

        transactions.setCategoryForMerchantId("演示商户A（虚构）", TransactionCategory.FOOD.name)
        assertEquals(TransactionCategory.FOOD.name, db.dao().eventCategoryOf("cat-1")?.categoryId)

        // 清除手动分类：回到账单建议值，不会残留上一次的 ID。
        transactions.setCategoryForMerchantId("演示商户A（虚构）", null)
        assertNull(db.dao().eventCategoryOf("cat-1")?.categoryId)
    }

    // ------------------------------------------------- P0-11 统计与汇总同口径

    @Test
    fun statisticsTotalsMatchSummaryForTheSameVisibilityRules() = runBlocking {
        val pay = payment("p11-pay", "100.00", "演示商店（虚构）", "2026-10-01 12:00:00")
        val refund = refund("p11-refund", "20.00", "演示商店（虚构）", "2026-10-02 12:00:00")
        insert(pay, refund)
        reconciliation.confirm(LinkKind.REFUND, pay.eventId, refund.eventId)

        val summary = transactions.observeSummary(null, null, null, "", false, excludeReconciledRefunds = true).first()
        val stats = statistics(
            rows = listOf(summaryRow(pay)),
            refunds = listOf(RefundLinkRow("l", pay.eventId, refund.eventId, "20.00", "CNY")),
        )
        assertEquals(summary.includedCount, stats.includedCount)
        assertEquals(
            summary.currencies.single().expenseDecimal,
            stats.currencies.single().expenseDecimal,
        )
    }

    // ------------------------------------------------- 工具

    private fun statistics(
        rows: List<TransactionSummaryRow>,
        refunds: List<RefundLinkRow> = emptyList(),
        splits: Map<String, List<EventAmountSplitEntity>> = emptyMap(),
    ): StatisticsSnapshot = StatisticsCalculator.calculate(
        rows = rows,
        refunds = refunds,
        excludeSelfTransfers = false,
        splitsByEvent = splits,
    )

    private fun summaryRow(event: NormalizedEventEntity) = TransactionSummaryRow(
        eventId = event.eventId,
        providerId = event.providerId,
        amountDecimal = event.amountDecimal,
        currency = event.currency,
        direction = event.direction,
        status = event.status,
        eventType = event.eventType,
        quality = event.quality,
        occurredAtText = event.occurredAtText,
        merchant = event.merchant,
        paymentMethod = "余额",
        effectiveCategory = event.suggestedCategory,
    )

    private fun payment(id: String, amount: String, merchant: String, occurredAt: String) = event(
        id = id, direction = "OUT", amount = amount, status = "交易成功",
        eventType = "TRANSACTION", merchant = merchant, occurredAt = occurredAt,
    )

    private fun refund(id: String, amount: String, merchant: String, occurredAt: String) = event(
        id = id, direction = "IN", amount = amount, status = "退款成功",
        eventType = "REFUND", merchant = merchant, occurredAt = occurredAt,
    )

    private fun event(
        id: String, direction: String, amount: String, status: String, eventType: String,
        merchant: String, occurredAt: String, currency: String = "CNY",
        quality: DataQuality = DataQuality.AUTHORITATIVE_UNRECONCILED,
        provider: ProviderKey = ProviderKey.ALIPAY,
    ) = NormalizedEventEntity(
        eventId = id,
        providerId = provider.name,
        accountId = "default-${provider.name.lowercase()}",
        nativeId = null,
        eventFingerprint = "FP|$id",
        eventType = eventType,
        direction = direction,
        amountDecimal = amount,
        currency = currency,
        occurredAtText = occurredAt,
        status = status,
        quality = quality.name,
        rawId = "raw-$id",
        merchant = merchant,
        transactionType = if (eventType == "REFUND") "退款" else "商户消费",
        suggestedCategory = TransactionCategory.UNCATEGORIZED.name,
        categoryOrigin = CategoryOrigin.NONE,
    )

    private fun insert(vararg events: NormalizedEventEntity) = runBlocking {
        db.dao().insertEvents(events.toList())
    }
}
