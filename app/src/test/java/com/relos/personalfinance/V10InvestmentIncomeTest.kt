package com.relos.personalfinance

import com.relos.personalfinance.data.CapitalTransferRules
import com.relos.personalfinance.data.AutoRuleDefaults
import com.relos.personalfinance.data.AutoRuleRegistry
import com.relos.personalfinance.data.SelfTransferProjection
import com.relos.personalfinance.data.StatementFlowEligibility
import com.relos.personalfinance.data.SummaryMode
import com.relos.personalfinance.data.TransactionSummaryCalculator
import com.relos.personalfinance.data.TransactionSummaryRow
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class V10InvestmentIncomeTest {
    @Test
    fun yuEbaoIncomePayoutOverridesExportedOutDirection() {
        val row = row(
            eventId = "yield",
            direction = "OUT",
            merchant = "余额宝收益发放",
            transactionType = "交易成功",
        )
        assertTrue(CapitalTransferRules.isExplicitIncomeCredit(row))
        assertEquals("IN", StatementFlowEligibility.evaluate(row)?.direction?.name)
        val summary = TransactionSummaryCalculator.calculate(listOf(row), excludeSelfTransfers = true, mode = SummaryMode.PERSONAL)
        assertEquals("1.00", summary.currencies.single().incomeDecimal)
        assertEquals("0.00", summary.currencies.single().expenseDecimal)
    }

    @Test
    fun neutralYuebaoPayoutWithSeparatorIsIncomeAndNotSelfTransfer() {
        val row = row(
            eventId = "neutral-yield",
            direction = "UNKNOWN",
            merchant = "余额宝",
            product = "余额宝-收益发放",
            transactionType = "",
        )
        assertTrue(CapitalTransferRules.isExplicitIncomeCredit(row))
        assertEquals("IN", StatementFlowEligibility.evaluate(row)?.direction?.name)
        assertFalse(SelfTransferProjection.of(row).isSelf)

        // 旧版本已经落库的 UNKNOWN + NEEDS_REVIEW 收益行也要在读取时修正方向。
        assertEquals("IN", StatementFlowEligibility.evaluate(row.copy(quality = "NEEDS_REVIEW"))?.direction?.name)
    }

    @Test
    fun canonicalYuebaoIncomeSurvivesOldCustomRuleSnapshot() {
        AutoRuleRegistry.replace(emptyList(), useFallback = false)
        try {
            val row = row(
                eventId = "old-rule-yield",
                direction = "UNKNOWN",
                merchant = "余额宝",
                product = "余额宝-收益发放",
                transactionType = "",
            )
            assertTrue(CapitalTransferRules.isExplicitIncomeCredit(row))
            assertEquals("IN", StatementFlowEligibility.evaluate(row)?.direction?.name)
        } finally {
            AutoRuleRegistry.replace(AutoRuleDefaults.rules, useFallback = true)
        }
    }

    @Test
    fun antWealthFundPurchaseIsAutomaticallyProjectedAsSelfTransfer() {
        val purchase = SelfTransferProjection.of(
            transactionType = "购买基金",
            product = "",
            manualDecision = null,
            merchant = "蚂蚁财富",
        )
        assertTrue(purchase.isSelf)
        assertFalse(SelfTransferProjection.of("基金分红", "", null, merchant = "蚂蚁财富").isSelf)
        assertFalse(SelfTransferProjection.of("基金分红", "", null, merchant = "普通基金店").isSelf)
        assertTrue(SelfTransferProjection.of("购买基金", "", null, merchant = "普通基金店").isSelf)
        assertTrue(SelfTransferProjection.of("基金赎回", "", null, merchant = "普通基金店").isSelf)
        assertFalse(SelfTransferProjection.of("余额宝收益发放", "余额宝", null, merchant = "余额宝").isSelf)
        assertTrue(SelfTransferProjection.of("", "余额宝-转出到银行卡", null, direction = "UNKNOWN", merchant = "招商银行", sourceCategory = "投资理财").isSelf)
        assertTrue(SelfTransferProjection.of("银证转账(第三方存管)", "", null, direction = "OUT", merchant = "杨洪鑫").isSelf)
        assertTrue(SelfTransferProjection.of("黄金账户份额购买", "", null, direction = "OUT", merchant = "MX零售活期账户金成本").isSelf)
        assertFalse(SelfTransferProjection.of("", "余额宝-收益发放", null, direction = "UNKNOWN", merchant = "建信基金管理有限公司").isSelf)
    }

    private fun row(
        eventId: String,
        direction: String,
        merchant: String,
        transactionType: String,
        product: String = "",
    ) = TransactionSummaryRow(
        eventId = eventId,
        providerId = "ALIPAY",
        amountDecimal = "1.00",
        currency = "CNY",
        direction = direction,
        status = "交易成功",
        eventType = "TRANSACTION",
        quality = "AUTHORITATIVE_UNRECONCILED",
        occurredAtText = "2026-10-27 10:00:00",
        merchant = merchant,
        product = product,
        transactionType = transactionType,
    )
}
