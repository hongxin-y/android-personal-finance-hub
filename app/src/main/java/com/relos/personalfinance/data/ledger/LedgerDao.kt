package com.relos.personalfinance.data.ledger

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import kotlinx.coroutines.flow.Flow

@Dao
interface LedgerDao {
    @Insert(onConflict = OnConflictStrategy.ABORT)
    suspend fun insertAccount(account: LedgerAccountEntity)

    @Insert(onConflict = OnConflictStrategy.ABORT)
    suspend fun insertCoverage(coverage: LedgerCoverageEntity)

    @Insert(onConflict = OnConflictStrategy.ABORT)
    suspend fun insertEconomicEvent(event: LedgerEventEntity)

    @Insert(onConflict = OnConflictStrategy.ABORT)
    suspend fun insertRecordAllocation(allocation: LedgerRecordAllocationEntity)

    @Insert(onConflict = OnConflictStrategy.ABORT)
    suspend fun insertRecordAllocations(allocations: List<LedgerRecordAllocationEntity>)

    @Insert(onConflict = OnConflictStrategy.ABORT)
    suspend fun insertRefundAllocation(allocation: LedgerRefundAllocationEntity)

    @Insert(onConflict = OnConflictStrategy.ABORT)
    suspend fun insertTransferLeg(leg: LedgerTransferLegEntity)

    @Insert(onConflict = OnConflictStrategy.ABORT)
    suspend fun insertDecision(decision: LedgerDecisionEntity)

    @Insert(onConflict = OnConflictStrategy.ABORT)
    suspend fun insertOperation(operation: LedgerOperationEntity)

    @Query("SELECT * FROM ledger_accounts_v2 WHERE id = :id")
    suspend fun account(id: String): LedgerAccountEntity?

    @Query("SELECT * FROM ledger_accounts_v2 ORDER BY providerId, accountType, cardLast4, id")
    fun accountsFlow(): Flow<List<LedgerAccountEntity>>

    @Query("SELECT COUNT(*) FROM ledger_accounts_v2")
    suspend fun accountCount(): Int

    @Query("SELECT COUNT(*) FROM ledger_coverage_v2")
    suspend fun coverageCount(): Int

    @Query("SELECT COUNT(*) FROM ledger_events_v2")
    suspend fun economicEventCount(): Int

    @Query("SELECT COUNT(*) FROM ledger_record_allocations_v2")
    suspend fun recordAllocationCount(): Int

    @Query("SELECT COUNT(*) FROM ledger_refund_allocations_v2")
    suspend fun refundAllocationCount(): Int

    @Query("SELECT COUNT(*) FROM ledger_transfer_legs_v2")
    suspend fun transferLegCount(): Int

    @Query("SELECT * FROM ledger_coverage_v2 WHERE accountId = :accountId AND dataKind = :dataKind ORDER BY dateStart, id")
    suspend fun coverage(accountId: String, dataKind: String): List<LedgerCoverageEntity>

    @Query("SELECT * FROM ledger_events_v2 WHERE id = :id")
    suspend fun economicEvent(id: String): LedgerEventEntity?

    @Query("SELECT * FROM ledger_events_v2 ORDER BY occurredDate, id")
    suspend fun allEconomicEvents(): List<LedgerEventEntity>

    @Query("SELECT * FROM ledger_record_allocations_v2 WHERE rawEventId = :rawEventId")
    suspend fun allocationsOfRaw(rawEventId: String): List<LedgerRecordAllocationEntity>

    @Query("SELECT * FROM ledger_record_allocations_v2 WHERE economicEventId = :economicEventId")
    suspend fun allocationsOfEconomicEvent(economicEventId: String): List<LedgerRecordAllocationEntity>

    @Query("SELECT * FROM ledger_record_allocations_v2")
    suspend fun allRecordAllocations(): List<LedgerRecordAllocationEntity>

    @Query("SELECT * FROM ledger_refund_allocations_v2 WHERE refundEventId = :refundEventId")
    suspend fun refundAllocationsOfRefund(refundEventId: String): List<LedgerRefundAllocationEntity>

    @Query("SELECT * FROM ledger_refund_allocations_v2 WHERE purchaseEventId = :purchaseEventId")
    suspend fun refundAllocationsOfPurchase(purchaseEventId: String): List<LedgerRefundAllocationEntity>

    @Query("SELECT * FROM ledger_refund_allocations_v2")
    suspend fun allRefundAllocations(): List<LedgerRefundAllocationEntity>

    @Query("SELECT COALESCE(SUM(allocatedMinor), 0) FROM ledger_record_allocations_v2 WHERE rawEventId = :rawEventId")
    suspend fun allocatedRawMinor(rawEventId: String): Long

    @Query("SELECT COALESCE(SUM(allocatedMinor), 0) FROM ledger_record_allocations_v2 WHERE economicEventId = :economicEventId AND COALESCE(accountId, '') = COALESCE(:accountId, '')")
    suspend fun allocatedEconomicSlotMinor(economicEventId: String, accountId: String?): Long

    @Query("SELECT COALESCE(SUM(allocatedMinor), 0) FROM ledger_refund_allocations_v2 WHERE refundEventId = :refundEventId")
    suspend fun allocatedRefundMinor(refundEventId: String): Long

    @Query("SELECT COALESCE(SUM(allocatedMinor), 0) FROM ledger_refund_allocations_v2 WHERE purchaseEventId = :purchaseEventId")
    suspend fun refundedPurchaseMinor(purchaseEventId: String): Long

    @Query("SELECT COUNT(*) FROM ledger_operations_v2")
    suspend fun operationCount(): Int
}
