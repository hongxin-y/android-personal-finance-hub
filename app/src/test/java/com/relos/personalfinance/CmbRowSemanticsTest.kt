package com.relos.personalfinance

import com.relos.personalfinance.importer.CmbCreditCardStatementReader
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * v0.13.28：招行对账单「一行是支出还是入账」的判定。
 *
 * 真实 1 月账单里有一行 `01/21 01/22 支付宝-上海携程国际旅行社有限公司 -996.00 4995 -996.00(CN)`，
 * 它是 996 那笔的冲正。若续页上没有「退款」分节标题，旧逻辑会把它当成又一笔 996 支出。
 */
class CmbRowSemanticsTest {
    @Test
    fun refundSectionWins() {
        assertEquals("IN" to "REFUND", CmbCreditCardStatementReader.rowSemantics("退款", true))
    }

    @Test
    fun negativeAmountWithoutSectionIsAnIncomingRefund() {
        assertEquals("IN" to "REFUND", CmbCreditCardStatementReader.rowSemantics(null, true))
    }

    @Test
    fun negativeAmountInsideSpendingSectionIsStillARefund() {
        assertEquals("IN" to "REFUND", CmbCreditCardStatementReader.rowSemantics("消费", true))
    }

    @Test
    fun repaymentSectionStaysAnOutgoingCapitalTransfer() {
        assertEquals("OUT" to "TRANSACTION", CmbCreditCardStatementReader.rowSemantics("还款", true))
    }

    @Test
    fun positiveAmountInSpendingSectionIsAnExpense() {
        assertEquals("OUT" to "TRANSACTION", CmbCreditCardStatementReader.rowSemantics("消费", false))
    }

    @Test
    fun positiveAmountWithoutSectionIsAnExpense() {
        assertEquals("OUT" to "TRANSACTION", CmbCreditCardStatementReader.rowSemantics(null, false))
    }
}
