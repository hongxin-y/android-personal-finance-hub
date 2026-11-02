package com.relos.personalfinance.data.ledger

import com.relos.personalfinance.data.NormalizedEventEntity
import com.relos.personalfinance.data.TransactionSummaryRow
import java.math.BigDecimal
import java.math.RoundingMode
import java.time.LocalDate
import java.time.format.DateTimeParseException

/** 账务 v2 的金额值对象：只在原币种最小单位上做守恒计算。 */
data class MoneyMinor(val currency: String, val minor: Long) {
    init {
        require(currency.isNotBlank()) { "CURRENCY_REQUIRED" }
        require(minor >= 0L) { "AMOUNT_MUST_BE_POSITIVE" }
    }

    fun add(other: MoneyMinor): MoneyMinor {
        require(currency.equals(other.currency, ignoreCase = true)) { "CURRENCY_CONFLICT" }
        return copy(minor = Math.addExact(minor, other.minor))
    }
}

object MoneyMinorCodec {
    private val zeroScaleCurrencies = setOf("JPY", "KRW")
    private val threeScaleCurrencies = setOf("BHD", "KWD", "JOD", "OMR", "TND")

    fun scaleOf(currency: String): Int = when (currency.trim().uppercase()) {
        in zeroScaleCurrencies -> 0
        in threeScaleCurrencies -> 3
        else -> 2
    }

    fun parse(currency: String, decimal: String): Long {
        val code = currency.trim().uppercase()
        require(code.isNotBlank()) { "CURRENCY_REQUIRED" }
        val value = decimal.trim().toBigDecimalOrNull() ?: throw LedgerValidationException("AMOUNT_PRECISION_INVALID")
        return try {
            value.setScale(scaleOf(code), RoundingMode.UNNECESSARY)
                .movePointRight(scaleOf(code))
                .longValueExact()
                .also { require(it > 0L) { "AMOUNT_MUST_BE_POSITIVE" } }
        } catch (_: ArithmeticException) {
            throw LedgerValidationException("AMOUNT_PRECISION_INVALID")
        }
    }

    /** Raw statements can encode an outflow with a leading minus; capacities use its magnitude. */
    fun parseMagnitude(currency: String, decimal: String): Long =
        parse(currency, decimal.trim().toBigDecimalOrNull()?.abs()?.toPlainString() ?: decimal)
}

enum class EconomicKind {
    PURCHASE, REFUND, DEBT_REPAYMENT, INTERNAL_TRANSFER,
    PROXY_EXPENSE, INVESTMENT_PRINCIPAL, FEE, INCOME, PENDING,
}

enum class PostingTruth { POSTED, NOT_POSTED, UNKNOWN }
enum class OrderStatus { OPEN, CLOSED, PARTIALLY_REFUNDED, FULLY_REFUNDED, UNKNOWN }
enum class EvidenceOrigin { AUTO, MANUAL, MIGRATION }
enum class ReviewState { CONFIRMED, PROVISIONAL, NEEDS_REVIEW, SUPERSEDED }
enum class Ownership { OWNED, EXTERNAL, UNKNOWN }
enum class CoverageCertainty { FILE_VERIFIED, USER_ASSERTED, INCOMPLETE }
enum class EvidenceRole { WALLET_ORDER, BANK_POSTING, REFUND_RECEIPT, TRANSFER_LEG, OTHER }

enum class InstrumentType { CREDIT, DEBIT, WALLET, UNKNOWN }

data class SourceAccountKey(
    val provider: String,
    val instrumentType: InstrumentType,
    val cardTail: String?,
    val userMappedAccount: String? = null,
) {
    val stableId: String
        get() = listOf(provider.trim().uppercase(), instrumentType.name, cardTail.orEmpty(), userMappedAccount.orEmpty())
            .joinToString("|")
}

enum class AccountComparison { MATCH, UNKNOWN, ACCOUNT_CONFLICT, CHANNEL_CONFLICT }

/** 从账单可见文本提取可审计的账户线索；不会把银行品牌当成具体账户。 */
object AccountIdentityResolver {
    private val tailRegex = Regex("(?:卡号|尾号|信用卡|储蓄卡|借记卡|credit|debit)[^0-9]{0,10}(\\d{4})", RegexOption.IGNORE_CASE)

    fun key(provider: String, text: String, userMappedAccount: String? = null): SourceAccountKey {
        val normalized = text.trim()
        val type = when {
            normalized.contains("信用卡", ignoreCase = true) || normalized.contains("credit", ignoreCase = true) -> InstrumentType.CREDIT
            normalized.contains("储蓄卡", ignoreCase = true) || normalized.contains("借记卡", ignoreCase = true) || normalized.contains("debit", ignoreCase = true) -> InstrumentType.DEBIT
            provider.equals("ALIPAY", true) || provider.equals("WECHAT", true) -> InstrumentType.WALLET
            else -> InstrumentType.UNKNOWN
        }
        val tail = tailRegex.find(normalized)?.groupValues?.getOrNull(1)
        return SourceAccountKey(provider, type, tail, userMappedAccount)
    }

