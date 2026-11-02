package com.relos.personalfinance.data.ledger

data class LedgerAuditReport(
    val rawAllocationCount: Int,
    val refundAllocationCount: Int,
    val operationCount: Int,
    val violations: List<AllocationViolation>,
) {
    val isHealthy: Boolean get() = violations.isEmpty()
}

object LedgerAudit {
    fun verify(
        rawCapacities: Map<String, RawCapacity>,
        economicEvents: Map<String, EconomicCapacity>,
        recordAllocations: List<RecordAllocationInput>,
        refundAllocations: List<RefundAllocationInput>,
        operationCount: Int = 0,
    ): LedgerAuditReport {
        val result = AllocationValidator.validateAllocationInvariant(rawCapacities, economicEvents, recordAllocations, refundAllocations)
        return LedgerAuditReport(recordAllocations.size, refundAllocations.size, operationCount, result.violations)
    }
}
