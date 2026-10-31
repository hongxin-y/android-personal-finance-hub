package com.relos.personalfinance

import android.app.Application
import com.relos.personalfinance.data.CategoryOrigin
import com.relos.personalfinance.data.DataQuality
import com.relos.personalfinance.data.EventWithProvenance
import com.relos.personalfinance.data.FinanceDatabase
import com.relos.personalfinance.data.LinkKind
import com.relos.personalfinance.data.NormalizedEventEntity
import com.relos.personalfinance.data.ProviderKey
import com.relos.personalfinance.data.ReconciliationException
import com.relos.personalfinance.data.ReconciliationRepository
import com.relos.personalfinance.data.SelfTransferDecision
import com.relos.personalfinance.data.TransactionCategory
import com.relos.personalfinance.data.TransactionRepository
import com.relos.personalfinance.data.TransactionSummary
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/**
 * v0.5「退款抵扣 + 跨平台同笔关联」数据契约测试（真实 SQLite / Robolectric API 34）。
 *
 * 覆盖任务书验收项：
 * - 80 支出 + 80 退款 = 0 支出 0 收入；100 支出 + 20/30 部分退款 = 50；
 * - 超额 / 重复 / 逆时 / 币种不同 / 无效状态一律拒绝，且**不部分写入**；
 * - 取消关联恢复列表与统计；
 * - 支付宝 100 + 招行 100：确认前 200、确认后 100、只留一个列表项、组合来源、
 *   招行筛选仍能看见规范钱包记录、取消还原；
 * - 同金额同时间的两笔真实记录**绝不自动确认**，未确认仍保持两笔；
 * - 跨月退款归原消费月份；先银行退款配对再匹配原消费只抵扣一次；
 * - 本人互转与关联互斥；同笔/退款共同参与的限制；
 * - 重导 / 重开库后关系与手动分类保留。
 *
 * 全部记录都是**虚构合成数据**，不对应任何真实账单、真实账户或银行接口验证。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class ReconciliationDataTest {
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

    // ------------------------------------------------- 退款抵扣：净支出与收入

    @Test
    fun fullRefundsOffsetEveryExpenseToZero() = runBlocking {
        val expenses = (1..80).map { index -> expense("out-$index", "100.00") }
        val refunds = (1..80).map { index -> refund("refund-$index", "100.00") }
        insert(expenses + refunds)

        val before = summary()
        assertReconciles(before)
        assertEquals(160, before.matchingCount)
        // v0.6：未确认的退款入账不再当普通收入，进 pendingRefund 解释桶。
        assertEquals(80, before.includedCount)
        assertEquals(80, before.pendingRefundCount)
        assertEquals("8000.00", before.currencies.single().expenseDecimal)
        assertEquals("0.00", before.currencies.single().incomeDecimal)
        assertEquals("8000.00", before.currencies.single().pendingRefundDecimal)
        assertEquals("0.00", before.currencies.single().refundOffsetDecimal)

        expenses.zip(refunds).forEach { (expense, refund) ->
            reconciliation.confirm(LinkKind.REFUND, expense.eventId, refund.eventId)
        }

        val after = summary()
        assertReconciles(after)
        assertEquals(160, after.matchingCount)
        assertEquals(80, after.includedCount)
        assertEquals(80, after.excludedReconciledCount)
        val cny = after.currencies.single()
        assertEquals("CNY", cny.currency)
        // 全部退款抵扣：净支出 0，退款也不再计收入。
        assertEquals("0.00", cny.expenseDecimal)
        assertEquals("0.00", cny.incomeDecimal)
        assertEquals("8000.00", cny.refundOffsetDecimal)
        assertEquals(80, cny.includedCount)

        // 列表仍然是 160 行：原消费显示净支出 0.00，退款标注原消费且不计收入。
        val rows = list(limit = 200)
        assertEquals(160, rows.size)
        val parents = rows.filter { it.direction == "OUT" }
        assertEquals(80, parents.size)
        parents.forEach { parent ->
            assertEquals("100.00", parent.refundTotalDecimal)
            assertEquals("0.00", parent.netExpenseDecimal)
            assertNull(parent.refundParentEventId)
        }
        val matchedRefunds = rows.filter { it.direction == "IN" }
        assertEquals(80, matchedRefunds.size)
        matchedRefunds.forEach { refund ->
            assertNotNull(refund.refundParentEventId)
            assertNull(refund.netExpenseDecimal)
        }
        assertEquals(160, count())
    }

    @Test
    fun partialRefundsNetToFifty() = runBlocking {
        val parent = expense("out-1", "100.00")
        val first = refund("refund-1", "20.00")
        val second = refund("refund-2", "30.00")
        insert(parent, first, second)

        reconciliation.confirm(LinkKind.REFUND, parent.eventId, first.eventId)
        var current = summary()
        assertReconciles(current)
        assertEquals("80.00", current.currencies.single().expenseDecimal)
        assertEquals("20.00", current.currencies.single().refundOffsetDecimal)
        // 原消费按净额计入；第二笔退款还没确认 -> pendingRefund（v0.6）。
        assertEquals(1, current.includedCount)
        assertEquals(1, current.pendingRefundCount)
        assertEquals("30.00", current.currencies.single().pendingRefundDecimal)
        assertEquals(1, current.excludedReconciledCount)

        reconciliation.confirm(LinkKind.REFUND, parent.eventId, second.eventId)
        current = summary()
        assertReconciles(current)
        assertEquals(3, current.matchingCount)
        assertEquals(1, current.includedCount)
        assertEquals(2, current.excludedReconciledCount)
        val cny = current.currencies.single()
        assertEquals("50.00", cny.expenseDecimal)
        assertEquals("0.00", cny.incomeDecimal)
        assertEquals("50.00", cny.refundOffsetDecimal)

        val parentRow = list().single { it.eventId == parent.eventId }
        assertEquals("50.00", parentRow.refundTotalDecimal)
        assertEquals("50.00", parentRow.netExpenseDecimal)
    }

    @Test
    fun fullRefundStillCountsAsIncludedWithZeroAmount() = runBlocking {
        val parent = expense("out-1", "88.88")
        val refund = refund("refund-1", "88.88")
        insert(parent, refund)
        reconciliation.confirm(LinkKind.REFUND, parent.eventId, refund.eventId)

        val current = summary()
        assertReconciles(current)
        assertEquals(1, current.includedCount)
        assertEquals(0, current.excludedUncertainCount)
        assertEquals("0.00", current.currencies.single().expenseDecimal)
        assertEquals("88.88", current.currencies.single().refundOffsetDecimal)
    }

    // ------------------------------------------------------- 拒绝且不部分写入

    @Test
    fun overRefundIsRejectedWithoutPartialWrite() = runBlocking {
        val parent = expense("out-1", "100.00")
        val first = refund("refund-1", "60.00")
        val second = refund("refund-2", "50.00")
        insert(parent, first, second)

        reconciliation.confirm(LinkKind.REFUND, parent.eventId, first.eventId)
        val beforeFailure = summary()
        val linksBefore = db.dao().eventLinkCount()

        assertRejected("超过原消费") {
            reconciliation.confirm(LinkKind.REFUND, parent.eventId, second.eventId)
        }
        assertEquals("失败不能部分写入", linksBefore, db.dao().eventLinkCount())
        assertEquals(beforeFailure, summary())
        // 事件本身没有任何改动。
        assertEquals("100.00", db.dao().eventById(parent.eventId)!!.amountDecimal)
        assertEquals("50.00", db.dao().eventById(second.eventId)!!.amountDecimal)

        // 取消第一笔之后，第二笔可以按剩余额度正常确认。
        reconciliation.unlink(ReconciliationRepository.linkIdOf(LinkKind.REFUND, parent.eventId, first.eventId))
        reconciliation.confirm(LinkKind.REFUND, parent.eventId, second.eventId)
        assertEquals("50.00", summary().currencies.single().expenseDecimal)
    }

    @Test
    fun refundAlreadyMatchedToAnotherExpenseIsRejected() = runBlocking {
        val parentA = expense("out-a", "100.00")
        val parentB = expense("out-b", "100.00")
        val refund = refund("refund-1", "30.00")
        insert(parentA, parentB, refund)

        reconciliation.confirm(LinkKind.REFUND, parentA.eventId, refund.eventId)
        assertRejected("已关联到其他消费") {
            reconciliation.confirm(LinkKind.REFUND, parentB.eventId, refund.eventId)
        }
        assertEquals(1, db.dao().eventLinkCount())
    }

    @Test
    fun duplicateConfirmOfSamePairIsRejected() = runBlocking {
        val parent = expense("out-1", "100.00")
        val refund = refund("refund-1", "40.00")
        insert(parent, refund)

        reconciliation.confirm(LinkKind.REFUND, parent.eventId, refund.eventId)
        assertRejected("已存在") {
            reconciliation.confirm(LinkKind.REFUND, parent.eventId, refund.eventId)
        }
        assertEquals(1, db.dao().eventLinkCount())
        assertEquals("60.00", summary().currencies.single().expenseDecimal)
    }

    @Test
    fun refundEarlierThanExpenseIsRejected() = runBlocking {
        val parent = expense("out-1", "100.00", occurredAt = "2026-10-05 12:00:00")
        val early = refund("refund-early", "100.00", occurredAt = "2026-10-04 12:00:00")
        insert(parent, early)

        assertRejected("不能早于原消费") {
            reconciliation.confirm(LinkKind.REFUND, parent.eventId, early.eventId)
        }
        assertEquals(0, db.dao().eventLinkCount())
        // 同日退款（银行只有日期、钱包有时刻）必须被接受。
        val sameDayBankRefund = event(
            id = "refund-same-day",
            provider = ProviderKey.CMB,
            direction = "IN",
            amount = "100.00",
            status = "未知",
            occurredAt = "2026-10-05",
        )
        insert(sameDayBankRefund)
        reconciliation.confirm(LinkKind.REFUND, parent.eventId, sameDayBankRefund.eventId)
        assertEquals(1, db.dao().eventLinkCount())
    }

    @Test
    fun currencyMismatchIsRejected() = runBlocking {
        val parent = expense("out-1", "100.00", currency = "CNY")
        val usdRefund = refund("refund-usd", "100.00", currency = "USD")
        insert(parent, usdRefund)

        assertRejected("币种不同") {
            reconciliation.confirm(LinkKind.REFUND, parent.eventId, usdRefund.eventId)
        }
        assertEquals(0, db.dao().eventLinkCount())
        // 候选里也不会出现不同币种的记录。
        assertTrue(reconciliation.candidates(parent.eventId, LinkKind.REFUND).isEmpty())
    }

    @Test
    fun untrustedStatusesCannotParticipate() = runBlocking {
        val goodParent = expense("out-good", "100.00")
        val goodRefund = refund("refund-good", "100.00")
        insert(goodParent, goodRefund)

        // 退款侧状态不可信。
        listOf("退款失败", "退款处理中", "退款关闭").forEachIndexed { index, status ->
            val bad = refund("refund-bad-$index", "100.00", status = status)
            insert(bad)
            assertRejected("必须成功入账") {
                reconciliation.confirm(LinkKind.REFUND, goodParent.eventId, bad.eventId)
            }
        }
        // 原消费侧状态不可信（失败/取消）。
        listOf("支付失败", "已取消").forEachIndexed { index, status ->
            val bad = expense("out-bad-$index", "100.00", status = status)
            insert(bad)
            assertRejected("不可信") {
                reconciliation.confirm(LinkKind.REFUND, bad.eventId, goodRefund.eventId)
            }
        }
        // v0.13.9：「交易关闭」不再一律拒绝 —— 支付宝正是把**已全额退款**的原订单
        // 导出成「交易关闭」，同店同额已完成的退款要能配上（正面用例见
        // V06RefundRecognitionTest.closedOriginalPaymentWithFullRefundIsStillConfirmable）。
        // 关闭单 + **不同金额**的退款仍拒绝，见 closedPaymentWithPartialRefundIsStillRejected。
        // v0.6：待复核原单只在「明确退款线索 + 标准店名相同 + 同平台」时才例外；
        // 这里店名不同，仍然拒绝（允许的例外由 V06RefundRecognitionTest 覆盖）。
        val needsReview = expense("out-review", "100.00").copy(
            quality = DataQuality.NEEDS_REVIEW.name,
            merchant = "别的商店（虚构）",
        )
        insert(needsReview)
        assertRejected("不可信") {
            reconciliation.confirm(LinkKind.REFUND, needsReview.eventId, goodRefund.eventId)
        }
        assertEquals(0, db.dao().eventLinkCount())
        // 质量字段没有被"修复"，仍然是待复核。
        assertEquals(DataQuality.NEEDS_REVIEW.name, db.dao().eventById(needsReview.eventId)!!.quality)
        // 候选里也不会出现不可信状态的记录（只剩合法的那笔退款）。
        assertEquals(
            listOf("refund-good"),
            reconciliation.candidates(goodParent.eventId, LinkKind.REFUND).map { it.event.eventId },
        )
    }

    @Test
    fun closedPaymentWithPartialRefundIsStillRejected() = runBlocking {
        // 「交易关闭」只认**全额**退还：同店同额可以配，金额不等仍然拒绝，
        // 否则部分退款场景会把净支出算错（关闭单本身已不计收支）。
        val closedParent = expense("out-closed", "100.00", status = "交易关闭")
        val partialRefund = refund("refund-partial-50", "50.00")
        insert(closedParent, partialRefund)

        assertRejected("不可信") {
            reconciliation.confirm(LinkKind.REFUND, closedParent.eventId, partialRefund.eventId)
        }
        assertEquals(0, db.dao().eventLinkCount())
        assertEquals(0, reconciliation.candidates(closedParent.eventId, LinkKind.REFUND).size)
    }

    @Test
    fun confirmedRefundedParentOverridesStatusAmbiguity() = runBlocking {
        // 原消费状态是「已退款」且 eventType = REFUND 但方向 OUT：未确认前按当前口径不可信。
        val parent = expense("out-refunded", "66.00", status = "已退款", eventType = "REFUND")
        val refund = refund("refund-for-refunded", "66.00")
        insert(parent, refund)

        val before = summary()
        assertReconciles(before)
        assertEquals(2, before.matchingCount)
        // 原消费待复核、退款也还没确认：两笔都不计入收支（退款进 pendingRefund）。
        assertEquals(0, before.includedCount)
        assertEquals(1, before.excludedUncertainCount)
        assertEquals(1, before.pendingRefundCount)
        assertEquals("0.00", before.currencies.single().incomeDecimal)
        assertEquals("0.00", before.currencies.single().expenseDecimal)
        assertEquals("66.00", before.currencies.single().pendingRefundDecimal)

        reconciliation.confirm(LinkKind.REFUND, parent.eventId, refund.eventId)
        val after = summary()
        assertReconciles(after)
        assertEquals(2, after.matchingCount)
        assertEquals(1, after.includedCount)
        assertEquals(1, after.excludedReconciledCount)
        assertEquals(0, after.excludedUncertainCount)
        // 全退：净支出 0，退款不再计收入。
        assertEquals("0.00", after.currencies.single().expenseDecimal)
        assertEquals("0.00", after.currencies.single().incomeDecimal)
        assertEquals("66.00", after.currencies.single().refundOffsetDecimal)
        // 质量字段没有被改写。
        assertEquals(
            DataQuality.AUTHORITATIVE_UNRECONCILED.name,
            db.dao().eventById(parent.eventId)!!.quality,
        )
        assertEquals("已退款", db.dao().eventById(parent.eventId)!!.status)
    }

    @Test
    fun unlinkRestoresListAndSummaryExactly() = runBlocking {
        val parent = expense("out-1", "100.00")
        val refund = refund("refund-1", "35.00")
        insert(parent, refund)
        val before = summary()
        val listBefore = list()

        val linkId = reconciliation.confirm(LinkKind.REFUND, parent.eventId, refund.eventId)
        assertTrue(summary() != before)
        reconciliation.unlink(linkId)

        assertEquals(before, summary())
        assertEquals(listBefore.map { it.eventId }, list().map { it.eventId })
        assertEquals("0.00", list().single { it.eventId == parent.eventId }.refundTotalDecimal)
        assertNull(list().single { it.eventId == refund.eventId }.refundParentEventId)
        // 原始记录一条都没被删除。
        assertEquals(2, db.dao().eventCount())
        // 幂等：重复取消不报错。
        reconciliation.unlink(linkId)
    }

    // ------------------------------------------------- 同一笔交易：跨平台去重

    @Test
    fun sameTransactionDeduplicatesWalletAndBankSources() = runBlocking {
        val wallet = expense(
            "alipay-1",
            "100.00",
            provider = ProviderKey.ALIPAY,
            occurredAt = "2026-10-04 12:00:00",
        ).copy(paymentMethod = "招商银行储蓄卡(1234)")
        val bank = event(
            id = "cmb-1",
            provider = ProviderKey.CMB,
            direction = "OUT",
            amount = "100.00",
            status = "未知",
            occurredAt = "2026-10-04",
            merchant = "示例商户",
        )
        insert(wallet, bank)

        // 确认前：两笔都计入，支出 200.00。
        assertEquals(2, list().size)
        assertEquals(2, count())
        assertEquals("200.00", summary().currencies.single().expenseDecimal)

        val linkId = reconciliation.confirm(LinkKind.SAME_TRANSACTION, wallet.eventId, bank.eventId)

        // 确认后：只剩规范钱包记录，支出 100.00，影子进入独立参考计数。
        val rows = list()
        assertEquals(1, rows.size)
        val canonical = rows.single()
        assertEquals(wallet.eventId, canonical.eventId)
        assertEquals("ALIPAY", canonical.providerId)
        assertEquals("CMB", canonical.fundingProviderId)
        assertEquals(bank.eventId, canonical.fundingEventId)
        assertEquals(linkId, canonical.sameTransactionLinkId)
        assertEquals(1, count())
        val after = summary()
        assertReconciles(after)
        assertEquals(1, after.matchingCount)
        assertEquals(1, after.includedCount)
        assertEquals(1, after.deduplicatedSourceCount)
        assertEquals("100.00", after.currencies.single().expenseDecimal)
        assertEquals("0.00", after.currencies.single().incomeDecimal)

        // 银行卡筛选仍能看见规范钱包记录（月份/分类/条数都以钱包记录为准）。
        val bankFiltered = list(providerId = "CMB")
        assertEquals(1, bankFiltered.size)
        assertEquals(wallet.eventId, bankFiltered.single().eventId)
        assertEquals(1, count(providerId = "CMB"))
        assertEquals(1, summary(providerId = "CMB").matchingCount)
        assertEquals(1, list(providerId = "ALIPAY").size)

        // 搜索覆盖规范记录的 merchant / paymentMethod。
        assertEquals(1, list(search = "招商").size)
        assertEquals(1, list(search = "示例商户").size)

        // 详情仍可查看银行影子（不递归展开），并能取消。
        val walletLinks = reconciliation.observeLinks(wallet.eventId).first()
        assertEquals(1, walletLinks.size)
        assertEquals(bank.eventId, walletLinks.single().event.eventId)
        assertEquals("CMB", walletLinks.single().event.providerId)
        assertEquals(1, reconciliation.observeLinks(bank.eventId).first().size)

        reconciliation.unlink(linkId)
        assertEquals(2, list().size)
        assertEquals(2, count())
        assertEquals(0, summary().deduplicatedSourceCount)
        assertEquals("200.00", summary().currencies.single().expenseDecimal)
        assertTrue(list().none { it.fundingProviderId != null })
    }

    @Test
    fun sameAmountAndTimeAreNeverAutoConfirmed() = runBlocking {
        val first = expense("alipay-a", "100.00", occurredAt = "2026-10-04 12:00:00")
        val second = expense("alipay-b", "100.00", occurredAt = "2026-10-04 12:00:00")
        val bank = event(
            id = "cmb-1",
            provider = ProviderKey.CMB,
            direction = "OUT",
            amount = "100.00",
            status = "未知",
            occurredAt = "2026-10-04",
        )
        insert(first, second, bank)

        // 两条候选都只是建议：没有任何自动确认。
        val candidates = reconciliation.candidates(bank.eventId, LinkKind.SAME_TRANSACTION)
        assertEquals(2, candidates.size)
        assertEquals(setOf("alipay-a", "alipay-b"), candidates.map { it.event.eventId }.toSet())
        assertEquals(0, db.dao().eventLinkCount())
        assertEquals(3, list().size)
        assertEquals(3, count())
        assertEquals("300.00", summary().currencies.single().expenseDecimal)

        // 用户只确认其中一笔：另一笔仍是独立的一笔（不会链式合并）。
        reconciliation.confirm(LinkKind.SAME_TRANSACTION, first.eventId, bank.eventId)
        assertEquals(2, list().size)
        assertEquals(2, count())
        assertEquals("200.00", summary().currencies.single().expenseDecimal)
        assertEquals(1, summary().deduplicatedSourceCount)
        // 第二次配对需要另一条银行流水，不能复用已占用的那条。
        assertTrue(reconciliation.candidates(second.eventId, LinkKind.SAME_TRANSACTION).isEmpty())
    }

    @Test
    fun listLimitAppliesAfterRemovingBankShadows() = runBlocking {
        // 3 组「钱包 + 银行」，确认后常规列表只剩 3 条规范记录。
        val pairs = (1..3).map { index ->
            val wallet = expense("alipay-$index", "100.00", occurredAt = "2026-10-0$index 12:00:00")
            val bank = event(
                "cmb-$index", ProviderKey.CMB, "OUT", "100.00", status = "未知",
                occurredAt = "2026-10-0$index",
            )
            insert(wallet, bank)
            reconciliation.confirm(LinkKind.SAME_TRANSACTION, wallet.eventId, bank.eventId)
            wallet.eventId
        }
        assertEquals(3, count())
        assertEquals(3, summary().deduplicatedSourceCount)
        // limit 在去掉影子之后生效：limit = 2 就真的返回 2 条规范记录，而不是被影子占满。
        val limited = list(limit = 2)
        assertEquals(2, limited.size)
        assertTrue(limited.all { it.providerId == "ALIPAY" })
        assertEquals(3, list(limit = 10).map { it.eventId }.toSet().size)
        assertEquals(pairs.toSet(), list(limit = 10).map { it.eventId }.toSet())
        // 月份筛选也以钱包记录为准。
        assertEquals(3, list(month = "2026-10", limit = 10).size)
        assertEquals(0, list(month = "2026-11", limit = 10).size)
    }

    @Test
    fun refundProjectionHandlesLargePagesWithoutBindLimit() = runBlocking {
        // 展示上限 2000 时不能一次绑定 2000 个 ID（SQLite 上限 999），必须分批查询。
        val expenses = (1..450).map { index -> expense("bulk-$index", "10.00") }
        insert(expenses)
        val refund = refund("bulk-refund", "4.00")
        insert(refund)
        reconciliation.confirm(LinkKind.REFUND, "bulk-1", refund.eventId)

        val rows = list(limit = 500)
        assertEquals(451, rows.size)
        val parent = rows.single { it.eventId == "bulk-1" }
        assertEquals("4.00", parent.refundTotalDecimal)
        assertEquals("6.00", parent.netExpenseDecimal)
        assertEquals(
            "bulk-1",
            rows.single { it.eventId == refund.eventId }.refundParentEventId,
        )
        assertEquals("4496.00", summary().currencies.single().expenseDecimal)
        assertEquals("4.00", summary().currencies.single().refundOffsetDecimal)
    }

    // ------------------------------------------------------------- 跨月与组合

    @Test
    fun crossMonthRefundBelongsToParentMonth() = runBlocking {
        val parent = expense("out-sep", "100.00", occurredAt = "2026-09-20 10:00:00")
        val refund = refund("refund-oct", "40.00", occurredAt = "2026-10-03 09:00:00")
        insert(parent, refund)
        reconciliation.confirm(LinkKind.REFUND, parent.eventId, refund.eventId)

        val september = summary(month = "2026-09")
        assertReconciles(september)
        assertEquals(1, september.matchingCount)
        assertEquals(1, september.includedCount)
        assertEquals("60.00", september.currencies.single().expenseDecimal)
        assertEquals("40.00", september.currencies.single().refundOffsetDecimal)
        assertEquals("0.00", september.currencies.single().incomeDecimal)

        val october = summary(month = "2026-10")
        assertReconciles(october)
        assertEquals(1, october.matchingCount)
        assertEquals(0, october.includedCount)
        assertEquals(1, october.excludedReconciledCount)
        // 本期没有计入的记录：没有币种汇总行（退款不计收入，也不产生支出）。
        assertTrue(october.currencies.isEmpty())

        // 退款行仍保留在 10 月列表里，并标注所属原消费。
        val octoberRows = list(month = "2026-10")
        assertEquals(1, octoberRows.size)
        assertEquals(parent.eventId, octoberRows.single().refundParentEventId)
        assertEquals(1, count(month = "2026-10"))
    }

    @Test
    fun bankRefundPairedFirstThenMatchedOffsetsOnce() = runBlocking {
        val walletExpense = expense("alipay-out", "100.00", occurredAt = "2026-10-04 12:00:00")
        val bankExpense = event(
            id = "cmb-out",
            provider = ProviderKey.CMB,
            direction = "OUT",
            amount = "100.00",
            status = "未知",
            occurredAt = "2026-10-04",
        )
        val walletRefund = refund("alipay-refund", "100.00", occurredAt = "2026-10-06 12:00:00")
        val bankRefund = event(
            id = "cmb-refund",
            provider = ProviderKey.CMB,
            direction = "IN",
            amount = "100.00",
            status = "未知",
            occurredAt = "2026-10-06",
        )
        insert(walletExpense, bankExpense, walletRefund, bankRefund)

        // 先把退款入账与银行同向入账配对（否则退款会被算两次收入）。
        reconciliation.confirm(LinkKind.SAME_TRANSACTION, walletRefund.eventId, bankRefund.eventId)
        // 银行影子不能作为退款关联的任何一侧。
        assertRejected("资金来源") {
            reconciliation.confirm(LinkKind.REFUND, walletExpense.eventId, bankRefund.eventId)
        }
        reconciliation.confirm(LinkKind.SAME_TRANSACTION, walletExpense.eventId, bankExpense.eventId)
        reconciliation.confirm(LinkKind.REFUND, walletExpense.eventId, walletRefund.eventId)

        val after = summary()
        assertReconciles(after)
        assertEquals(2, after.matchingCount)
        assertEquals(1, after.includedCount)
        assertEquals(1, after.excludedReconciledCount)
        assertEquals(2, after.deduplicatedSourceCount)
        // 只抵扣一次：支出 0、收入 0。
        assertEquals("0.00", after.currencies.single().expenseDecimal)
        assertEquals("0.00", after.currencies.single().incomeDecimal)
        assertEquals("100.00", after.currencies.single().refundOffsetDecimal)
        assertEquals(2, list().size)
        assertEquals(3, db.dao().eventLinkCount())
    }

    // ------------------------------------------------------- 本人互转与限制

    @Test
    fun selfTransferAndLinksAreMutuallyExclusive() = runBlocking {
        val parent = expense("out-1", "100.00")
        val refund = refund("refund-1", "50.00")
        insert(parent, refund)

        // 已标 SELF：不可匹配，也没有候选。
        transactions.setSelfTransfer(refund.eventId, SelfTransferDecision.SELF)
        assertRejected("本人账户互转") {
            reconciliation.confirm(LinkKind.REFUND, parent.eventId, refund.eventId)
        }
        assertTrue(reconciliation.candidates(parent.eventId, LinkKind.REFUND).isEmpty())
        assertEquals(0, db.dao().eventLinkCount())

        // NOT_SELF / 未决定都可以匹配。
        transactions.setSelfTransfer(refund.eventId, SelfTransferDecision.NOT_SELF)
        val linkId = reconciliation.confirm(LinkKind.REFUND, parent.eventId, refund.eventId)

        // 已有关联：不能改成 SELF，提示先取消关联。
        assertRejected("请先取消关联") {
            transactions.setSelfTransfer(parent.eventId, SelfTransferDecision.SELF)
        }
        assertNull(db.dao().eventTransfer(parent.eventId))

        // 取消关联后可以标 SELF。
        reconciliation.unlink(linkId)
        transactions.setSelfTransfer(parent.eventId, SelfTransferDecision.SELF)
        assertEquals(SelfTransferDecision.SELF.name, db.dao().eventTransfer(parent.eventId)!!.decision)
    }

    @Test
    fun sameTransactionAndRefundRestrictionsAreEnforced() = runBlocking {
        val walletA = expense("alipay-a", "100.00", occurredAt = "2026-10-04 12:00:00")
        val bankA = event(
            "cmb-a", ProviderKey.CMB, "OUT", "100.00", status = "未知",
            occurredAt = "2026-10-04",
        )
        val walletB = expense("alipay-b", "100.00", occurredAt = "2026-10-05 12:00:00")
        val bankB = event(
            "cmb-b", ProviderKey.CMB, "OUT", "100.00", status = "未知",
            occurredAt = "2026-10-05",
        )
        val refundForA = refund("alipay-refund-a", "100.00", occurredAt = "2026-10-06 12:00:00")
        insert(walletA, bankA, walletB, bankB, refundForA)

        reconciliation.confirm(LinkKind.SAME_TRANSACTION, walletA.eventId, bankA.eventId)

        // 不得链式：bankA 已参与配对，不能再和 walletB 配对。
        assertRejected("已参与其他") {
            reconciliation.confirm(LinkKind.SAME_TRANSACTION, walletB.eventId, bankA.eventId)
        }
        // 主记录必须是钱包记录。
        assertRejected("必须是支付宝/微信") {
            reconciliation.confirm(LinkKind.SAME_TRANSACTION, bankB.eventId, walletB.eventId)
        }
        // 金额/方向必须完全一致。
        val bankOther = event("cmb-other", ProviderKey.CMB, "OUT", "99.00", status = "未知")
        val bankIn = event("cmb-in", ProviderKey.CMB, "IN", "100.00", status = "未知")
        insert(bankOther, bankIn)
        assertRejected("金额不同") {
            reconciliation.confirm(LinkKind.SAME_TRANSACTION, walletB.eventId, bankOther.eventId)
        }
        assertRejected("方向不同") {
            reconciliation.confirm(LinkKind.SAME_TRANSACTION, walletB.eventId, bankIn.eventId)
        }
        // 银行流水不能作为退款关联的一侧。
        assertRejected("资金来源") {
            reconciliation.confirm(LinkKind.REFUND, bankA.eventId, refundForA.eventId)
        }
        // 同一 canonical 钱包消费可以同时拥有退款关系。
        reconciliation.confirm(LinkKind.REFUND, walletA.eventId, refundForA.eventId)
        assertEquals(2, db.dao().eventLinkCount())
        val after = summary()
        assertReconciles(after)
        assertEquals(1, after.deduplicatedSourceCount)
        assertEquals(1, after.excludedReconciledCount)
        val rows = list()
        // 已抵扣退款不再计收入，原消费按净支出 0.00 显示。
        assertEquals(walletA.eventId, rows.single { it.eventId == refundForA.eventId }.refundParentEventId)
        assertEquals("0.00", rows.single { it.eventId == walletA.eventId }.netExpenseDecimal)
        assertEquals("100.00", rows.single { it.eventId == walletA.eventId }.refundTotalDecimal)
    }

    // --------------------------------------------------------------- 候选质量

    @Test
    fun candidatesOnlyShowRealEvidenceWithinWindows() = runBlocking {
        val parent = expense("out-1", "100.00", occurredAt = "2026-10-04 12:00:00")
        val okRefund = refund("refund-ok", "40.00", occurredAt = "2026-10-06 12:00:00")
        val tooLate = refund("refund-late", "40.00", occurredAt = "2027-11-05 12:00:00")
        val otherExpense = expense("out-small", "30.00", occurredAt = "2026-10-06 12:00:00")
        val usedRefund = refund("refund-used", "30.00", occurredAt = "2026-10-06 12:00:00")
        val otherParent = expense("out-other", "100.00", occurredAt = "2026-09-01 12:00:00")
        insert(parent, okRefund, tooLate, otherExpense, usedRefund, otherParent)
        reconciliation.confirm(LinkKind.REFUND, otherParent.eventId, usedRefund.eventId)

        val candidates = reconciliation.candidates(parent.eventId, LinkKind.REFUND)
        assertEquals(listOf("refund-ok"), candidates.map { it.event.eventId })
        val reasons = candidates.single().reasons
        assertTrue("候选应说明金额依据：$reasons", reasons.any { it.contains("金额") })
        assertTrue("候选不应给概率：$reasons", reasons.none { it.contains("%") || it.contains("很可能") })
        assertEquals("ALIPAY", candidates.single().event.providerId)

        // 搜索不到真实线索时返回空，不会硬凑候选。
        assertTrue(reconciliation.candidates(parent.eventId, LinkKind.REFUND, search = "不存在的商户").isEmpty())
        // 候选上限生效。
        assertEquals(1, reconciliation.candidates(parent.eventId, LinkKind.REFUND, limit = 1).size)

        // 反向：从退款找原消费；金额不足（30.00 < 40.00）与跨币种不会出现。
        val reverse = reconciliation.candidates(okRefund.eventId, LinkKind.REFUND)
        assertTrue(reverse.any { it.event.eventId == "out-1" })
        assertTrue(
            "金额不足的消费不能成为候选：${reverse.map { it.event.eventId }}",
            reverse.none { it.event.eventId == "out-small" },
        )
    }

    // ----------------------------------------------------- 重导 / 重开库保留

    @Test
    fun linksAndManualCategorySurviveReimportAndReopen() = runBlocking {
        val name = "v05-recon-${System.nanoTime()}.db"
        val sourceDirectory = java.io.File(context.cacheDir, "v05-recon-${System.nanoTime()}").apply { mkdirs() }
        var linkId = ""
        var parentEventId = ""
        val fileDb = FinanceDatabase.open(context, name)
        try {
            val importer = com.relos.personalfinance.importer.ImportRepository(fileDb, sourceDirectory) {
                1_700_000_000_000L
            }
            val prepared = importer.prepare(
                ProviderKey.WECHAT,
                com.relos.personalfinance.importer.StatementInput("v05.csv", wechatCsv()),
            ) as com.relos.personalfinance.importer.PrepareOutcome.Ready
            assertTrue(
                importer.confirm(prepared.preview.attemptId) is
                    com.relos.personalfinance.importer.ConfirmOutcome.Committed,
            )
            val fileTransactions = TransactionRepository(fileDb)
            val fileReconciliation = ReconciliationRepository(fileDb)
            val rows = fileTransactions.observeTransactions(null, null, null, "", 50).first()
            assertEquals(2, rows.size)
            val parent = rows.single { it.direction == "OUT" }
            val refund = rows.single { it.direction == "IN" }
            parentEventId = parent.eventId
            linkId = fileReconciliation.confirm(LinkKind.REFUND, parent.eventId, refund.eventId)
            fileTransactions.setCategory(parent.eventId, TransactionCategory.FOOD)

            // 重导同一份文件：不重复、不删关联、不改手动分类。
            val again = importer.prepare(
                ProviderKey.WECHAT,
                com.relos.personalfinance.importer.StatementInput("v05.csv", wechatCsv()),
            ) as com.relos.personalfinance.importer.PrepareOutcome.Ready
            importer.confirm(again.preview.attemptId)
            assertEquals(2, fileDb.dao().eventCount())
            assertEquals(1, fileDb.dao().eventLinkCount())
            assertEquals(
                TransactionCategory.FOOD.name,
                fileTransactions.observeTransactions(null, null, null, "", 50).first()
                    .single { it.eventId == parentEventId }.effectiveCategory,
            )
        } finally {
            fileDb.close()
        }

        // 重开数据库（进程重启等价）：关联、净支出、手动分类都还在。
        val reopened = FinanceDatabase.open(context, name)
        try {
            assertEquals(1, reopened.dao().eventLinkCount())
            assertEquals(linkId, reopened.dao().eventLink(linkId)?.linkId)
            val reopenedTransactions = TransactionRepository(reopened)
            val rows = reopenedTransactions.observeTransactions(null, null, null, "", 50).first()
            assertEquals(2, rows.size)
            val parent = rows.single { it.eventId == parentEventId }
            assertEquals(TransactionCategory.FOOD.name, parent.effectiveCategory)
            assertEquals("50.00", parent.refundTotalDecimal)
            assertEquals("50.00", parent.netExpenseDecimal)
            assertEquals(
                parentEventId,
                rows.single { it.direction == "IN" }.refundParentEventId,
            )
            val summary = reopenedTransactions.observeSummary(null, null, null, "", false).first()
            assertEquals(1, summary.includedCount)
            assertEquals(1, summary.excludedReconciledCount)
            assertEquals("50.00", summary.currencies.single().expenseDecimal)
            assertEquals("0.00", summary.currencies.single().incomeDecimal)
        } finally {
            reopened.close()
            sourceDirectory.deleteRecursively()
            java.io.File(context.getDatabasePath(name).absolutePath).delete()
        }
    }

    private fun wechatCsv(): ByteArray {
        val header = "交易时间,交易类型,交易对方,商品,收/支,金额(元),支付方式,当前状态,交易单号,备注"
        return buildString {
            appendLine(header)
            appendLine("2026-10-04 12:00:00,商户消费,示例商户,,支出,100.00,零钱,支付成功,wx-v05-out,")
            appendLine("2026-10-06 12:00:00,退款,示例商户,,收入,50.00,零钱,退款成功,wx-v05-refund,")
        }.trimEnd().toByteArray()
    }

    // ----------------------------------------------------------------- 辅助

    private fun expense(
        id: String,
        amount: String,
        currency: String = "CNY",
        status: String = "支付成功",
        eventType: String = "TRANSACTION",
        occurredAt: String = "2026-10-04 12:00:00",
        provider: ProviderKey = ProviderKey.ALIPAY,
    ) = event(
        id = id,
        provider = provider,
        direction = "OUT",
        amount = amount,
        currency = currency,
        status = status,
        eventType = eventType,
        occurredAt = occurredAt,
        merchant = "示例商户",
    )

    private fun refund(
        id: String,
        amount: String,
        currency: String = "CNY",
        status: String = "退款成功",
        occurredAt: String = "2026-10-05 12:00:00",
    ) = event(
        id = id,
        provider = ProviderKey.ALIPAY,
        direction = "IN",
        amount = amount,
        currency = currency,
        status = status,
        eventType = "REFUND",
        occurredAt = occurredAt,
        merchant = "示例商户",
    )

    private fun event(
        id: String,
        provider: ProviderKey,
        direction: String,
        amount: String,
        currency: String = "CNY",
        status: String = "支付成功",
        eventType: String = "TRANSACTION",
        occurredAt: String = "2026-10-04 12:00:00",
        merchant: String = "",
        paymentMethod: String = "",
        nativeId: String? = null,
        quality: DataQuality = DataQuality.AUTHORITATIVE_UNRECONCILED,
    ) = NormalizedEventEntity(
        eventId = id,
        providerId = provider.name,
        accountId = "default-${provider.name.lowercase()}",
        nativeId = nativeId,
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
        paymentMethod = paymentMethod,
        transactionType = if (eventType == "REFUND") "退款" else "商户消费",
        suggestedCategory = TransactionCategory.UNCATEGORIZED.name,
        categoryOrigin = CategoryOrigin.NONE,
    )

    private fun insert(vararg events: NormalizedEventEntity) = runBlocking {
        db.dao().insertEvents(events.toList())
    }

    private fun insert(events: List<NormalizedEventEntity>) = runBlocking {
        db.dao().insertEvents(events)
    }

    private suspend fun list(
        providerId: String? = null,
        categoryId: String? = null,
        month: String? = null,
        search: String = "",
        limit: Int = 500,
    ): List<EventWithProvenance> =
        transactions.observeTransactions(providerId, categoryId, month, search, limit).first()

    private suspend fun count(
        providerId: String? = null,
        categoryId: String? = null,
        month: String? = null,
        search: String = "",
    ): Int = transactions.observeMatchingCount(providerId, categoryId, month, search).first()

    private suspend fun summary(
        excludeSelfTransfers: Boolean = false,
        providerId: String? = null,
        categoryId: String? = null,
        month: String? = null,
        search: String = "",
    ): TransactionSummary =
        transactions.observeSummary(providerId, categoryId, month, search, excludeSelfTransfers).first()

    private fun assertReconciles(summary: TransactionSummary) {
        assertEquals(
            "计数恒等式：${summary}",
            summary.matchingCount,
            summary.includedCount + summary.excludedSelfTransferCount +
                summary.excludedUncertainCount + summary.excludedReconciledCount +
                summary.excludedCapitalTransferCount + summary.pendingRefundCount,
        )
        assertTrue("影子计数不进恒等式", summary.deduplicatedSourceCount >= 0)
    }

    private inline fun assertRejected(expectedMessagePart: String, block: () -> Unit) {
        try {
            block()
            fail("应当拒绝：$expectedMessagePart")
        } catch (error: ReconciliationException) {
            assertTrue(
                "错误提示应包含「$expectedMessagePart」，实际：${error.message}",
                error.message.orEmpty().contains(expectedMessagePart),
            )
        }
    }
}
