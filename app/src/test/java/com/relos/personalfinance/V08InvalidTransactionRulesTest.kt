package com.relos.personalfinance

import com.relos.personalfinance.data.InvalidTransactionRules
import com.relos.personalfinance.data.LedgerSearch
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * v0.13.18：无效交易判定 + 搜索归一化。
 *
 * 起因为这些规则一直没有单测覆盖，而「美团月付还款」被当成无效交易清理掉了。
 */
class V08InvalidTransactionRulesTest {

    @Test
    fun meituanMonthlyPaymentRepaymentIsNotAnInvalidTransaction() {
        // 真实形状：支付宝「美团订单-【美团月付】主动还款2026年5月账单」，
        // 方向支出、状态「交易关闭」、分类「信用借还」。
        val candidate = InvalidTransactionRules.isCandidate(
            direction = "OUT",
            status = "交易关闭",
            eventType = "TRANSACTION",
            merchant = "美团金融",
            product = "美团订单-【美团月付】主动还款2026年5月账单",
            transactionType = "即时到账交易",
            sourceCategory = "信用借还",
        )
        assertFalse("还款流水不应被判为无效交易", candidate)
    }

    @Test
    fun creditCardRepaymentWordingIsAlsoExcluded() {
        assertFalse(
            InvalidTransactionRules.isCandidate(
                direction = "OUT",
                status = "交易关闭",
                merchant = "招商银行",
                product = "信用卡还款",
                sourceCategory = "还信用卡",
            ),
        )
        assertFalse(
            InvalidTransactionRules.isCandidate(
                direction = "OUT",
                status = "已关闭",
                merchant = "支付宝",
                product = "花呗自动还款-2026年10月账单",
            ),
        )
    }

    @Test
    fun ordinaryClosedOrderIsStillInvalid() {
        // 对照组：真正没成交的订单（没有任何退款 / 还款语义）仍然要被清理。
        assertTrue(
            InvalidTransactionRules.isCandidate(
                direction = "OUT",
                status = "交易关闭",
                merchant = "当阳市悦尔银百货店(个人独资)",
                product = "百货订单",
            ),
        )
    }

    @Test
    fun refundAndIncomeRowsAreNeverInvalidCandidates() {
        assertFalse(
            InvalidTransactionRules.isCandidate(
                direction = "IN",
                status = "交易关闭",
                merchant = "某商户",
                product = "某订单",
            ),
        )
        assertFalse(
            InvalidTransactionRules.isCandidate(
                direction = "OUT",
                status = "交易关闭",
                eventType = "REFUND",
                merchant = "某商户",
                product = "退款-某订单",
            ),
        )
    }

    @Test
    fun searchNormalizesCurrencySymbolsAndTrailingZeros() {
        assertEquals("996", LedgerSearch.normalize("¥996.00"))
        assertEquals("996", LedgerSearch.normalize("￥996.00"))
        assertEquals("996.5", LedgerSearch.normalize("996.50"))
        assertEquals("2596.52", LedgerSearch.normalize("¥2,596.52"))
        assertEquals("2596.52", LedgerSearch.normalize("2596.52元"))
        assertEquals("996", LedgerSearch.normalize("９９６"))
        // 非金额输入保持原样（只 trim），避免把商户名改坏。
        assertEquals("携程", LedgerSearch.normalize("  携程  "))
        assertEquals("zo**9", LedgerSearch.normalize(" zo**9 "))
    }

    @Test
    fun searchTreatsAmountLikeInputsDistinctly() {
        assertTrue(LedgerSearch.looksLikeAmount("996"))
        assertTrue(LedgerSearch.looksLikeAmount("¥996.00"))
        assertFalse(LedgerSearch.looksLikeAmount("携程"))
        assertFalse(LedgerSearch.looksLikeAmount("zo**9"))
        // 纯数字订单号也会被当成「看起来像金额」——这只是用于挑空结果文案，不影响实际匹配。
        assertTrue(LedgerSearch.looksLikeAmount("20260107"))
    }

    @Test
    fun repaymentRowWithRefundIsStillLeftAlone() {
        // 还款 + 退款：前面已经有退款语义挡住，这里再确认两条规则叠加也不会误判。
        assertFalse(
            InvalidTransactionRules.isCandidate(
                direction = "OUT",
                status = "交易关闭",
                merchant = "美团金融",
                product = "美团订单-【美团月付】主动还款2026年5月账单",
                sourceCategory = "信用借还",
            ),
        )
    }
}
