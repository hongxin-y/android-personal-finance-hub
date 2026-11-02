package com.relos.personalfinance.data.ledger

/** 文档 §15.6 的守恒校验；自动、手动和迁移恢复都必须走同一入口。 */
object AllocationErrorCode {
    const val SAME_RAW_RECORD = "SAME_RAW_RECORD"
    const val CURRENCY_CONFLICT = "CURRENCY_CONFLICT"
    const val SOURCE_CAPACITY_EXCEEDED = "SOURCE_CAPACITY_EXCEEDED"
    const val EVENT_SLOT_EXCEEDED = "EVENT_SLOT_EXCEEDED"
    const val REFUND_EXCEEDS_GROSS = "REFUND_EXCEEDS_GROSS"
    const val REFUND_EXCEEDS_RECEIPT = "REFUND_EXCEEDS_RECEIPT"
    const val AMOUNT_MUST_BE_POSITIVE = "AMOUNT_MUST_BE_POSITIVE"
    const val UNKNOWN_SOURCE = "UNKNOWN_SOURCE"
    const val UNKNOWN_ECONOMIC_EVENT = "UNKNOWN_ECONOMIC_EVENT"
    const val DUPLICATE_REFUND_ALLOCATION = "DUPLICATE_REFUND_ALLOCATION"
    const val AMOUNT_OVERFLOW = "AMOUNT_OVERFLOW"
}

data class RawCapacity(val rawId: String, val currency: String, val amountMinor: Long)
data class EconomicCapacity(val economicId: String, val currency: String, val amountMinor: Long)
data class RecordAllocationInput(
    val rawId: String,
    val economicId: String,
    val accountId: String?,
    val role: EvidenceRole,
    val amountMinor: Long,
    val currency: String,
)
data class RefundAllocationInput(
    val refundId: String,
    val purchaseId: String,
    val amountMinor: Long,
    val currency: String,
)
data class AllocationViolation(val code: String, val subjectId: String, val detail: String)
data class AllocationValidationResult(val violations: List<AllocationViolation>) {
    val isValid: Boolean get() = violations.isEmpty()
}

object AllocationValidator {
    fun validateAllocationInvariant(
        rawCapacities: Map<String, RawCapacity>,
        economicEvents: Map<String, EconomicCapacity>,
        recordAllocations: List<RecordAllocationInput>,
        refundAllocations: List<RefundAllocationInput> = emptyList(),
    ): AllocationValidationResult {
        val errors = ArrayList<AllocationViolation>()
        val rawTotals = HashMap<String, Long>()
        val slotTotals = HashMap<Pair<String, String>, Long>()
        val seen = HashSet<Triple<String, String, EvidenceRole>>()
        val seenRefunds = HashSet<Pair<String, String>>()

        fun addExactOrError(current: Long, amount: Long, subjectId: String): Long? =
            try {
                Math.addExact(current, amount)
            } catch (_: ArithmeticException) {
                errors += AllocationViolation(AllocationErrorCode.AMOUNT_OVERFLOW, subjectId, "allocated amount overflow")
                null
            }

        recordAllocations.forEach { allocation ->
            if (allocation.amountMinor <= 0L) errors += AllocationViolation(AllocationErrorCode.AMOUNT_MUST_BE_POSITIVE, allocation.rawId, "allocatedMinor must be > 0")
            val raw = rawCapacities[allocation.rawId]
            val event = economicEvents[allocation.economicId]
            if (raw == null) errors += AllocationViolation(AllocationErrorCode.UNKNOWN_SOURCE, allocation.rawId, "raw source does not exist")
            if (event == null) errors += AllocationViolation(AllocationErrorCode.UNKNOWN_ECONOMIC_EVENT, allocation.economicId, "economic event does not exist")
            if (raw != null && event != null) {
                if (!allocation.currency.equals(raw.currency, true) || !allocation.currency.equals(event.currency, true)) {
                    errors += AllocationViolation(AllocationErrorCode.CURRENCY_CONFLICT, allocation.rawId, "allocation currency differs from source/economic event")
                }
                addExactOrError(rawTotals[allocation.rawId] ?: 0L, allocation.amountMinor, allocation.rawId)?.let { rawTotal ->
                    rawTotals[allocation.rawId] = rawTotal
                    if (rawTotal > raw.amountMinor) errors += AllocationViolation(AllocationErrorCode.SOURCE_CAPACITY_EXCEEDED, allocation.rawId, "$rawTotal > ${raw.amountMinor}")
                }
                val slot = allocation.economicId to (allocation.accountId ?: "")
                addExactOrError(slotTotals[slot] ?: 0L, allocation.amountMinor, allocation.economicId)?.let { slotTotal ->
                    slotTotals[slot] = slotTotal
                    if (slotTotal > event.amountMinor) errors += AllocationViolation(AllocationErrorCode.EVENT_SLOT_EXCEEDED, allocation.economicId, "$slotTotal > ${event.amountMinor}")
                }
            }
            if (!seen.add(Triple(allocation.rawId, allocation.economicId, allocation.role))) {
                errors += AllocationViolation(AllocationErrorCode.SAME_RAW_RECORD, allocation.rawId, "duplicate raw/economic/role allocation")
            }
        }

        val refundTotals = HashMap<String, Long>()
        val purchaseTotals = HashMap<String, Long>()
        refundAllocations.forEach { allocation ->
            if (allocation.amountMinor <= 0L) errors += AllocationViolation(AllocationErrorCode.AMOUNT_MUST_BE_POSITIVE, allocation.refundId, "refund allocation must be > 0")
            val refund = economicEvents[allocation.refundId]
            val purchase = economicEvents[allocation.purchaseId]
            if (!seenRefunds.add(allocation.refundId to allocation.purchaseId)) {
                errors += AllocationViolation(AllocationErrorCode.DUPLICATE_REFUND_ALLOCATION, allocation.refundId, "duplicate refund/purchase allocation")
            }
            if (refund == null) errors += AllocationViolation(AllocationErrorCode.UNKNOWN_ECONOMIC_EVENT, allocation.refundId, "refund event does not exist")
            if (purchase == null) errors += AllocationViolation(AllocationErrorCode.UNKNOWN_ECONOMIC_EVENT, allocation.purchaseId, "purchase event does not exist")
            if (refund != null && purchase != null) {
                if (!allocation.currency.equals(refund.currency, true) || !allocation.currency.equals(purchase.currency, true)) {
                    errors += AllocationViolation(AllocationErrorCode.CURRENCY_CONFLICT, allocation.refundId, "refund/purchase currency differs")
                }
                addExactOrError(refundTotals[allocation.refundId] ?: 0L, allocation.amountMinor, allocation.refundId)?.let { refundTotal ->
                    refundTotals[allocation.refundId] = refundTotal
                    if (refundTotal > refund.amountMinor) errors += AllocationViolation(AllocationErrorCode.REFUND_EXCEEDS_RECEIPT, allocation.refundId, "$refundTotal > ${refund.amountMinor}")
                }
                addExactOrError(purchaseTotals[allocation.purchaseId] ?: 0L, allocation.amountMinor, allocation.purchaseId)?.let { purchaseTotal ->
                    purchaseTotals[allocation.purchaseId] = purchaseTotal
                    if (purchaseTotal > purchase.amountMinor) errors += AllocationViolation(AllocationErrorCode.REFUND_EXCEEDS_GROSS, allocation.purchaseId, "$purchaseTotal > ${purchase.amountMinor}")
                }
            }
        }
        return AllocationValidationResult(errors)
    }
}
