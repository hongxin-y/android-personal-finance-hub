package com.relos.personalfinance

import android.app.Application
import com.relos.personalfinance.data.CategoryOrigin
import com.relos.personalfinance.data.DataQuality
import com.relos.personalfinance.data.EventLinkEntity
import com.relos.personalfinance.data.EventTransferEntity
import com.relos.personalfinance.data.EventWithProvenance
import com.relos.personalfinance.data.FinanceDatabase
import com.relos.personalfinance.data.LinkKind
import com.relos.personalfinance.data.NormalizedEventEntity
import com.relos.personalfinance.data.ProviderKey
import com.relos.personalfinance.data.ReconciliationRepository
import com.relos.personalfinance.data.SameTransactionReview
import com.relos.personalfinance.data.SameTransactionAutoMatchRule
import com.relos.personalfinance.data.SelfTransferDecision
import com.relos.personalfinance.data.SourceSemantics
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
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.File

/**
 * v0.7 跨来源自动匹配验收：支付宝/微信钱包记录 ↔ 招商银行扣款。
 *
 * 覆盖用户澄清的硬条件：
 * - 商户显示名可以不同，**商户名相等不是硬条件**；
 * - 来源角色固定（钱包 primary / 招行 secondary）、同币种、金额完全一致、时间窗、
 *   方向一致、支付语义一致；
 * - 只有双向唯一的候选才自动写入；多个招行候选或一笔招行流水对应多笔钱包记录时
 *   **保留未匹配**；
 * - 自动匹配可取消，取消后恢复两条原始记录；不删除/改写任何原始字段。
 *
 * 全部是虚构合成数据，不对应真实账单或银行接口。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class V07SameTransactionAutoMatchTest {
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

    // ------------------------------------------------------------ 唯一配对

    @Test
    fun uniquePairWithDifferentMerchantNamesIsMatchedOnceAndCountedOnce() = runBlocking {
        val wallet = wallet("wallet-1", merchant = "演示咖啡店（虚构）")
        val bank = bank("bank-1", merchant = "支付宝（虚构渠道名）")
        insert(wallet, bank)

        val result = reconciliation.autoMatchSameTransactions()

        assertEquals(1, result.matchedPairs)
        assertEquals(0, result.ambiguousWallets)
        assertEquals(0, result.unmatchedWallets)
        // 幂等：再跑一次不会重复写入。
        assertEquals(0, reconciliation.autoMatchSameTransactions().matchedPairs)

        val rows = list()
        assertEquals(1, rows.size)
        assertEquals(wallet.eventId, rows.single().eventId)
        assertEquals("CMB", rows.single().fundingProviderId)
        assertEquals(bank.eventId, rows.single().fundingEventId)
        val summary = summary()
        assertEquals(1, summary.matchingCount)
        assertEquals(1, summary.includedCount)
        assertEquals("100.00", summary.currencies.single().expenseDecimal)
        assertEquals(1, summary.deduplicatedSourceCount)

        val review = reconciliation.sameTransactionReview()
        assertEquals(1, review.pairs.size)
        assertEquals(wallet.eventId, review.pairs.single().wallet.eventId)
        assertEquals(bank.eventId, review.pairs.single().bank.eventId)
        assertTrue(review.pairs.single().reasons.isNotEmpty())
        assertTrue(review.ambiguous.isEmpty())

        // 组合来源标签由钱包 + 招行组成。
        assertEquals("支付宝*招商银行", TransactionPresentation.sourceLabel(rows.single()))
    }

    @Test
    fun wechatWalletAndBankWithDifferentMerchantNamesShowCombinedLabelAndCountOnce() = runBlocking {
        // 钱包商户是店铺名，招行交易对方是「财付通」渠道名：商户名不同不影响判定。
        val wallet = wallet(
            "wallet-wechat",
            merchant = "演示面馆（虚构）",
            paymentMethod = "招商银行储蓄卡(9805)",
            provider = ProviderKey.WECHAT,
            occurredAt = "2026-10-09 12:00:00",
        )
        val bank = bank(
            "bank-wechat",
            merchant = "财付通（虚构渠道名）",
            transactionType = "微信支付 招商银行储蓄卡9805",
            occurredAt = "2026-10-09",
        )
        insert(wallet, bank)

        val result = reconciliation.autoMatchSameTransactions()

        assertEquals(1, result.matchedPairs)
        val rows = list()
        assertEquals(1, rows.size)
        assertEquals("微信*招商银行", TransactionPresentation.sourceLabel(rows.single()))
        val summary = summary()
        assertEquals("100.00", summary.currencies.single().expenseDecimal)
        assertEquals(1, summary.deduplicatedSourceCount)
        assertEquals(0, reconciliation.autoMatchSameTransactions().matchedPairs)
    }

    @Test
    fun refundInflowPairIsMatchedBySameDirection() = runBlocking {
        val wallet = event(
            id = "wallet-refund",
            provider = ProviderKey.ALIPAY,
            direction = "IN",
            amount = "80.00",
            status = "退款成功",
            eventType = "REFUND",
            occurredAt = "2026-10-05 13:51:00",
            merchant = "演示退款商店（虚构）",
            paymentMethod = "招商银行储蓄卡(9805)",
            transactionType = "退款",
        )
        val bank = bank(
            id = "bank-refund",
            amount = "80.00",
            direction = "IN",
            occurredAt = "2026-10-05",
            merchant = "演示退款商店（虚构）",
            transactionType = "支付宝退款 招商银行储蓄卡9805",
        )
        insert(wallet, bank)

        val result = reconciliation.autoMatchSameTransactions()
        assertEquals(1, result.matchedPairs)
        val rows = list()
        assertEquals(1, rows.size)
        assertEquals(wallet.eventId, rows.single().eventId)
        assertEquals("CMB", rows.single().fundingProviderId)
        // 退款入账只计一次，不因为招行同向入账重复计收入。
        assertEquals("0.00", summary().currencies.singleOrNull()?.incomeDecimal ?: "0.00")
    }

    @Test
    fun fullyRefundedWalletPaymentStillMatchesPostedBankPayment() = runBlocking {
        // 订单当前状态是“已全额退款”，但这行仍是原始 OUT 付款事实；银行扣款是
        // 独立的入账证据。候选与手动确认必须采用同一套付款事实规则。
        val wallet = wallet(
            "wallet-fully-refunded",
            status = "已全额退款",
            paymentMethod = "招商银行信用卡(4995)",
        )
        val bank = bank(
            "bank-fully-refunded",
            transactionType = "支付宝支付 招商银行信用卡4995",
        )
        insert(wallet, bank)

        assertEquals(1, reconciliation.autoMatchSameTransactions().matchedPairs)
        assertEquals(1, db.dao().eventLinkCount())
    }

    @Test
    fun explicitDifferentCardTailsAreHardConflictEvenWhenBankBrandMatches() = runBlocking {
        val wallet = wallet(
            "wallet-card-4995",
            paymentMethod = "招商银行信用卡(4995)",
        )
        val bank = bank(
            "bank-card-3336",
            transactionType = "支付宝支付 招商银行信用卡3336",
        )
        insert(wallet, bank)

        val result = reconciliation.autoMatchSameTransactions()
        assertEquals(0, result.matchedPairs)
        assertEquals(1, result.unmatchedWallets)
        assertEquals(0, db.dao().eventLinkCount())
    }

    // -------------------------------------------------------- 候选不唯一

    @Test
    fun multipleBankCandidatesRemainUnmatched() = runBlocking {
        val wallet = wallet("wallet-1")
        val bankA = bank("bank-a")
        val bankB = bank("bank-b", occurredAt = "2026-10-04", merchant = "另一个招行候选（虚构）")
        insert(wallet, bankA, bankB)

        val result = reconciliation.autoMatchSameTransactions()

        assertEquals(0, result.matchedPairs)
        assertEquals(1, result.ambiguousWallets)
        assertEquals(2, result.ambiguousCandidates)
        assertEquals(0, db.dao().eventLinkCount())

        val rows = list()
        assertEquals(3, rows.size)
        assertEquals("300.00", summary().currencies.single().expenseDecimal)

        val review = reconciliation.sameTransactionReview()
        assertTrue(review.pairs.isEmpty())
        assertEquals(1, review.ambiguous.size)
        assertEquals(wallet.eventId, review.ambiguous.single().wallet.eventId)
        assertEquals(2, review.ambiguous.single().candidates.size)
        assertTrue(review.ambiguous.single().reason.contains("无法唯一确定"))
    }

    @Test
    fun stableNearestRuleResolvesSameDayDateOnlyTie() = runBlocking {
        val wallet = wallet("wallet-stable")
        val bankA = bank("bank-a")
        val bankB = bank("bank-b", merchant = "另一个招行候选（虚构）")
        insert(wallet, bankA, bankB)

        val review = reconciliation.sameTransactionReview(
            rule = SameTransactionAutoMatchRule.SOURCE_AMOUNT_NEAREST_STABLE,
        )
        assertEquals(1, review.pending.size)
        assertTrue(review.ambiguous.isEmpty())

        val result = reconciliation.autoMatchSameTransactions(
            rule = SameTransactionAutoMatchRule.SOURCE_AMOUNT_NEAREST_STABLE,
        )
        assertEquals(1, result.matchedPairs)
        assertEquals(1, db.dao().eventLinkCount())
        assertEquals(1, reconciliation.sameTransactionReview().pairs.size)
    }

    @Test
    fun stableNearestRuleUsesGlobalOneToOneAssignment() = runBlocking {
        val walletA = wallet("wallet-stable-a")
        val walletB = wallet("wallet-stable-b")
        val bankA = bank("bank-stable-a")
        val bankB = bank("bank-stable-b", merchant = "另一个招行候选（虚构）")
        insert(walletA, walletB, bankA, bankB)

        val result = reconciliation.autoMatchSameTransactions(
            rule = SameTransactionAutoMatchRule.SOURCE_AMOUNT_NEAREST_STABLE,
        )
        assertEquals(2, result.matchedPairs)
        assertEquals(2, db.dao().eventLinkCount())
        assertEquals(2, reconciliation.sameTransactionReview().pairs.size)
    }

    @Test
    fun oneBankSharedByTwoWalletsRemainsUnmatched() = runBlocking {
        val walletA = wallet("wallet-a", occurredAt = "2026-10-04 12:00:00")
        val walletB = wallet("wallet-b", occurredAt = "2026-10-04 18:00:00")
        val bank = bank("bank-1")
        insert(walletA, walletB, bank)

        val result = reconciliation.autoMatchSameTransactions()

        assertEquals(0, result.matchedPairs)
        assertEquals(2, result.ambiguousWallets)
        assertEquals(0, db.dao().eventLinkCount())
        assertEquals(3, list().size)
        assertEquals("300.00", summary().currencies.single().expenseDecimal)

        val review = reconciliation.sameTransactionReview()
        assertEquals(2, review.ambiguous.size)
        assertTrue(review.ambiguous.all { it.competingWalletCount == 2 })
        assertTrue(review.ambiguous.all { it.reason.contains("同时匹配 2 笔钱包记录") })
    }

    // ------------------------------------------------------ 支付语义冲突

    @Test
    fun walletPaidFromBalanceIsNotMatchedToBankDeduction() = runBlocking {
        val wallet = wallet("wallet-1", paymentMethod = "余额")
        val bank = bank("bank-1")
        insert(wallet, bank)

        val result = reconciliation.autoMatchSameTransactions()

        assertEquals(0, result.matchedPairs)
        assertEquals(1, result.unmatchedWallets)
        assertEquals(0, db.dao().eventLinkCount())
        assertEquals(2, list().size)
    }

    @Test
    fun walletPaidWithAnotherBankIsNotMatched() = runBlocking {
        val wallet = wallet("wallet-1", paymentMethod = "工商银行储蓄卡(1111)")
        val bank = bank("bank-1")
        insert(wallet, bank)

        val result = reconciliation.autoMatchSameTransactions()
        assertEquals(0, result.matchedPairs)
        assertEquals(0, db.dao().eventLinkCount())
    }

    @Test
    fun walletBrandMismatchIsNotMatched() = runBlocking {
        val wallet = wallet(
            "wallet-1",
            provider = ProviderKey.WECHAT,
            paymentMethod = "招商银行储蓄卡(9805)",
        )
        // 招行摘要明确写支付宝，而钱包是微信：不是同一次钱包扣款。
        val bank = bank("bank-1", transactionType = "支付宝支付 招商银行储蓄卡9805")
        insert(wallet, bank)

        val result = reconciliation.autoMatchSameTransactions()
        assertEquals(0, result.matchedPairs)
        assertEquals(0, db.dao().eventLinkCount())
    }

    @Test
    fun unknownPaymentSemanticsIsNotAutoMatched() = runBlocking {
        val wallet = wallet("wallet-1", paymentMethod = "")
        val bank = bank("bank-1", transactionType = "消费")
        insert(wallet, bank)

        val result = reconciliation.autoMatchSameTransactions()
        assertEquals(0, result.matchedPairs)
        assertEquals(1, result.unmatchedWallets)
        assertEquals(0, db.dao().eventLinkCount())
        // 只读候选投影不会把「没有支付语义」的配对当成待核对候选。
        val review = reconciliation.sameTransactionReview()
        assertTrue(review.ambiguous.isEmpty())
        // 未匹配的钱包记录在整理页单独成列（不是只给一个数字）。
        assertEquals(1, review.unmatchedWalletCount)
        assertEquals(wallet.eventId, review.unmatchedWallets.single().eventId)
    }

    @Test
    fun unmatchedWalletListOnlyContainsRecordsWithoutAnyCandidate() = runBlocking {
        val matchedWallet = wallet("wallet-1", merchant = "演示咖啡店（虚构）")
        val matchedBank = bank("bank-1", merchant = "财付通（虚构渠道名）")
        val unmatchedWallet = wallet("wallet-2", merchant = "无招行候选的商店（虚构）", amount = "42.00")
        insert(matchedWallet, matchedBank, unmatchedWallet)

        assertEquals(1, reconciliation.autoMatchSameTransactions().matchedPairs)

        val review = reconciliation.sameTransactionReview()
        assertEquals(1, review.pairs.size)
        assertEquals(1, review.unmatchedWalletCount)
        assertEquals(unmatchedWallet.eventId, review.unmatchedWallets.single().eventId)
        assertTrue(review.unmatchedWallets.none { it.eventId == matchedWallet.eventId })
    }

    @Test
    fun bankMerchantChannelNameCanProveWalletSourceButStoreNamesDoNot() = runBlocking {
        // 招行摘要只写「消费」，但交易对方整段就是「支付宝」：可作为渠道线索。
        val wallet = wallet("wallet-channel", paymentMethod = "")
        val bank = bank("bank-channel", merchant = "支付宝", transactionType = "消费")
        insert(wallet, bank)
        assertEquals(1, reconciliation.autoMatchSameTransactions().matchedPairs)

        // 交易对方是「微信读书」这类店铺名，不能当成微信支付渠道证据。
        val storeWallet = wallet("wallet-store", paymentMethod = "", occurredAt = "2026-10-06 12:00:00")
        val storeBank = bank(
            "bank-store",
            amount = "66.00",
            occurredAt = "2026-10-06",
            merchant = "微信读书",
            transactionType = "消费",
        )
        insert(storeWallet, storeBank)
        assertEquals(0, reconciliation.autoMatchSameTransactions().matchedPairs)
    }

    // ---------------------------------------------- 金额/币种/方向/时间窗

    @Test
    fun amountCurrencyDirectionAndWindowMustAllMatch() = runBlocking {
        // 金额数值相同（100 与 100.00）可以匹配。
        val walletSame = wallet("wallet-same", amount = "100", occurredAt = "2026-10-04 12:00:00")
        val bankSame = bank("bank-same", amount = "100.00")
        insert(walletSame, bankSame)
        assertEquals(1, reconciliation.autoMatchSameTransactions().matchedPairs)

        // 金额不同、币种不同、方向不同、超过 7 天：都不匹配。
        val walletUsd = wallet("wallet-usd", amount = "20.00", currency = "USD")
        val bankCny = bank("bank-cny", amount = "20.00", currency = "CNY")
        val walletIn = wallet("wallet-in", amount = "30.00", direction = "IN", status = "退款成功", eventType = "REFUND")
        val bankOut = bank("bank-out", amount = "30.00", direction = "OUT")
        val walletOld = wallet("wallet-old", amount = "40.00", occurredAt = "2026-10-01 12:00:00")
        val bankNew = bank("bank-new", amount = "40.00", occurredAt = "2026-10-09")
        val walletDiff = wallet("wallet-diff", amount = "50.00")
        val bankDiff = bank("bank-diff", amount = "50.01")
        insert(walletUsd, bankCny, walletIn, bankOut, walletOld, bankNew, walletDiff, bankDiff)

        val result = reconciliation.autoMatchSameTransactions()
        assertEquals(0, result.matchedPairs)
        assertEquals(1, db.dao().eventLinkCount())
        assertEquals(
            setOf(walletSame.eventId),
            list().filter { it.fundingProviderId != null }.map { it.eventId }.toSet(),
        )
    }

    // ------------------------------------------------------ 占用与取消

    @Test
    fun selfTransferAndRefundLinkedBankAreSkipped() = runBlocking {
        val wallet = wallet("wallet-1")
        val bank = bank("bank-1")
        insert(wallet, bank)
        db.dao().upsertEventTransfer(
            EventTransferEntity(wallet.eventId, SelfTransferDecision.SELF.name, 1L),
        )

        assertEquals(0, reconciliation.autoMatchSameTransactions().matchedPairs)

        // 取消 SELF 后，把招行流水先用于退款关联，也不能再自动作为资金来源。
        db.dao().deleteEventTransfer(wallet.eventId)
        val refund = event(
            id = "wallet-refund",
            provider = ProviderKey.ALIPAY,
            direction = "IN",
            amount = "100.00",
            status = "退款成功",
            eventType = "REFUND",
            occurredAt = "2026-10-05 12:00:00",
            merchant = "演示咖啡店（虚构）",
            paymentMethod = "招商银行储蓄卡(9805)",
            transactionType = "退款",
        )
        insert(refund)
        reconciliation.confirm(LinkKind.REFUND, wallet.eventId, refund.eventId)
        // 招行流水已作为退款的一侧（这里手工写入等价关联，验证自动匹配会跳过）。
        db.dao().insertEventLink(
            EventLinkEntity(
                linkId = "manual-refund-bank",
                kind = LinkKind.REFUND.name,
                primaryEventId = refund.eventId,
                secondaryEventId = bank.eventId,
                createdAtEpochMs = 2L,
            ),
        )

        assertEquals(0, reconciliation.autoMatchSameTransactions().matchedPairs)
    }

    @Test
    fun autoMatchCanBeUndoneAndRestoresOriginalRows() = runBlocking {
        val wallet = wallet("wallet-1")
        val bank = bank("bank-1")
        insert(wallet, bank)

        assertEquals(1, reconciliation.autoMatchSameTransactions().matchedPairs)
        val linkId = db.dao().allEventLinks().single().linkId
        assertEquals(1, list().size)

        reconciliation.unlink(linkId)

        assertEquals(2, list().size)
        assertEquals("200.00", summary().currencies.single().expenseDecimal)
        assertEquals(0, summary().deduplicatedSourceCount)
        // 取消后回到「候选唯一但尚未匹配」，由用户决定是否重新确认。
        val pending = reconciliation.sameTransactionReview().pending
        assertEquals(1, pending.size)
        assertEquals(wallet.eventId, pending.single().wallet.eventId)
        assertEquals(bank.eventId, pending.single().bank.eventId)
        // 原始字段一条都没有被改写。
        val walletRow = db.dao().eventById(wallet.eventId)
        assertNotNull(walletRow)
        assertEquals("100.00", walletRow!!.amountDecimal)
        assertEquals("招商银行储蓄卡(9805)", walletRow.paymentMethod)
    }

    @Test
    fun documentScopedAutoMatchDoesNotResurrectOldPairs() = runBlocking {
        val wallet = wallet("wallet-old", documentId = "doc-old")
        val bank = bank("bank-old", documentId = "doc-old")
        val unrelated = bank("bank-new", amount = "77.00", documentId = "doc-new")
        insert(wallet, bank, unrelated)

        // 只匹配本次新文档：旧的钱包/招行对不会被写回。
        val scoped = reconciliation.autoMatchSameTransactions(documentId = "doc-new")
        assertEquals(0, scoped.matchedPairs)
        assertEquals(0, db.dao().eventLinkCount())

        // 显式全量自动匹配（整理页按钮）才会处理旧记录。
        assertEquals(1, reconciliation.autoMatchSameTransactions().matchedPairs)
    }

    @Test
    fun demoReconciliationFixturesAutoMatchAndReviewShowsPairs() = runBlocking {
        val sourceDirectory = File(context.cacheDir, "v07-demo-${System.nanoTime()}").apply { mkdirs() }
        try {
            val importer = ImportRepository(db, sourceDirectory) { 1L }
            fun import(provider: ProviderKey, name: String, csv: String) = runBlocking {
                val bytes = csv.toByteArray(Charsets.UTF_8)
                val ready = importer.prepare(provider, StatementInput(name, bytes)) as PrepareOutcome.Ready
                assertTrue(importer.confirm(ready.preview.attemptId) is ConfirmOutcome.Committed)
            }
            import(ProviderKey.ALIPAY, "alipay_demo_reconciliation.csv", ALIPAY_RECONCILIATION_CSV)
            import(ProviderKey.CMB, "cmb_demo_reconciliation.csv", CMB_RECONCILIATION_CSV)

            val result = reconciliation.autoMatchSameTransactions()
            assertEquals(2, result.matchedPairs)
            val review = reconciliation.sameTransactionReview()
            assertEquals(2, review.pairs.size)
            assertEquals(
                setOf("DEMO-RECON-P1", "DEMO-RECON-R1"),
                review.pairs.map { it.wallet.nativeId }.toSet(),
            )
        } finally {
            sourceDirectory.deleteRecursively()
        }
    }

    // ------------------------------------------------------------- helpers

    private fun wallet(
        id: String,
        amount: String = "100.00",
        currency: String = "CNY",
        direction: String = "OUT",
        status: String = "交易成功",
        eventType: String = "TRANSACTION",
        occurredAt: String = "2026-10-04 12:00:00",
        merchant: String = "演示咖啡店（虚构）",
        paymentMethod: String = "招商银行储蓄卡(9805)",
        provider: ProviderKey = ProviderKey.ALIPAY,
        documentId: String? = null,
    ) = event(
        id = id,
        provider = provider,
        direction = direction,
        amount = amount,
        currency = currency,
        status = status,
        eventType = eventType,
        occurredAt = occurredAt,
        merchant = merchant,
        paymentMethod = paymentMethod,
        transactionType = if (eventType == "REFUND") "退款" else "购物",
        documentId = documentId,
    )

    private fun bank(
        id: String,
        amount: String = "100.00",
        currency: String = "CNY",
        direction: String = "OUT",
        occurredAt: String = "2026-10-04",
        merchant: String = "招行流水交易对方（虚构）",
        transactionType: String = "支付宝支付 招商银行储蓄卡9805",
        documentId: String? = null,
    ) = event(
        id = id,
        provider = ProviderKey.CMB,
        direction = direction,
        amount = amount,
        currency = currency,
        status = "未知",
        eventType = "TRANSACTION",
        occurredAt = occurredAt,
        merchant = merchant,
        paymentMethod = "",
        transactionType = transactionType,
        documentId = documentId,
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
        transactionType: String = "",
        documentId: String? = null,
        quality: DataQuality = DataQuality.AUTHORITATIVE_UNRECONCILED,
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
        documentId = documentId,
        merchant = merchant,
        paymentMethod = paymentMethod,
        transactionType = transactionType,
        suggestedCategory = TransactionCategory.UNCATEGORIZED.name,
        categoryOrigin = CategoryOrigin.NONE,
    )

    private fun insert(vararg events: NormalizedEventEntity) = runBlocking {
        db.dao().insertEvents(events.toList())
    }

    private suspend fun list(): List<EventWithProvenance> =
        transactions.observeTransactions(null, null, null, "", 500).first()

    private suspend fun summary(): TransactionSummary =
        transactions.observeSummary(null, null, null, "", false).first()

    private companion object {
        // v0.13.18：原 `app/src/debug/assets/demo/` 随演示模式一并删除，样例改为内联。
        const val ALIPAY_RECONCILIATION_CSV = """支付宝虚构演示账单：仅用于退款与跨平台关联测试
交易时间,交易分类,交易对方,商品说明,金额,收/支,交易状态,交易订单号,支付方式,备注
2026-10-04 13:15:00,购物,演示退款商店（虚构）,演示商品全额退货,80.00,支出,交易成功,DEMO-RECON-P1,招商银行储蓄卡(9805),虚构消费；可关联招行80元扣款
2026-10-05 13:51:00,退款,演示退款商店（虚构）,演示商品退款,80.00,收入,退款成功,DEMO-RECON-R1,招商银行储蓄卡(9805),虚构退款；可匹配10月4日80元消费
2026-10-03 10:00:00,购物,演示部分退款商店（虚构）,演示商品部分退货,100.00,支出,交易成功,DEMO-RECON-P2,余额,虚构消费
2026-10-04 10:00:00,退款,演示部分退款商店（虚构）,演示退款20元,20.00,收入,退款成功,DEMO-RECON-R2,余额,虚构部分退款"""

        const val CMB_RECONCILIATION_CSV = """招商银行虚构演示账单：仅用于跨平台关联测试
交易日期,摘要,交易对方,借方金额,贷方金额,币种,流水号
2026-10-04,支付宝支付 招商银行储蓄卡9805,演示退款商店（虚构）,80.00,,人民币,DEMO-RECON-CMB-P1
2026-10-05,支付宝退款 招商银行储蓄卡9805,演示退款商店（虚构）,,80.00,人民币,DEMO-RECON-CMB-R1"""
    }
}
