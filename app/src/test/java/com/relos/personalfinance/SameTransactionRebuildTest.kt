package com.relos.personalfinance

import android.app.Application
import com.relos.personalfinance.data.DataQuality
import com.relos.personalfinance.data.EventLinkEntity
import com.relos.personalfinance.data.FinanceDatabase
import com.relos.personalfinance.data.LinkKind
import com.relos.personalfinance.data.LinkOrigin
import com.relos.personalfinance.data.NormalizedEventEntity
import com.relos.personalfinance.data.ProviderKey
import com.relos.personalfinance.data.ReconciliationRepository
import com.relos.personalfinance.data.TransactionCategory
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/**
 * v0.13.30「重建跨来源关联」。
 *
 * 用户的原话是「点了依然没匹配 是不是跨源也需要一个重建机制」——
 * 是的：跨来源匹配也会把**已参与关联**的记录整对排除，
 * 所以一条错配（或原配对的另一半被删）的关联会让那一对永远配不上。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class SameTransactionRebuildTest {
    private lateinit var db: FinanceDatabase
    private lateinit var reconciliation: ReconciliationRepository

    @Before
    fun setUp() {
        val context = RuntimeEnvironment.getApplication() as Application
        db = FinanceDatabase.inMemory(context)
        reconciliation = ReconciliationRepository(db)
    }

    @After
    fun tearDown() {
        db.close()
    }

    @Test
    fun aStaleWrongPairBlocksAutoMatchUntilTheLinksAreRebuilt() = runBlocking {
        insert(
            wallet("w-996", "996.00", "2026-01-07 23:16:20"),
            bank("b-996", "996.00", "支付宝-上海携程国际旅行社有限公司", "2026-01-07"),
            bank("b-other", "88.00", "支付宝-别的商户", "2026-01-07"),
        )
        // 模拟历史脏数据：把钱包那笔错配给了另一条金额不同的招行流水。
        db.dao().insertEventLink(
            EventLinkEntity(
                linkId = "bad-link",
                kind = LinkKind.SAME_TRANSACTION.name,
                primaryEventId = "w-996",
                secondaryEventId = "b-other",
                createdAtEpochMs = 1L,
                isFullRefund = false,
                origin = LinkOrigin.AUTO.name,
            ),
        )

        // 已参与关联 → 这一对不再进候选，所以「再点一次自动匹配」是没用的。
        assertEquals(0, reconciliation.autoMatchSameTransactions().matchedPairs)

        val rebuilt = reconciliation.rebuildSameTransactionLinks()

        assertEquals(1, rebuilt.removedLinks)
        assertEquals(1, rebuilt.matched.matchedPairs)
        val links = db.dao().allEventLinks().filter { it.kind == LinkKind.SAME_TRANSACTION.name }
        assertEquals(1, links.size)
        assertEquals("w-996", links.single().primaryEventId)
        assertEquals("b-996", links.single().secondaryEventId)
    }

    @Test
    fun rebuildKeepsRefundLinksUntouched() = runBlocking {
        insert(
            wallet("w-996", "996.00", "2026-01-07 23:16:20"),
            bank("b-996", "996.00", "支付宝-上海携程国际旅行社有限公司", "2026-01-07"),
            refund("r-996", "996.00", "2026-01-21 17:54:27"),
        )
        db.dao().insertEventLink(
            EventLinkEntity(
                linkId = "refund-link",
                kind = LinkKind.REFUND.name,
                primaryEventId = "w-996",
                secondaryEventId = "r-996",
                createdAtEpochMs = 1L,
                isFullRefund = true,
            ),
        )

        reconciliation.rebuildSameTransactionLinks()

        // 只删 SAME_TRANSACTION，退款关联必须原样保留。
        assertEquals(1, db.dao().allEventLinks().count { it.kind == LinkKind.REFUND.name })
    }

    @Test
    fun rebuildPreservesManualAndLegacyUnknownLinks() = runBlocking {
        val walletManual = wallet("wallet-manual", "100.00", "2026-01-07 12:00:00")
        val bankManual = bank("bank-manual", "100.00", "支付宝", "2026-01-07")
        val walletLegacy = wallet("wallet-legacy", "88.00", "2026-01-08 12:00:00")
        val bankLegacy = bank("bank-legacy", "88.00", "支付宝", "2026-01-08")
        insert(walletManual, bankManual, walletLegacy, bankLegacy)
        db.dao().insertEventLink(
            EventLinkEntity(
                linkId = "manual-link",
                kind = LinkKind.SAME_TRANSACTION.name,
                primaryEventId = walletManual.eventId,
                secondaryEventId = bankManual.eventId,
                createdAtEpochMs = 1L,
                origin = LinkOrigin.MANUAL.name,
            ),
        )
        db.dao().insertEventLink(
            EventLinkEntity(
                linkId = "legacy-link",
                kind = LinkKind.SAME_TRANSACTION.name,
                primaryEventId = walletLegacy.eventId,
                secondaryEventId = bankLegacy.eventId,
                createdAtEpochMs = 1L,
                // 迁移前写入的关系没有来源，必须按 UNKNOWN 保护。
                origin = LinkOrigin.UNKNOWN.name,
            ),
        )

        val rebuilt = reconciliation.rebuildSameTransactionLinks()

        assertEquals(0, rebuilt.removedLinks)
        val links = db.dao().allEventLinks().filter { it.kind == LinkKind.SAME_TRANSACTION.name }
        assertEquals(setOf("manual-link", "legacy-link"), links.map { it.linkId }.toSet())
    }

    @Test
    fun documentScopedRebuildDoesNotRemoveAutoLinksFromOtherDocuments() = runBlocking {
        val targetWallet = wallet("target-wallet", "996.00", "2026-01-07 23:16:20").copy(documentId = "doc-new")
        val targetBank = bank("target-bank", "996.00", "支付宝-上海携程国际旅行社有限公司", "2026-01-07").copy(documentId = "doc-new")
        val targetWrongBank = bank("target-wrong", "88.00", "支付宝-别的商户", "2026-01-07").copy(documentId = "doc-new")
        val oldWallet = wallet("old-wallet", "50.00", "2026-01-06 12:00:00").copy(documentId = "doc-old")
        val oldBank = bank("old-bank", "50.00", "支付宝-旧商户", "2026-01-06").copy(documentId = "doc-old")
        insert(targetWallet, targetBank, targetWrongBank, oldWallet, oldBank)
        db.dao().insertEventLink(
            EventLinkEntity(
                linkId = "target-stale",
                kind = LinkKind.SAME_TRANSACTION.name,
                primaryEventId = targetWallet.eventId,
                secondaryEventId = targetWrongBank.eventId,
                createdAtEpochMs = 1L,
                origin = LinkOrigin.AUTO.name,
            ),
        )
        db.dao().insertEventLink(
            EventLinkEntity(
                linkId = "old-auto",
                kind = LinkKind.SAME_TRANSACTION.name,
                primaryEventId = oldWallet.eventId,
                secondaryEventId = oldBank.eventId,
                createdAtEpochMs = 1L,
                origin = LinkOrigin.AUTO.name,
            ),
        )

        val rebuilt = reconciliation.rebuildSameTransactionLinks(documentId = "doc-new")

        assertEquals(1, rebuilt.removedLinks)
        val links = db.dao().allEventLinks().filter { it.kind == LinkKind.SAME_TRANSACTION.name }
        assertEquals(setOf("old-auto", "LNK|SAME_TRANSACTION|target-wallet|target-bank"), links.map { it.linkId }.toSet())
    }

    private fun insert(vararg events: NormalizedEventEntity) = runBlocking {
        db.dao().insertEvents(events.toList())
    }

    private fun wallet(id: String, amount: String, occurredAt: String) = event(
        id = id, direction = "OUT", amount = amount, occurredAt = occurredAt,
        provider = ProviderKey.ALIPAY, merchant = "上海携程国际旅行社有限公司",
        paymentMethod = "招商银行信用卡(4995)",
    )

    private fun bank(id: String, amount: String, merchant: String, occurredAt: String) = event(
        id = id, direction = "OUT", amount = amount, occurredAt = occurredAt,
        provider = ProviderKey.CMB, merchant = merchant, paymentMethod = "卡号4995",
    )

    private fun refund(id: String, amount: String, occurredAt: String) = event(
        id = id, direction = "IN", amount = amount, occurredAt = occurredAt,
        provider = ProviderKey.ALIPAY, merchant = "上海携程国际旅行社有限公司",
        paymentMethod = "招商银行信用卡(4995)", eventType = "REFUND", status = "退款成功",
    )

    private fun event(
        id: String,
        direction: String,
        amount: String,
        occurredAt: String,
        provider: ProviderKey,
        merchant: String,
        paymentMethod: String,
        eventType: String = "TRANSACTION",
        status: String = "交易成功",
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
        transactionType = "商户消费",
        paymentMethod = paymentMethod,
        suggestedCategory = TransactionCategory.UNCATEGORIZED.name,
        categoryOrigin = com.relos.personalfinance.data.CategoryOrigin.NONE,
    )
}
