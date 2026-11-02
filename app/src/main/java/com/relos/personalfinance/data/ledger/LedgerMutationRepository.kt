package com.relos.personalfinance.data.ledger

import androidx.room.withTransaction
import com.relos.personalfinance.data.FinanceDatabase
import com.relos.personalfinance.data.NormalizedEventEntity
import java.util.UUID

data class CandidatePart(
    val allocationId: String = UUID.randomUUID().toString(),
    val rawEventId: String,
    val economicEventId: String,
    val suggestedMinor: Long,
    val accountId: String?,
    val role: EvidenceRole,
    val currency: String,
    val evidenceJson: String = "{}",
)

data class RefundPartRequest(
    val allocationId: String = UUID.randomUUID().toString(),
    val refundEconomicId: String,
    val purchaseEconomicId: String,
    val minor: Long,
    val currency: String,
)

data class TransferLegRequest(
    val legId: String = UUID.randomUUID().toString(),
    val economicId: String,
    val accountId: String,
    val role: String,
    val direction: String,
    val minor: Long,
    val currency: String,
    val rawEventId: String? = null,
    val coverageState: String = CoverageCertainty.INCOMPLETE.name,
)

data class AllocationRequest(
    val recordToEvent: List<CandidatePart>,
    val refundParts: List<RefundPartRequest> = emptyList(),
    val transferLegs: List<TransferLegRequest> = emptyList(),
    val operationOrigin: EvidenceOrigin,
    val expectedVersion: Long? = null,
    val ruleVersion: String = "ledger-v2",
    val operationId: String = UUID.randomUUID().toString(),
)

sealed class CommitResult {
    data class Success(val operationId: String, val affectedEventIds: List<String>) : CommitResult()
    data class Conflict(val reasons: List<AllocationViolation>) : CommitResult()
}

