package com.relos.personalfinance.data.ledger

import androidx.room.Entity
import androidx.room.Index
import androidx.room.PrimaryKey

@Entity(
    tableName = "ledger_accounts_v2",
    indices = [Index(value = ["providerId", "accountType", "cardLast4"]), Index(value = ["stableKey"], unique = true)],
)
data class LedgerAccountEntity(
    @PrimaryKey val id: String,
    val providerId: String,
    val accountType: String,
    val cardLast4: String? = null,
    val displayName: String,
    val ownership: String = Ownership.UNKNOWN.name,
    val verifiedByUser: Boolean = false,
    val stableKey: String,
    val createdAtMs: Long,
    val updatedAtMs: Long,
)

@Entity(
    tableName = "ledger_coverage_v2",
    indices = [Index(value = ["accountId", "dataKind", "dateStart", "dateEnd"])],
)
data class LedgerCoverageEntity(
    @PrimaryKey val id: String,
    val accountId: String,
    val dataKind: String,
    val dateStart: String,
    val dateEnd: String,
    val certainty: String,
    val sourceDocumentId: String? = null,
    val gapNote: String? = null,
)

@Entity(
    tableName = "ledger_events_v2",
    indices = [Index(value = ["kind", "occurredDate"])],
)
data class LedgerEventEntity(
    @PrimaryKey val id: String,
    val kind: String,
    val currency: String,
    val amountMinor: Long,
    val occurredDate: String? = null,
    val postingTruth: String = PostingTruth.UNKNOWN.name,
    val orderStatus: String = OrderStatus.UNKNOWN.name,
    val reviewState: String = ReviewState.NEEDS_REVIEW.name,
    val createdAtMs: Long,
    val updatedAtMs: Long,
)

@Entity(
    tableName = "ledger_record_allocations_v2",
    indices = [Index(value = ["rawEventId"]), Index(value = ["economicEventId"]), Index(value = ["rawEventId", "economicEventId", "role"], unique = true)],
)
data class LedgerRecordAllocationEntity(
    @PrimaryKey val id: String,
    val rawEventId: String,
    val economicEventId: String,
    val accountId: String? = null,
    val role: String,
    val allocatedMinor: Long,
    val origin: String,
    val evidenceJson: String = "{}",
    val ruleVersion: String,
    val createdAtMs: Long,
)

@Entity(
    tableName = "ledger_refund_allocations_v2",
    indices = [Index(value = ["purchaseEventId"]), Index(value = ["refundEventId", "purchaseEventId"], unique = true)],
)
data class LedgerRefundAllocationEntity(
    @PrimaryKey val id: String,
    val refundEventId: String,
    val purchaseEventId: String,
    val currency: String,
    val allocatedMinor: Long,
    val origin: String,
    val updatedAtMs: Long,
)

@Entity(
    tableName = "ledger_transfer_legs_v2",
    indices = [Index(value = ["economicEventId"]), Index(value = ["accountId"])],
)
data class LedgerTransferLegEntity(
    @PrimaryKey val id: String,
    val economicEventId: String,
    val accountId: String,
    val role: String,
    val direction: String,
    val amountMinor: Long,
    val currency: String,
    val rawEventId: String? = null,
    val coverageState: String,
    val origin: String,
)

@Entity(
    tableName = "ledger_decisions_v2",
    indices = [Index(value = ["subjectType", "subjectId", "decisionKey", "active"])],
)
data class LedgerDecisionEntity(
    @PrimaryKey val id: String,
    val subjectType: String,
    val subjectId: String,
    val decisionKey: String,
    val decisionValue: String,
    val origin: String,
    val reasonJson: String = "{}",
    val active: Boolean = true,
    val supersedesId: String? = null,
    val createdAtMs: Long,
)

@Entity(
    tableName = "ledger_operations_v2",
    indices = [Index(value = ["createdAtMs"])],
)
data class LedgerOperationEntity(
    @PrimaryKey val operationId: String,
    val operationKind: String,
    val createdAtMs: Long,
    val origin: String,
    val beforeJson: String,
    val afterJson: String,
    val ruleVersion: String,
    val status: String,
)
