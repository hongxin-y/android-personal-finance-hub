package com.relos.personalfinance.data.ledger

import com.relos.personalfinance.data.FinanceDatabase

data class LedgerCurrencyTotals(
    val currency: String,
    val grossMinor: Long,
    val refundOffsetMinor: Long,
    val netMinor: Long,
)

data class LedgerProjectionSnapshot(
    val confirmedPurchases: Int,
    val totals: List<LedgerCurrencyTotals>,
)

/**
 * v2 statistics projection. It reads only confirmed economic events and their refund
 * allocations, so wallet and bank evidence never become two expenses. The legacy projection
 * remains available while the opt-in backfill is empty.
 */
class LedgerProjectionRepository(private val database: FinanceDatabase) {
    suspend fun snapshot(): LedgerProjectionSnapshot {
        val events = database.ledgerDao().allEconomicEvents()
        val refunds = database.ledgerDao().allRefundAllocations()
        val refundByPurchase = refunds.groupBy { it.purchaseEventId }.mapValues { (_, rows) ->
            rows.map { RefundAllocationInput(it.refundEventId, it.purchaseEventId, it.allocatedMinor, it.currency) }
        }
        val purchases = events.filter {
            it.kind == EconomicKind.PURCHASE.name && it.reviewState == ReviewState.CONFIRMED.name
        }
        val projections = purchases.map { event ->
            LedgerProjection.purchase(
                MoneyMinor(event.currency, event.amountMinor),
                refundByPurchase[event.id].orEmpty(),
            )
        }
        val totals = projections.groupBy { it.currency.uppercase() }.map { (currency, rows) ->
            LedgerCurrencyTotals(
                currency = currency,
                grossMinor = rows.sumOf { it.grossMinor },
                refundOffsetMinor = rows.sumOf { it.refundOffsetMinor },
                netMinor = rows.sumOf { it.netMinor },
            )
        }.sortedBy { it.currency }
        return LedgerProjectionSnapshot(purchases.size, totals)
    }
}