/** 所有 v2 分配的唯一写入口；预览调用方只使用 AllocationValidator，不会写库。 */
class LedgerMutationRepository(private val database: FinanceDatabase) {
    suspend fun confirmAllocations(request: AllocationRequest): CommitResult = database.withTransaction {
        val ledger = database.ledgerDao()
        val currentVersion = ledger.operationCount().toLong()
        if (request.expectedVersion != null && request.expectedVersion != currentVersion) {
            return@withTransaction CommitResult.Conflict(
                listOf(AllocationViolation("STALE_ALLOCATION", request.operationId, "expected=${request.expectedVersion}, actual=$currentVersion")),
            )
        }

        val rawIds = request.recordToEvent.map { it.rawEventId }.distinct()
        val eventIds = (request.recordToEvent.map { it.economicEventId } +
            request.refundParts.flatMap { listOf(it.refundEconomicId, it.purchaseEconomicId) } +
            request.transferLegs.map { it.economicId }).distinct()
        val rawEvents = rawIds.mapNotNull { id -> database.dao().eventById(id)?.let { id to it } }.toMap()
        val economicEvents = eventIds.mapNotNull { ledger.economicEvent(it) }.associateBy { it.id }

        val violations = ArrayList<AllocationViolation>()
        rawIds.filter { it !in rawEvents }.forEach { violations += AllocationViolation(AllocationErrorCode.UNKNOWN_SOURCE, it, "raw event does not exist") }
        eventIds.filter { it !in economicEvents }.forEach { violations += AllocationViolation(AllocationErrorCode.UNKNOWN_ECONOMIC_EVENT, it, "economic event does not exist") }
        if (violations.isNotEmpty()) return@withTransaction CommitResult.Conflict(violations)

        val allStoredRecords = ledger.allRecordAllocations().filter { existing ->
            existing.rawEventId in rawIds || existing.economicEventId in eventIds
        }
        val existingRawEvents = allStoredRecords.mapNotNull { existing ->
            database.dao().eventById(existing.rawEventId)?.let { existing.rawEventId to it }
        }.toMap()
        val validationRawEvents = rawEvents + existingRawEvents
        val rawCapacities = validationRawEvents.mapValues { (_, event) ->
            RawCapacity(event.eventId, event.currency, MoneyMinorCodec.parseMagnitude(event.currency, event.amountDecimal))
        }
        val economicCapacities = economicEvents.mapValues { (_, event) -> EconomicCapacity(event.id, event.currency, event.amountMinor) }
        val existingRecords = allStoredRecords.mapNotNull { existing ->
            val raw = validationRawEvents[existing.rawEventId] ?: return@mapNotNull null
            RecordAllocationInput(existing.rawEventId, existing.economicEventId, existing.accountId, EvidenceRole.entries.firstOrNull { it.name == existing.role } ?: EvidenceRole.OTHER, existing.allocatedMinor, raw.currency)
        }
        val requestedRefundIds = request.refundParts.flatMap { listOf(it.refundEconomicId, it.purchaseEconomicId) }.toSet()
        val existingRefunds = ledger.allRefundAllocations().filter { existing ->
            existing.refundEventId in requestedRefundIds || existing.purchaseEventId in requestedRefundIds
        }.map { existing ->
            RefundAllocationInput(existing.refundEventId, existing.purchaseEventId, existing.allocatedMinor, existing.currency)
        }
        val requestedRecords = request.recordToEvent.map { part ->
            RecordAllocationInput(part.rawEventId, part.economicEventId, part.accountId, part.role, part.suggestedMinor, part.currency)
        }
        val requestedRefunds = request.refundParts.map { part -> RefundAllocationInput(part.refundEconomicId, part.purchaseEconomicId, part.minor, part.currency) }
        val validation = AllocationValidator.validateAllocationInvariant(
            rawCapacities = rawCapacities,
            economicEvents = economicCapacities,
            recordAllocations = existingRecords + requestedRecords,
            refundAllocations = existingRefunds + requestedRefunds,
        )
        val transferViolations = request.transferLegs.flatMap { leg ->
            buildList {
                if (leg.minor <= 0L) add(AllocationViolation(AllocationErrorCode.AMOUNT_MUST_BE_POSITIVE, leg.legId, "transfer leg must be > 0"))
                val event = economicEvents[leg.economicId]
                if (event != null && !event.currency.equals(leg.currency, true)) add(AllocationViolation(AllocationErrorCode.CURRENCY_CONFLICT, leg.legId, "transfer currency differs"))
            }
        }
        if (!validation.isValid || transferViolations.isNotEmpty()) {
            return@withTransaction CommitResult.Conflict(validation.violations + transferViolations)
        }

        request.recordToEvent.forEach { part ->
            ledger.insertRecordAllocation(
                LedgerRecordAllocationEntity(
                    id = part.allocationId,
                    rawEventId = part.rawEventId,
                    economicEventId = part.economicEventId,
                    accountId = part.accountId,
                    role = part.role.name,
                    allocatedMinor = part.suggestedMinor,
                    origin = request.operationOrigin.name,
                    evidenceJson = part.evidenceJson,
                    ruleVersion = request.ruleVersion,
                    createdAtMs = System.currentTimeMillis(),
                ),
            )
        }
        request.refundParts.forEach { part ->
            ledger.insertRefundAllocation(
                LedgerRefundAllocationEntity(
                    id = part.allocationId,
                    refundEventId = part.refundEconomicId,
                    purchaseEventId = part.purchaseEconomicId,
                    currency = part.currency,
                    allocatedMinor = part.minor,
                    origin = request.operationOrigin.name,
                    updatedAtMs = System.currentTimeMillis(),
                ),
            )
        }
        request.transferLegs.forEach { leg ->
            ledger.insertTransferLeg(
                LedgerTransferLegEntity(
                    id = leg.legId,
                    economicEventId = leg.economicId,
                    accountId = leg.accountId,
                    role = leg.role,
                    direction = leg.direction,
                    amountMinor = leg.minor,
                    currency = leg.currency,
                    rawEventId = leg.rawEventId,
                    coverageState = leg.coverageState,
                    origin = request.operationOrigin.name,
                ),
            )
        }
        ledger.insertOperation(
            LedgerOperationEntity(
                operationId = request.operationId,
                operationKind = "ALLOCATE",
                createdAtMs = System.currentTimeMillis(),
                origin = request.operationOrigin.name,
                beforeJson = "{}",
                afterJson = "{\"recordAllocations\":${request.recordToEvent.size},\"refundAllocations\":${request.refundParts.size}}",
                ruleVersion = request.ruleVersion,
                status = "COMMITTED",
            ),
        )
        CommitResult.Success(
            operationId = request.operationId,
            affectedEventIds = (request.recordToEvent.map { it.economicEventId } + request.refundParts.flatMap { listOf(it.refundEconomicId, it.purchaseEconomicId) }).distinct(),
        )
    }
}
