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
        //
        // v0.14（规格 §3.2 陷阱一）：判据是**商品说明里的还款语义**，不是「信用借还」这个大类；
        // 所以同一笔把商品说明换成普通订单后，它就回到「关闭待核对」，不再被白名单挡住。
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
    fun theCreditBorrowCategoryAloneIsNotPaymentEvidence() {
        // 规格 §3.2：`信用借还` 是支付宝的大类名称，单独出现不能证明这笔钱真的动过。
        // 真实的美团 ¥2,596.52 取消单就长这样：交易关闭 + 大类「信用借还」+ 用户确认未扣款。
        assertTrue(
            "只有大类「信用借还」、没有还款语义的关闭单只能进入待核对，不能当成真实付款",
            InvalidTransactionRules.isCandidate(
                direction = "OUT",
                status = "交易关闭",
                merchant = "美团金融",
                product = "美团订单-2026年5月1日",
                transactionType = "即时到账交易",
                sourceCategory = "信用借还",
            ),
        )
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
        // v0.14：还款语义来自商品说明，不再依赖分类「信用借还」。
        assertFalse(
            InvalidTransactionRules.isCandidate(
                direction = "OUT",
                status = "交易关闭",
                merchant = "美团金融",
                product = "美团订单-【美团月付】主动还款2026年5月账单",
            ),
        )
    }
}
