package com.relos.personalfinance.data.ledger

data class PurchaseProjection(
    val grossMinor: Long,
    val refundOffsetMinor: Long,
    val netMinor: Long,
    val currency: String,
)

object LedgerProjection {
    fun purchase(gross: MoneyMinor, refundAllocations: List<RefundAllocationInput>): PurchaseProjection {
        val offset = refundAllocations.filter { it.currency.equals(gross.currency, true) }
            .fold(0L) { total, item -> Math.addExact(total, item.amountMinor) }
        return PurchaseProjection(
            grossMinor = gross.minor,
            refundOffsetMinor = minOf(gross.minor, offset),
            netMinor = maxOf(0L, gross.minor - offset),
            currency = gross.currency,
        )
    }
}
