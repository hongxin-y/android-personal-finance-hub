package com.relos.personalfinance

import com.relos.personalfinance.data.EventInstant
import com.relos.personalfinance.data.LinkCandidateRow
import com.relos.personalfinance.data.MergedPaymentMatcher
import com.relos.personalfinance.data.ProviderKey
import com.relos.personalfinance.data.ReconciliationRules
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class MergedPaymentMatcherTest {

    @Test
    fun matchesTwoAlipaySubOrdersToSingleDateOnlyCmbDebit() {
        val w1 = walletRow("w1", ProviderKey.ALIPAY, "49.90", "2026-03-10 15:36:05", "招商银行储蓄卡(1111)")
        val w2 = walletRow("w2", ProviderKey.ALIPAY, "2000.00", "2026-03-10 15:36:05", "招商银行储蓄卡(1111)")
        val b = bankRow("b1", "2049.90", "2026-03-10", merchant = "示例收款方", paymentMethod = "")

        val matches = runMatcher(listOf(w1, w2), listOf(b))
        assertEquals(1, matches.size)
        assertEquals(setOf("w1", "w2"), matches[0].first.map { it.eventId }.toSet())
        assertEquals("b1", matches[0].second.eventId)
    }

    @Test
    fun matchesTwoAlipaySubOrdersToTimestampedCmbDebitWithinMinutes() {
        val w1 = walletRow("w1", ProviderKey.ALIPAY, "49.90", "2026-03-10 15:36:10", "招商银行储蓄卡(1111)")
        val w2 = walletRow("w2", ProviderKey.ALIPAY, "2000.00", "2026-03-10 15:36:12", "招商银行储蓄卡(1111)")
        val b = bankRow("b1", "2049.90", "2026-03-10 15:37:00", merchant = "示例收款方", paymentMethod = "储蓄卡1111")

        val matches = runMatcher(listOf(w1, w2), listOf(b))
        assertEquals(1, matches.size)
        assertEquals(setOf("w1", "w2"), matches[0].first.map { it.eventId }.toSet())
    }

    @Test
    fun matchesThreeWechatSubOrdersToNextDayCmbCreditCard() {
        val w1 = walletRow("w1", ProviderKey.WECHAT, "10.00", "2026-03-10 23:59:10", "招商银行信用卡(2222)")
        val w2 = walletRow("w2", ProviderKey.WECHAT, "20.00", "2026-03-10 23:59:11", "招商银行信用卡(2222)")
        val w3 = walletRow("w3", ProviderKey.WECHAT, "30.00", "2026-03-10 23:59:15", "招商银行信用卡(2222)")
        val b = bankRow("b1", "60.00", "2026-03-11", merchant = "财付通-合并消费", paymentMethod = "财付通 卡号2222")

        val matches = runMatcher(listOf(w1, w2, w3), listOf(b))
        assertEquals(1, matches.size)
        assertEquals(setOf("w1", "w2", "w3"), matches[0].first.map { it.eventId }.toSet())
    }

    @Test
    fun rejectsUnrelatedOrdersFarApartInTime() {
        val w1 = walletRow("w1", ProviderKey.ALIPAY, "30.00", "2026-03-10 09:00:00", "招商银行储蓄卡(1111)")
        val w2 = walletRow("w2", ProviderKey.ALIPAY, "70.00", "2026-03-10 18:00:00", "招商银行储蓄卡(1111)")
        val b = bankRow("b1", "100.00", "2026-03-10", merchant = "示例商户", paymentMethod = "")

        assertTrue(runMatcher(listOf(w1, w2), listOf(b)).isEmpty())
    }

    @Test
    fun rejectsWhenOneSubOrderUsesNonCmbPaymentMethod() {
        val w1 = walletRow("w1", ProviderKey.ALIPAY, "49.90", "2026-03-10 15:36:05", "余额宝")
        val w2 = walletRow("w2", ProviderKey.ALIPAY, "2000.00", "2026-03-10 15:36:05", "招商银行储蓄卡(1111)")
        val b = bankRow("b1", "2049.90", "2026-03-10", merchant = "示例商户", paymentMethod = "")

        assertTrue(runMatcher(listOf(w1, w2), listOf(b)).isEmpty())
    }

    @Test
    fun rejectsMixedCmbCardsOrCardKindsInSameGroup() {
        val w1 = walletRow("w1", ProviderKey.ALIPAY, "49.90", "2026-03-10 15:36:05", "招商银行信用卡(2222)")
        val w2 = walletRow("w2", ProviderKey.ALIPAY, "2000.00", "2026-03-10 15:36:05", "招商银行储蓄卡(1111)")
        val b = bankRow("b1", "2049.90", "2026-03-10", merchant = "示例商户", paymentMethod = "")

        assertTrue(runMatcher(listOf(w1, w2), listOf(b)).isEmpty())
    }

    @Test
    fun rejectsMixedAlipayAndWechatWallets() {
        val w1 = walletRow("w1", ProviderKey.ALIPAY, "49.90", "2026-03-10 15:36:05", "招商银行储蓄卡(1111)")
        val w2 = walletRow("w2", ProviderKey.WECHAT, "2000.00", "2026-03-10 15:36:05", "招商银行储蓄卡(1111)")
        val b = bankRow("b1", "2049.90", "2026-03-10", merchant = "示例商户", paymentMethod = "")

        assertTrue(runMatcher(listOf(w1, w2), listOf(b)).isEmpty())
    }

    @Test
    fun rejectsAmbiguousSubsetsWithEqualDistance() {
        val w1 = walletRow("w1", ProviderKey.ALIPAY, "50.00", "2026-03-10 15:36:01", "招商银行储蓄卡(1111)")
        val w2 = walletRow("w2", ProviderKey.ALIPAY, "50.00", "2026-03-10 15:36:02", "招商银行储蓄卡(1111)")
        val w3 = walletRow("w3", ProviderKey.ALIPAY, "50.00", "2026-03-10 15:36:03", "招商银行储蓄卡(1111)")
        val b = bankRow("b1", "100.00", "2026-03-10", merchant = "示例商户", paymentMethod = "")

        assertTrue(runMatcher(listOf(w1, w2, w3), listOf(b)).isEmpty())
    }

    @Test
    fun ignoresUnrelatedExtraWalletInSameMinuteWhenSubsetIsUnique() {
        val w1 = walletRow("w1", ProviderKey.ALIPAY, "49.90", "2026-03-10 15:36:05", "招商银行储蓄卡(1111)")
        val w2 = walletRow("w2", ProviderKey.ALIPAY, "2000.00", "2026-03-10 15:36:05", "招商银行储蓄卡(1111)")
        val unrelated = walletRow("w3", ProviderKey.ALIPAY, "12.00", "2026-03-10 15:36:20", "招商银行储蓄卡(1111)")
        val b = bankRow("b1", "2049.90", "2026-03-10", merchant = "示例商户", paymentMethod = "")

        val matches = runMatcher(listOf(w1, w2, unrelated), listOf(b))
        assertEquals(1, matches.size)
        assertEquals(setOf("w1", "w2"), matches[0].first.map { it.eventId }.toSet())
    }

    private fun runMatcher(
        wallets: List<LinkCandidateRow>,
        banks: List<LinkCandidateRow>,
    ): List<Pair<List<LinkCandidateRow>, LinkCandidateRow>> {
        val wInst = wallets.associate { it.eventId to ReconciliationRules.instant(it.occurredAtText)!! }
        val bInst = banks.associate { it.eventId to ReconciliationRules.instant(it.occurredAtText)!! }
        return MergedPaymentMatcher.findMatches(wallets, banks, wInst, bInst)
    }

    private fun walletRow(
        id: String,
        provider: ProviderKey,
        amount: String,
        time: String,
        paymentMethod: String,
    ): LinkCandidateRow = LinkCandidateRow(
        eventId = id,
        providerId = provider.name,
        direction = "OUT",
        amountDecimal = amount,
        currency = "CNY",
        status = "交易成功",
        eventType = "TRANSACTION",
        quality = "AUTHORITATIVE_UNRECONCILED",
        occurredAtText = time,
        nativeId = "N-$id",
        merchant = "示例店铺-$id",
        product = "示例商品-$id",
        note = "",
        paymentMethod = paymentMethod,
        selfTransferDecision = null,
    )

    private fun bankRow(
        id: String,
        amount: String,
        time: String,
        merchant: String,
        paymentMethod: String,
    ): LinkCandidateRow = LinkCandidateRow(
        eventId = id,
        providerId = ProviderKey.CMB.name,
        direction = "OUT",
        amountDecimal = amount,
        currency = "CNY",
        status = "未知",
        eventType = "TRANSACTION",
        quality = "AUTHORITATIVE_UNRECONCILED",
        occurredAtText = time,
        nativeId = null,
        merchant = merchant,
        product = merchant,
        note = "",
        paymentMethod = paymentMethod,
        selfTransferDecision = null,
    )
}