    fun compare(left: SourceAccountKey, right: SourceAccountKey): AccountComparison {
        if (left.provider != right.provider && left.instrumentType == InstrumentType.WALLET && right.instrumentType == InstrumentType.WALLET) {
            return AccountComparison.CHANNEL_CONFLICT
        }
        if (left.cardTail != null && right.cardTail != null && left.cardTail != right.cardTail) {
            return AccountComparison.ACCOUNT_CONFLICT
        }
        if (left.cardTail != null && right.cardTail != null && left.instrumentType != InstrumentType.UNKNOWN &&
            right.instrumentType != InstrumentType.UNKNOWN && left.instrumentType != right.instrumentType
        ) return AccountComparison.ACCOUNT_CONFLICT
        if (left.userMappedAccount != null && right.userMappedAccount != null && left.userMappedAccount != right.userMappedAccount) {
            return AccountComparison.ACCOUNT_CONFLICT
        }
        return if (left.cardTail != null && right.cardTail != null) AccountComparison.MATCH else AccountComparison.UNKNOWN
    }
}

data class CoverageInterval(
    val accountId: String,
    val dataKind: String,
    val start: LocalDate,
    val end: LocalDate,
    val certainty: CoverageCertainty,
)

object CoverageResolver {
    fun gaps(intervals: List<CoverageInterval>, accountId: String, dataKind: String, requestedStart: LocalDate, requestedEnd: LocalDate): List<Pair<LocalDate, LocalDate>> {
        require(!requestedEnd.isBefore(requestedStart)) { "INVALID_DATE_RANGE" }
        val selected = intervals.filter { it.accountId == accountId && it.dataKind == dataKind }
            .sortedBy { it.start }
        val result = ArrayList<Pair<LocalDate, LocalDate>>()
        var cursor = requestedStart
        for (interval in selected) {
            if (interval.end.isBefore(cursor) || interval.start.isAfter(requestedEnd)) continue
            val start = maxOf(interval.start, requestedStart)
            if (start.isAfter(cursor)) result += cursor to minOf(start.minusDays(1), requestedEnd)
            val next = interval.end.plusDays(1)
            if (next.isAfter(cursor)) cursor = next
            if (cursor.isAfter(requestedEnd)) break
        }
        if (!cursor.isAfter(requestedEnd)) result += cursor to requestedEnd
        return result
    }
}

data class PaymentFact(
    val rawId: String,
    val originalOrderType: String,
    val currentStatus: OrderStatus,
    val postingTruth: PostingTruth,
    val proof: Set<String>,
    val needsReview: Boolean,
)

/** 统一候选与确认使用的付款事实判定。 */
object PaymentFactResolver {
    fun resolve(row: TransactionSummaryRow, hasPostedEvidence: Boolean = false): PaymentFact {
        val status = row.status.trim()
        val orderStatus = when {
            status.contains("已全额退款") || status.contains("全额退款") -> OrderStatus.FULLY_REFUNDED
            status.contains("已部分退款") || status.contains("部分退款") -> OrderStatus.PARTIALLY_REFUNDED
            status.contains("关闭") -> OrderStatus.CLOSED
            status.isBlank() -> OrderStatus.UNKNOWN
            else -> OrderStatus.OPEN
        }
        val proof = linkedSetOf<String>()
        if (row.direction == "OUT") proof += "OUT_POSTING"
        if (hasPostedEvidence) proof += "BANK_POSTING"
        if (row.nativeId?.isNotBlank() == true) proof += "ORDER_ID"
        val posted = when {
            hasPostedEvidence -> PostingTruth.POSTED
            row.direction == "OUT" && orderStatus == OrderStatus.OPEN -> PostingTruth.POSTED
            row.direction == "OUT" -> PostingTruth.UNKNOWN
            else -> PostingTruth.NOT_POSTED
        }
        return PaymentFact(
            rawId = row.eventId,
            originalOrderType = row.eventType,
            currentStatus = orderStatus,
            postingTruth = posted,
            proof = proof,
            needsReview = posted == PostingTruth.UNKNOWN,
        )
    }

    fun resolve(event: NormalizedEventEntity, hasPostedEvidence: Boolean = false): PaymentFact =
        resolve(TransactionSummaryRow(
            eventId = event.eventId,
            providerId = event.providerId,
            amountDecimal = event.amountDecimal,
            currency = event.currency,
            direction = event.direction,
            status = event.status,
            eventType = event.eventType,
            quality = event.quality,
            occurredAtText = event.occurredAtText,
            selfTransferDecision = null,
            merchant = event.merchant,
            product = event.product,
            note = event.note,
            transactionType = event.transactionType,
            sourceCategory = event.sourceCategory,
            paymentMethod = event.paymentMethod,
            nativeId = event.nativeId,
        ), hasPostedEvidence)
}

class LedgerValidationException(val code: String, message: String = code) : IllegalArgumentException(message)
