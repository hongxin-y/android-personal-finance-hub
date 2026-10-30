package com.relos.personalfinance

import com.relos.personalfinance.data.AmountSplitPart
import com.relos.personalfinance.data.AmountSplitRules
import java.math.BigDecimal
import org.junit.Assert.assertEquals
import org.junit.Test

class AmountSplitRulesTest {
    @Test
    fun partialRefundAllocationIsDeterministicAndConservesCents() {
        val parts = listOf(
            AmountSplitPart("FOOD", BigDecimal("33.33")),
            AmountSplitPart("SHOPPING", BigDecimal("33.33")),
            AmountSplitPart("OTHER", BigDecimal("33.34")),
        )
        val first = AmountSplitRules.allocate(BigDecimal("1.00"), parts)
        val second = AmountSplitRules.allocate(BigDecimal("1.00"), parts)
        assertEquals(first, second)
        assertEquals(BigDecimal("1.00"), first.fold(BigDecimal.ZERO) { a, p -> a + p.amount })
    }
}
