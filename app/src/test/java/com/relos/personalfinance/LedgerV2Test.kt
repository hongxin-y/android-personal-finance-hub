package com.relos.personalfinance

import android.app.Application
import com.relos.personalfinance.data.CategoryOrigin
import com.relos.personalfinance.data.DataQuality
import com.relos.personalfinance.data.FinanceDatabase
import com.relos.personalfinance.data.NormalizedEventEntity
import com.relos.personalfinance.data.ProviderKey
import com.relos.personalfinance.data.SourceDocumentEntity
import com.relos.personalfinance.data.ledger.AccountComparison
import com.relos.personalfinance.data.ledger.AccountIdentityResolver
import com.relos.personalfinance.data.ledger.AllocationErrorCode
import com.relos.personalfinance.data.ledger.AllocationValidator
import com.relos.personalfinance.data.ledger.CandidateEngine
import com.relos.personalfinance.data.ledger.CandidateSearchRequest
import com.relos.personalfinance.data.ledger.CandidatePart
import com.relos.personalfinance.data.ledger.CoverageCertainty
import com.relos.personalfinance.data.ledger.CoverageInterval
import com.relos.personalfinance.data.ledger.EconomicCapacity
import com.relos.personalfinance.data.ledger.EconomicKind
import com.relos.personalfinance.data.ledger.EvidenceOrigin
import com.relos.personalfinance.data.ledger.EvidenceRole
import com.relos.personalfinance.data.ledger.LedgerEventEntity
import com.relos.personalfinance.data.ledger.LedgerDiagnosticsRepository
import com.relos.personalfinance.data.ledger.LedgerMutationRepository
import com.relos.personalfinance.data.ledger.LedgerProjection
import com.relos.personalfinance.data.ledger.LedgerProjectionRepository
import com.relos.personalfinance.data.ledger.LedgerV2BackfillScanner
import com.relos.personalfinance.data.ledger.MoneyMinor
import com.relos.personalfinance.data.ledger.MoneyMinorCodec
import com.relos.personalfinance.data.ledger.RecordAllocationInput
import com.relos.personalfinance.data.ledger.RawCapacity
import com.relos.personalfinance.data.ledger.RefundAllocationInput
import com.relos.personalfinance.data.ledger.RefundPartRequest
import com.relos.personalfinance.data.ledger.RepaymentKind
import com.relos.personalfinance.data.ledger.RepaymentResolver
import com.relos.personalfinance.data.ledger.ReviewState
import com.relos.personalfinance.data.ledger.SourceAccountKey
import com.relos.personalfinance.data.ledger.InstrumentType
import com.relos.personalfinance.data.ledger.AllocationRequest
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.time.LocalDate

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class LedgerV2Test {
    private lateinit var db: FinanceDatabase

    @Before
    fun setUp() {
        db = FinanceDatabase.inMemory(RuntimeEnvironment.getApplication() as Application)
    }

    @After
    fun tearDown() = db.close()

    @Test
    fun accountIdentityRejectsDifferentCardTails() {
        val wallet = AccountIdentityResolver.key("ALIPAY", "招商银行信用卡(4995)")
        val bank = AccountIdentityResolver.key("CMB", "支付宝支付 招商银行信用卡3336")
        assertEquals(AccountComparison.ACCOUNT_CONFLICT, AccountIdentityResolver.compare(wallet, bank))
    }

    @Test
    fun coverageResolverReportsOnlyMissingDates() {
        val gaps = com.relos.personalfinance.data.ledger.CoverageResolver.gaps(
            intervals = listOf(CoverageInterval("a", "BANK", LocalDate.parse("2026-01-01"), LocalDate.parse("2026-01-10"), CoverageCertainty.FILE_VERIFIED), CoverageInterval("a", "BANK", LocalDate.parse("2026-01-15"), LocalDate.parse("2026-01-20"), CoverageCertainty.FILE_VERIFIED)),
            accountId = "a",
            dataKind = "BANK",
            requestedStart = LocalDate.parse("2026-01-01"),
            requestedEnd = LocalDate.parse("2026-01-20"),
        )
        assertEquals(listOf(LocalDate.parse("2026-01-11") to LocalDate.parse("2026-01-14")), gaps)
    }

    @Test
    fun allocationValidatorConservesRawEventAndSupportsNmRefund() {
        val result = AllocationValidator.validateAllocationInvariant(
            rawCapacities = mapOf("raw" to RawCapacity("raw", "CNY", 10_000)),
            economicEvents = mapOf(
                "p1" to EconomicCapacity("p1", "CNY", 4_000),
                "p2" to EconomicCapacity("p2", "CNY", 6_000),
                "r" to EconomicCapacity("r", "CNY", 10_000),
            ),
            recordAllocations = listOf(
                RecordAllocationInput("raw", "p1", "a", EvidenceRole.BANK_POSTING, 4_000, "CNY"),
                RecordAllocationInput("raw", "p2", "a", EvidenceRole.BANK_POSTING, 6_000, "CNY"),
            ),
            refundAllocations = listOf(
                RefundAllocationInput("r", "p1", 4_000, "CNY"),
                RefundAllocationInput("r", "p2", 6_000, "CNY"),
            ),
        )
        assertTrue(result.isValid)
        val over = AllocationValidator.validateAllocationInvariant(
            rawCapacities = mapOf("raw" to RawCapacity("raw", "CNY", 10_000)),
            economicEvents = mapOf("p" to EconomicCapacity("p", "CNY", 10_000)),
            recordAllocations = listOf(
                RecordAllocationInput("raw", "p", "a", EvidenceRole.BANK_POSTING, 10_000, "CNY"),
                RecordAllocationInput("raw", "p", "b", EvidenceRole.WALLET_ORDER, 1, "CNY"),
            ),
        )
        assertTrue(over.violations.any { it.code == AllocationErrorCode.SOURCE_CAPACITY_EXCEEDED })
    }

    @Test
    fun candidateSearchReportsOmittedInsteadOfSilentlyTruncating() {
        val rows = (1..3).map { index ->
            com.relos.personalfinance.data.ledger.LedgerCandidate("c$index", emptyList(), setOf("AMOUNT"), setOf("MERCHANT"), index)
        }
        val result = CandidateEngine.search(CandidateSearchRequest("anchor", limit = 2), rows.asSequence())
        assertEquals(3, result.examined)
        assertEquals(1, result.omitted)
        assertTrue(result.truncated)
        val staleCursor = CandidateEngine.search(CandidateSearchRequest("anchor", limit = 2, cursor = "missing"), rows.asSequence())
        assertEquals(listOf("c1", "c2"), staleCursor.candidates.map { it.candidateId })
    }

    @Test
    fun repaymentWithoutCoverageRemainsProxyOrReview() {
        val from = SourceAccountKey("CMB", InstrumentType.DEBIT, "5926", "owner")
        val credit = SourceAccountKey("CMB", InstrumentType.CREDIT, "4995", "owner")
        assertEquals(RepaymentKind.INTERNAL_DEBT_REPAYMENT, RepaymentResolver.resolve(from, credit, "信用卡还款", true, true).kind)
        assertEquals(RepaymentKind.NEEDS_REVIEW, RepaymentResolver.resolve(from, credit, "信用卡还款", false, true).kind)
    }

    @Test
    fun mutationRepositoryCommitsAtomicNmAllocations() = runBlocking {
        db.dao().insertEvents(listOf(raw("raw-1", "10.00")))
        db.ledgerDao().insertEconomicEvent(LedgerEventEntity("purchase", EconomicKind.PURCHASE.name, "CNY", 1_000, createdAtMs = 1, updatedAtMs = 1))
        db.ledgerDao().insertEconomicEvent(LedgerEventEntity("refund", EconomicKind.REFUND.name, "CNY", 1_000, createdAtMs = 1, updatedAtMs = 1))
        val result = LedgerMutationRepository(db).confirmAllocations(
            AllocationRequest(
                recordToEvent = listOf(CandidatePart(rawEventId = "raw-1", economicEventId = "purchase", suggestedMinor = 1_000, accountId = "a", role = EvidenceRole.BANK_POSTING, currency = "CNY")),
                refundParts = listOf(RefundPartRequest(refundEconomicId = "refund", purchaseEconomicId = "purchase", minor = 1_000, currency = "CNY")),
                operationOrigin = EvidenceOrigin.MANUAL,
            ),
        )
        assertTrue(result is com.relos.personalfinance.data.ledger.CommitResult.Success)
        assertEquals(1, db.ledgerDao().operationCount())
        assertEquals(0L, LedgerProjection.purchase(MoneyMinor("CNY", 1_000), listOf(RefundAllocationInput("refund", "purchase", 1_000, "CNY"))).netMinor)
    }

    @Test
    fun diagnosticsAndBackfillPreviewAreReadOnlyAndCountCommittedRows() = runBlocking {
        val event = raw("scan-1", "-10.00")
        db.dao().insertEvents(listOf(event))
        val document = SourceDocumentEntity("doc-1", "CMB", "a", "jan.pdf", "PDF", "sha", "", 1, "2026-01-01 至 2026-01-31")
        db.dao().insertDocument(document)
        val report = LedgerV2BackfillScanner.preview(sequenceOf(event), listOf(document))
        assertEquals(1, report.scannedEvents)
        assertEquals(1, report.coverageCandidates)
        assertEquals(LocalDate.parse("2026-01-01") to LocalDate.parse("2026-01-31"), LedgerV2BackfillScanner.parseRange(document.originalRange!!))
        assertEquals(0, LedgerDiagnosticsRepository(db).snapshot().accountCount)
        db.ledgerDao().insertEconomicEvent(LedgerEventEntity("e", EconomicKind.PURCHASE.name, "CNY", 1_000, createdAtMs = 1, updatedAtMs = 1))
        assertEquals(1, LedgerDiagnosticsRepository(db).snapshot().economicEventCount)
    }

    @Test
    fun projectionRepositoryUsesConfirmedEconomicEventsOnly() = runBlocking {
        db.ledgerDao().insertEconomicEvent(LedgerEventEntity("confirmed", EconomicKind.PURCHASE.name, "CNY", 1_000, reviewState = ReviewState.CONFIRMED.name, createdAtMs = 1, updatedAtMs = 1))
        db.ledgerDao().insertEconomicEvent(LedgerEventEntity("pending", EconomicKind.PURCHASE.name, "CNY", 9_000, reviewState = ReviewState.NEEDS_REVIEW.name, createdAtMs = 1, updatedAtMs = 1))
        db.ledgerDao().insertEconomicEvent(LedgerEventEntity("refund", EconomicKind.REFUND.name, "CNY", 400, reviewState = ReviewState.CONFIRMED.name, createdAtMs = 1, updatedAtMs = 1))
        db.ledgerDao().insertRefundAllocation(com.relos.personalfinance.data.ledger.LedgerRefundAllocationEntity("ra", "refund", "confirmed", "CNY", 400, EvidenceOrigin.MANUAL.name, 1))
        val snapshot = LedgerProjectionRepository(db).snapshot()
        assertEquals(1, snapshot.confirmedPurchases)
        assertEquals(600, snapshot.totals.single().netMinor)
    }

    private fun raw(id: String, amount: String) = NormalizedEventEntity(
        eventId = id,
        providerId = ProviderKey.CMB.name,
        accountId = "a",
        eventFingerprint = "fp-$id",
        eventType = "TRANSACTION",
        direction = "OUT",
        amountDecimal = amount,
        currency = "CNY",
        occurredAtText = "2026-01-01",
        status = "交易成功",
        quality = DataQuality.AUTHORITATIVE_UNRECONCILED.name,
        rawId = "raw-$id",
        merchant = "测试",
        categoryOrigin = CategoryOrigin.NONE,
    )
}
