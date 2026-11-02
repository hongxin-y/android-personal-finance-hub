package com.relos.personalfinance.data.ledger

import com.relos.personalfinance.data.FinanceDatabase
import com.relos.personalfinance.data.NormalizedEventEntity
import com.relos.personalfinance.data.SourceDocumentEntity
import java.time.LocalDate
import java.time.format.DateTimeFormatter

/** Read-only counts shown in Settings and the v2 workbench. */
data class LedgerDiagnosticsSnapshot(
    val accountCount: Int = 0,
    val coverageCount: Int = 0,
    val economicEventCount: Int = 0,
    val recordAllocationCount: Int = 0,
    val refundAllocationCount: Int = 0,
    val transferLegCount: Int = 0,
    val operationCount: Int = 0,
)

class LedgerDiagnosticsRepository(private val database: FinanceDatabase) {
    suspend fun snapshot(): LedgerDiagnosticsSnapshot {
        val dao = database.ledgerDao()
        return LedgerDiagnosticsSnapshot(
            accountCount = dao.accountCount(),
            coverageCount = dao.coverageCount(),
            economicEventCount = dao.economicEventCount(),
            recordAllocationCount = dao.recordAllocationCount(),
            refundAllocationCount = dao.refundAllocationCount(),
            transferLegCount = dao.transferLegCount(),
            operationCount = dao.operationCount(),
        )
    }
}

data class LedgerBackfillReport(
    val scannedEvents: Int,
    val scannedDocuments: Int,
    val accountCandidates: Int,
    val coverageCandidates: Int,
    val missingAccountEvidence: Int,
    val malformedCoverage: Int,
)

/**
 * A deliberately read-only migration preview. It never inserts v2 rows and never changes
 * normalized_events, event_links, categories, transfers, or user decisions.
 *
 * The caller supplies pages from FinanceDao.eventsPage so the preview has no hidden 5,000 row
 * ceiling. A later explicit migration can use this report and a user-confirmed operation.
 */
object LedgerV2BackfillScanner {
    private val rangeRegex = Regex("(\\d{4})[-/.年](\\d{1,2})[-/.月](\\d{1,2})")

    fun preview(events: Sequence<NormalizedEventEntity>, documents: List<SourceDocumentEntity>): LedgerBackfillReport {
        val eventList = events.toList()
        val accounts = eventList.map { event ->
            val text = listOf(event.paymentMethod, event.accountId, event.merchant).joinToString(" ")
            AccountIdentityResolver.key(event.providerId, text)
        }.filter { it.stableId.substringAfter("|").isNotBlank() }.toSet()
        val missingAccountEvidence = eventList.count { event ->
            val text = listOf(event.paymentMethod, event.accountId, event.merchant).joinToString(" ")
            AccountIdentityResolver.key(event.providerId, text).instrumentType == InstrumentType.UNKNOWN
        }
        val malformedCoverage = documents.count { document ->
            document.originalRange?.let { parseRange(it) == null } == true
        }
        return LedgerBackfillReport(
            scannedEvents = eventList.size,
            scannedDocuments = documents.size,
            accountCandidates = accounts.size,
            coverageCandidates = documents.count { !it.originalRange.isNullOrBlank() },
            missingAccountEvidence = missingAccountEvidence,
            malformedCoverage = malformedCoverage,
        )
    }

    /** Paged database adapter; unlike the old compact candidate query it has no fixed row cap. */
    suspend fun preview(database: FinanceDatabase, pageSize: Int = 500): LedgerBackfillReport {
        require(pageSize > 0) { "PAGE_SIZE_MUST_BE_POSITIVE" }
        val all = ArrayList<NormalizedEventEntity>()
        var offset = 0
        while (true) {
            val page = database.dao().eventsPage(pageSize, offset)
            if (page.isEmpty()) break
            all += page
            offset += page.size
            if (page.size < pageSize) break
        }
        return preview(all.asSequence(), database.dao().allDocuments())
    }

    /** Returns the two dates when a source document contains a parseable range. */
    fun parseRange(value: String): Pair<LocalDate, LocalDate>? {
        val matches = rangeRegex.findAll(value).mapNotNull { match ->
            runCatching {
                LocalDate.of(
                    match.groupValues[1].toInt(),
                    match.groupValues[2].toInt(),
                    match.groupValues[3].toInt(),
                )
            }.getOrNull()
        }.toList()
        return when {
            matches.size >= 2 -> matches.first() to matches.last()
            matches.size == 1 -> matches.single() to matches.single()
            else -> null
        }
    }
}
