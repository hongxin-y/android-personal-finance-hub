package com.relos.personalfinance.data

import android.database.sqlite.SQLiteConstraintException
import androidx.room.Entity
import androidx.room.Index
import androidx.room.PrimaryKey
import androidx.room.withTransaction
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.withContext
import java.math.BigDecimal
import java.time.DateTimeException
import java.time.LocalDate
import java.time.LocalTime
import java.time.ZoneOffset
import java.time.temporal.ChronoUnit
import kotlin.math.abs

/**
 * 用户**手动确认**的两种关联关系（v0.5）。
 *
 * 语义（数据层契约，UI 只负责选择与展示）：
 * - [REFUND]：`primary` = 原消费（OUT），`secondary` = 退款入账（IN）。
 *   一笔退款只能属于一笔消费；一笔消费可以有多次部分退款，合计不得超过原消费金额。
 *   已确认抵扣的退款**不计收入**，净支出归原消费所在月份。
 * - [SAME_TRANSACTION]：`primary` = 钱包规范记录（支付宝/微信），`secondary` = 招商银行流水。
 *   银行流水只是原始资金来源，常规列表隐藏，收入/支出只计钱包一次。
 *
 * 两种关系都是可逆的（[ReconciliationRepository.unlink]），取消后列表与统计立刻恢复原样。
 * 任何金额/时间相近都**只是候选**，绝不会自动确认。
 */
enum class LinkKind(val label: String) {
    /** 退款抵扣：把退款入账抵扣到原消费。 */
    REFUND("退款抵扣"),

    /** 同一笔交易：支付宝/微信记录与招商银行流水是同一次资金移动。 */
    SAME_TRANSACTION("同一笔交易"),
    ;

    companion object {
        /** 只接受契约内的两个稳定 ID；未知值返回 null（不猜）。 */
        fun fromIdOrNull(id: String?): LinkKind? = entries.firstOrNull { it.name == id }
    }
}

/**
 * 已确认的关联行（v0.5，Room 表 `event_links`）。
 *
 * - 纯加法表：不改写任何既有事件/金额/方向/状态/质量/指纹/来源/分类；
 * - `(kind, secondaryEventId)` 唯一：一笔退款只能属于一笔消费，一笔银行流水只能配一次；
 * - 「每个事件最多一个 [LinkKind.SAME_TRANSACTION] 配对」由仓库在同一个事务里校验，
 *   避免链式配对把三笔记录串成一笔（部分唯一索引 Room 无法在实体里声明）。
 */
@Entity(
    tableName = "event_links",
    indices = [
        Index(value = ["kind", "secondaryEventId"], unique = true),
        Index(value = ["primaryEventId"]),
    ],
)
data class EventLinkEntity(
    @PrimaryKey val linkId: String,
    /** [LinkKind] 的稳定 ID。 */
    val kind: String,
    val primaryEventId: String,
    val secondaryEventId: String,
    val createdAtEpochMs: Long,
)

/**
 * 一条**候选**（不是确认）。候选只是建议，展示证据让用户自己判断：
 * - 未经确认的候选**绝不**改变列表或统计；
 * - [reasons] 只复述真实存在的线索（金额/时间/订单号/商户/支付方式/状态原文），
 *   不给概率、不说「很可能」。
 */
data class LinkCandidate(
    val event: EventWithProvenance,
    val reasons: List<String>,
)

/** 详情页里已确认的关联：关联本身 + 对方的原始富字段投影（不递归展开对方的关系）。 */
data class LinkedTransaction(
    val link: EventLinkEntity,
    val event: EventWithProvenance,
)

/**
 * 关联操作的**可理解错误**（中文），供 UI 直接展示。
 *
 * 触发场景：金额超额、币种不同、退款早于消费、状态不可信、记录已被占用、
 * 本人互转标记冲突、日期无法确认等。抛出时事务已回滚，**不会部分写入**。
 */
class ReconciliationException(message: String) : IllegalStateException(message)

/** 关联表的紧凑投影（不含创建时间），用于候选过滤与占用判断。 */
data class EventLinkRow(
    val linkId: String,
    val kind: String,
    val primaryEventId: String,
    val secondaryEventId: String,
)

/** 退款关联的紧凑投影：只带判定/累加需要的字段（金额是原始十进制文本，绝不用 REAL）。 */
data class RefundLinkRow(
    val linkId: String,
    val primaryEventId: String,
    val secondaryEventId: String,
    val amountDecimal: String,
    val currency: String,
)

/**
 * 候选查询用的紧凑行：只取判定需要的字段，避免把全部原始证据读进内存。
 * 最终命中的候选才会再按 eventId 取完整 [EventWithProvenance]。
 */
data class LinkCandidateRow(
    val eventId: String,
    val providerId: String,
    val direction: String,
    val amountDecimal: String,
    val currency: String,
    val status: String,
    val eventType: String,
    val quality: String,
    val occurredAtText: String,
    val nativeId: String?,
    val merchant: String,
    val product: String,
    val note: String,
    val paymentMethod: String,
    val selfTransferDecision: String?,
)

/**
 * 账单时间的**保守**解析：能确认才返回，不能确认一律 null（不猜日期）。
 *
 * 支持 `yyyy-MM-dd HH:mm:ss`、`yyyy-MM-dd HH:mm`、`yyyy-MM-dd`、`yyyy/MM/dd`、
 * `yyyy年MM月dd日`、紧凑 `yyyyMMdd`。招商银行流水常**只有日期没有时刻**：
 * 这种记录 [time] 为 null，时间比较自动退化成「按天」比较（见 [notEarlierThan] / [withinDays]），
 * 因此同一天的退款不会被误判成「早于消费」。
 */
data class EventInstant(val date: LocalDate, val time: LocalTime?) {
    val hasTimeOfDay: Boolean get() = time != null

    /** UTC 毫秒（只用于求差，不落库、不展示）。 */
    val epochMillis: Long
        get() = date.toEpochDay() * 86_400_000L + (time?.toSecondOfDay()?.toLong() ?: 0L) * 1_000L

    /** 本时间是否不早于 [other]：双方都有时刻才比到秒，否则只比日期。 */
    fun notEarlierThan(other: EventInstant): Boolean =
        if (hasTimeOfDay && other.hasTimeOfDay) epochMillis >= other.epochMillis else date >= other.date

    /** 与 [other] 的时间差是否在 [days] 天内（任一方无时刻时按天差比较）。 */
    fun withinDays(other: EventInstant, days: Long): Boolean =
        if (hasTimeOfDay && other.hasTimeOfDay) {
            Math.abs(epochMillis - other.epochMillis) <= days * 86_400_000L
        } else {
            Math.abs(ChronoUnit.DAYS.between(date, other.date)) <= days
        }
}

object EventTimeParser {
    private val COMPACT = Regex("^(\\d{4})(\\d{2})(\\d{2})$")
    private val DATE_TIME =
        Regex("^(\\d{4})-(\\d{1,2})-(\\d{1,2})(?:[ T](\\d{1,2}):(\\d{2})(?::(\\d{2}))?)?$")

    /** 解析失败、日期不存在（如 2 月 30 日）、空串一律返回 null。 */
    fun parse(text: String): EventInstant? {
        val raw = text.trim()
        if (raw.isEmpty()) return null
        val normalized = raw
            .replace('年', '-')
            .replace('月', '-')
            .replace("日", "")
            .replace('/', '-')
            .replace('T', ' ')
            .trim()
        COMPACT.find(normalized)?.let { match ->
            val date = dateOf(match.groupValues[1], match.groupValues[2], match.groupValues[3])
                ?: return null
            return EventInstant(date, null)
        }
        val match = DATE_TIME.find(normalized) ?: return null
        val date = dateOf(match.groupValues[1], match.groupValues[2], match.groupValues[3]) ?: return null
        if (match.groupValues[4].isEmpty()) return EventInstant(date, null)
        val time = try {
            LocalTime.of(
                match.groupValues[4].toInt(),
                match.groupValues[5].toInt(),
                match.groupValues[6].takeIf { it.isNotEmpty() }?.toInt() ?: 0,
            )
        } catch (_: DateTimeException) {
            return null
        }
        return EventInstant(date, time)
    }

    private fun dateOf(year: String, month: String, day: String): LocalDate? = try {
        LocalDate.of(year.toInt(), month.toInt(), day.toInt())
    } catch (_: DateTimeException) {
        null
    }
}

/**
 * 关联判定的**唯一**实现（纯函数，无数据库/Android 依赖）。
 *
 * 判定顺序与口径与 [StatementFlowEligibility] 保持一致，只加两处 v0.5 的明确例外：
 * 1. 退款关联的**原消费**：`status = 已退款/退款成功` 或 `eventType = REFUND` 但方向是 OUT
 *    时，[StatementFlowEligibility] 会判成不可信；用户手动确认关联后按净支出计入，
 *    这个例外**只在已确认关联时**生效（见 [refundParentAmount]）。
 *    失败/取消/关闭/待处理/待复核/部分成功等仍然一律拒绝，**不改质量字段**。
 * 2. 招商银行流水只有日期没有时刻：时间比较退化为按天比较。
 */
object ReconciliationRules {
    /** 同一笔交易的时间窗（天）。 */
    const val SAME_TRANSACTION_WINDOW_DAYS = 7L

    /** 退款的时间窗（天）。 */
    const val REFUND_WINDOW_DAYS = 365L

    fun isWalletProvider(providerId: String): Boolean =
        providerId == ProviderKey.ALIPAY.name || providerId == ProviderKey.WECHAT.name

    fun isBankProvider(providerId: String): Boolean = providerId == ProviderKey.CMB.name

    fun instant(occurredAtText: String): EventInstant? = EventTimeParser.parse(occurredAtText)

    fun amount(text: String): BigDecimal? = StatementFlowEligibility.parseAmount(text)

    fun formatAmount(value: BigDecimal): String = TransactionSummaryCalculator.formatDecimal(value)

    fun rowOf(event: NormalizedEventEntity, selfTransferDecision: String? = null): TransactionSummaryRow =
        TransactionSummaryRow(
            eventId = event.eventId,
            providerId = event.providerId,
            amountDecimal = event.amountDecimal,
            currency = event.currency,
            direction = event.direction,
            status = event.status,
            eventType = event.eventType,
            quality = event.quality,
            occurredAtText = event.occurredAtText,
            selfTransferDecision = selfTransferDecision,
        )

    fun rowOf(row: LinkCandidateRow): TransactionSummaryRow = TransactionSummaryRow(        eventId = row.eventId,
        providerId = row.providerId,
        amountDecimal = row.amountDecimal,
        currency = row.currency,
        direction = row.direction,
        status = row.status,
        eventType = row.eventType,
        quality = row.quality,
        occurredAtText = row.occurredAtText,
        selfTransferDecision = row.selfTransferDecision,
    )

    /** 事件实体 -> 候选紧凑行（候选比较用，不读原始证据富字段）。 */
    fun candidateRowOf(
        event: NormalizedEventEntity,
        selfTransferDecision: String? = null,
    ): LinkCandidateRow = LinkCandidateRow(
        eventId = event.eventId,
        providerId = event.providerId,
        direction = event.direction,
        amountDecimal = event.amountDecimal,
        currency = event.currency,
        status = event.status,
        eventType = event.eventType,
        quality = event.quality,
        occurredAtText = event.occurredAtText,
        nativeId = event.nativeId,
        merchant = event.merchant,
        product = event.product,
        note = event.note,
        paymentMethod = event.paymentMethod,
        selfTransferDecision = selfTransferDecision,
    )

    /**
     * 退款关联的**原消费**是否有效：返回可抵扣的原消费金额，null = 不可信（拒绝关联）。
     *
     * 与 [StatementFlowEligibility.evaluate] 的区别只有一处：方向 OUT 但状态写着退款
     * （`已退款` / `退款成功`）或 `eventType = REFUND` 的记录，在**用户手动确认**后
     * 被视为有效原消费（净支出 = 原支出 − 退款）。矛盾词（失败/取消/关闭/待/处理中/
     * 未成功/部分…）与 `NEEDS_REVIEW` 仍然一律拒绝。
     */
    fun refundParentAmount(row: TransactionSummaryRow): BigDecimal? {
        if (row.quality == DataQuality.NEEDS_REVIEW.name) return null
        if (row.direction != "OUT") return null
        val amount = amount(row.amountDecimal) ?: return null
        if (amount.signum() <= 0) return null
        if (row.currency.isBlank()) return null
        val status = row.status.trim()
        val completed = StatementFlowEligibility.isExplicitlyCompleted(status)
        val bankAbsentStatus = status == StatementFlowEligibility.CMB_ABSENT_STATUS &&
            row.providerId == ProviderKey.CMB.name
        val refundWording = status.contains("退款") || row.eventType == "REFUND"
        val allowedByRefundWording = refundWording && status.isNotEmpty() &&
            !StatementFlowEligibility.containsContradictoryWording(status)
        if (!completed && !bankAbsentStatus && !allowedByRefundWording) return null
        return amount
    }

    /** 退款入账是否有效：必须成功入账、金额 > 0、方向 IN、币种非空。 */
    fun refundSecondaryAmount(row: TransactionSummaryRow): BigDecimal? {
        val eligible = StatementFlowEligibility.evaluate(row) ?: return null
        return if (eligible.direction == FlowDirection.IN) eligible.amount else null
    }

    /** 同一笔交易（钱包 ↔ 银行）两侧都要求：方向明确、金额 > 0、状态有效、质量可信。 */
    fun sameTransactionAmount(row: TransactionSummaryRow): BigDecimal? =
        StatementFlowEligibility.evaluate(row)?.amount

    /** 状态文本里是否出现退款字样（用于候选理由，不做任何推断）。 */
    fun mentionsRefund(row: TransactionSummaryRow): Boolean =
        row.status.contains("退款") || row.eventType == "REFUND" || row.direction == "IN" &&
            row.status.contains("退")
}

/**
 * v0.5 关联仓库：候选建议、手动确认、取消关联、详情读取。
 *
 * 硬约束：
 * - **绝不自动确认**：金额/时间相近只产生候选，用户不确认就完全不改变列表与统计；
 * - 所有写入都在 `Room.withTransaction` 里先校验再插入，任何校验失败都抛
 *   [ReconciliationException]（中文），事务回滚，**不会部分写入**；
 * - 绝不删除或改写任何原始事件：取消关联只删 `event_links` 行；
 * - 已标记本人互转（`SELF`）的记录不可匹配；已有任何关联的记录不可改成 `SELF`
 *   （见 [TransactionRepository.setSelfTransfer]）；
 * - 银行影子（[LinkKind.SAME_TRANSACTION] 的 secondary）不能再成为退款关联的任何一侧，
 *   避免同一笔钱既被去重又被退款抵扣两次。
 */
class ReconciliationRepository(
    private val database: FinanceDatabase,
) {
    private val clock: () -> Long = System::currentTimeMillis

    /**
     * 候选（建议）列表：**只读**，不写库、不改统计。
     *
     * @param anchorEventId 任意一侧的记录；退款按方向自动决定 primary/secondary，
     *   同一笔交易按 provider 自动决定钱包/银行（UI 也会按同样规则组装）。
     * @param search 只查商户/商品/备注/支付方式（大小写不敏感的字面子串）。
     * @param limit 候选上限（默认 30），按证据强度 + 时间接近排序。
     *
     * 过滤：同币种、方向相反（退款）或同向同金额（同一笔交易）、金额 > 0、
     * 状态按 [StatementFlowEligibility] 可信、退款不早于消费且不超过剩余可抵扣额度、
     * 时间窗内（同一笔 ≤7 天，退款 ≤365 天）、日期无法确认的不出现在候选里。
     */
    suspend fun candidates(
        anchorEventId: String,
        kind: LinkKind,
        search: String = "",
        limit: Int = 30,
    ): List<LinkCandidate> = withContext(Dispatchers.IO) {
        if (limit <= 0 || anchorEventId.isBlank()) return@withContext emptyList()
        val dao = database.dao()
        val anchor = dao.eventById(anchorEventId) ?: return@withContext emptyList()
        val decision = dao.eventTransfer(anchorEventId)?.decision
        if (SelfTransferDecision.fromIdOrNull(decision) == SelfTransferDecision.SELF) {
            return@withContext emptyList()
        }
        val anchorRow = ReconciliationRules.rowOf(anchor, decision)
        val anchorCandidateRow = ReconciliationRules.candidateRowOf(anchor, decision)
        val anchorInstant = ReconciliationRules.instant(anchorRow.occurredAtText)
            ?: return@withContext emptyList()
        val anchorAmount = ReconciliationRules.amount(anchorRow.amountDecimal)
            ?: return@withContext emptyList()
        if (anchorAmount.signum() <= 0) return@withContext emptyList()

        val links = dao.allEventLinks()
        val sameLinks = links.filter { it.kind == LinkKind.SAME_TRANSACTION.name }
        val refundLinks = links.filter { it.kind == LinkKind.REFUND.name }
        val shadowIds = sameLinks.map { it.secondaryEventId }.toSet()
        val sameParticipants = sameLinks.flatMap { listOf(it.primaryEventId, it.secondaryEventId) }.toSet()
        val refundParticipants = refundLinks.flatMap { listOf(it.primaryEventId, it.secondaryEventId) }.toSet()
        val refundSecondaryIds = refundLinks.map { it.secondaryEventId }.toSet()
        val refundRows = dao.refundLinkRows()

        // 银行影子不能参与任何关联：既不能当退款的原消费/退款，也不能再配一次。
        if (anchorEventId in shadowIds) return@withContext emptyList()

        val targetDirection: String
        val targetProviderId: String
        val excludedProviderId: String
        var refundRemaining: BigDecimal? = null
        var anchorRefundAmount: BigDecimal? = null
        when (kind) {
            LinkKind.REFUND -> {
                if (anchorRow.direction == "OUT") {
                    // anchor 是原消费，找退款入账。
                    val parent = ReconciliationRules.refundParentAmount(anchorRow)
                        ?: return@withContext emptyList()
                    val used = refundedAmount(
                        refundRows.filter { it.primaryEventId == anchorEventId },
                        anchorRow.currency,
                    )
                    val remaining = parent.subtract(used)
                    if (remaining.signum() <= 0) return@withContext emptyList()
                    refundRemaining = remaining
                    targetDirection = "IN"
                } else if (anchorRow.direction == "IN") {
                    // anchor 是退款入账，找原消费。
                    anchorRefundAmount = ReconciliationRules.refundSecondaryAmount(anchorRow)
                        ?: return@withContext emptyList()
                    if (anchorEventId in refundSecondaryIds) return@withContext emptyList()
                    targetDirection = "OUT"
                } else {
                    return@withContext emptyList()
                }
                targetProviderId = ""
                excludedProviderId = ""
            }

            LinkKind.SAME_TRANSACTION -> {
                if (anchorEventId in sameParticipants) return@withContext emptyList()
                if (ReconciliationRules.sameTransactionAmount(anchorRow) == null) {
                    return@withContext emptyList()
                }
                when {
                    ReconciliationRules.isBankProvider(anchor.providerId) -> {
                        // 银行流水不能同时参与退款关联。
                        if (anchorEventId in refundParticipants) return@withContext emptyList()
                        targetDirection = anchorRow.direction
                        targetProviderId = ""
                        excludedProviderId = ProviderKey.CMB.name
                    }

                    ReconciliationRules.isWalletProvider(anchor.providerId) -> {
                        targetDirection = anchorRow.direction
                        targetProviderId = ProviderKey.CMB.name
                        excludedProviderId = ""
                    }

                    else -> return@withContext emptyList()
                }
            }
        }

        val rows = dao.candidateRows(
            currency = anchorRow.currency.trim(),
            direction = targetDirection,
            providerId = targetProviderId,
            excludeProviderId = excludedProviderId,
            search = search.trim(),
            scanLimit = CANDIDATE_SCAN_LIMIT,
        )

        val scored = ArrayList<ScoredCandidate>()
        for (row in rows) {
            if (row.eventId == anchorEventId) continue
            if (row.eventId in shadowIds) continue
            if (SelfTransferDecision.fromIdOrNull(row.selfTransferDecision) == SelfTransferDecision.SELF) continue
            val candidateRow = ReconciliationRules.rowOf(row)
            val amount = ReconciliationRules.amount(candidateRow.amountDecimal) ?: continue
            if (amount.signum() <= 0) continue
            val candidateInstant = ReconciliationRules.instant(candidateRow.occurredAtText) ?: continue

            when (kind) {
                LinkKind.REFUND -> {
                    if (anchorRow.direction == "OUT") {
                        if (ReconciliationRules.refundSecondaryAmount(candidateRow) == null) continue
                        if (row.eventId in refundSecondaryIds) continue
                        if (!candidateInstant.notEarlierThan(anchorInstant)) continue
                        if (!candidateInstant.withinDays(anchorInstant, ReconciliationRules.REFUND_WINDOW_DAYS)) continue
                        if (amount > refundRemaining!!) continue
                    } else {
                        if (ReconciliationRules.refundParentAmount(candidateRow) == null) continue
                        if (!anchorInstant.notEarlierThan(candidateInstant)) continue
                        if (!anchorInstant.withinDays(candidateInstant, ReconciliationRules.REFUND_WINDOW_DAYS)) continue
                        val used = refundedAmount(
                            refundRows.filter { it.primaryEventId == row.eventId },
                            candidateRow.currency,
                        )
                        if (used.add(anchorRefundAmount!!) > amount) continue
                    }
                }

                LinkKind.SAME_TRANSACTION -> {
                    if (row.eventId in sameParticipants) continue
                    if (ReconciliationRules.sameTransactionAmount(candidateRow) == null) continue
                    if (row.providerId == ProviderKey.CMB.name && row.eventId in refundParticipants) continue
                    if (amount.compareTo(anchorAmount) != 0) continue
                    if (!candidateInstant.withinDays(anchorInstant, ReconciliationRules.SAME_TRANSACTION_WINDOW_DAYS)) continue
                }
            }

            val evidence = evidenceOf(anchorCandidateRow, row, kind, anchorInstant, candidateInstant)
            scored += ScoredCandidate(row, evidence.reasons, evidence.score, anchorInstant, candidateInstant)
        }

        val chosen = scored
            .sortedWith(
                compareByDescending<ScoredCandidate> { it.score }
                    .thenBy { abs(it.candidateInstant.epochMillis - it.anchorInstant.epochMillis) }
                    .thenBy { it.row.occurredAtText }
                    .thenBy { it.row.eventId },
            )
            .take(limit)

        val ids = chosen.map { it.row.eventId }
        if (ids.isEmpty()) return@withContext emptyList()
        val projections = dao.eventsWithProvenanceByIds(ids).associateBy { it.eventId }
        chosen.mapNotNull { scoredCandidate ->
            projections[scoredCandidate.row.eventId]?.let { event ->
                LinkCandidate(event, scoredCandidate.reasons)
            }
        }
    }

    /**
     * 手动确认一条关联，返回 `linkId`。
     *
     * 独立校验（不只信候选结果）：方向、币种、金额、状态、时间、占用情况、本人互转冲突、
     * 退款合计额度都在同一个事务里重新判定；任何一项失败抛 [ReconciliationException]。
     */
    suspend fun confirm(
        kind: LinkKind,
        primaryEventId: String,
        secondaryEventId: String,
    ): String = withContext(Dispatchers.IO) {
        if (primaryEventId.isBlank() || secondaryEventId.isBlank()) {
            throw ReconciliationException("请选择要关联的两笔记录")
        }
        if (primaryEventId == secondaryEventId) {
            throw ReconciliationException("不能把一笔记录与它自己关联")
        }
        database.withTransaction {
            val dao = database.dao()
            val primary = dao.eventById(primaryEventId)
                ?: throw ReconciliationException("找不到主记录，可能已被删除；请刷新列表后重试")
            val secondary = dao.eventById(secondaryEventId)
                ?: throw ReconciliationException("找不到要关联的记录，可能已被删除；请刷新列表后重试")
            // 同一对记录重复确认：先判重，避免被后续校验误报成"已占用"。
            val linkId = linkIdOf(kind, primaryEventId, secondaryEventId)
            if (dao.eventLink(linkId) != null) {
                throw ReconciliationException("该关联已存在，无需重复确认")
            }
            val primaryDecision = dao.eventTransfer(primaryEventId)?.decision
            val secondaryDecision = dao.eventTransfer(secondaryEventId)?.decision
            requireNotSelfMarked(primaryDecision, "主记录")
            requireNotSelfMarked(secondaryDecision, "要关联的记录")

            val primaryRow = ReconciliationRules.rowOf(primary, primaryDecision)
            val secondaryRow = ReconciliationRules.rowOf(secondary, secondaryDecision)
            when (kind) {
                LinkKind.REFUND -> validateRefund(dao, primaryRow, secondaryRow)
                LinkKind.SAME_TRANSACTION -> validateSameTransaction(dao, primaryRow, secondaryRow)
            }

            val link = EventLinkEntity(
                linkId = linkId,
                kind = kind.name,
                primaryEventId = primaryEventId,
                secondaryEventId = secondaryEventId,
                createdAtEpochMs = clock(),
            )
            try {
                dao.insertEventLink(link)
            } catch (_: SQLiteConstraintException) {
                throw ReconciliationException("该关联与已有关系冲突，请刷新后重试")
            }
            linkId
        }
    }

    /**
     * 取消关联：只删除 `event_links` 行，恢复列表与统计；原始事件一条都不删。
     * 不存在的 `linkId` 视为已取消（幂等），不抛错。
     */
    suspend fun unlink(linkId: String) {
        if (linkId.isBlank()) return
        withContext(Dispatchers.IO) {
            database.withTransaction { database.dao().deleteEventLink(linkId) }
        }
    }

    /**
     * 详情页的已确认关联（两个方向都会返回）。对方记录返回**原始富字段**投影，
     * 便于查看来源（订单号/账单文件名），但**不递归**展开对方自己的关联。
     */
    fun observeLinks(eventId: String): Flow<List<LinkedTransaction>> =
        database.dao().eventLinksOf(eventId).map { links ->
            val dao = database.dao()
            links.mapNotNull { link ->
                val otherId = if (link.primaryEventId == eventId) link.secondaryEventId else link.primaryEventId
                dao.eventWithProvenanceById(otherId)?.let { LinkedTransaction(link, it) }
            }
        }

    // ------------------------------------------------------------- 校验

    private suspend fun validateRefund(
        dao: FinanceDao,
        primary: TransactionSummaryRow,
        secondary: TransactionSummaryRow,
    ) {
        if (primary.direction != "OUT") {
            throw ReconciliationException(
                "退款关联的原消费必须是支出记录，当前方向是${directionLabel(primary.direction)}",
            )
        }
        if (secondary.direction != "IN") {
            throw ReconciliationException(
                "退款关联的另一侧必须是入账记录，当前方向是${directionLabel(secondary.direction)}",
            )
        }
        if (primary.currency.isBlank() || secondary.currency.isBlank() ||
            !primary.currency.trim().equals(secondary.currency.trim(), ignoreCase = true)
        ) {
            throw ReconciliationException(
                "币种不同（${primary.currency.ifBlank { "空" }} / ${secondary.currency.ifBlank { "空" }}），" +
                    "不做汇率换算，不能关联",
            )
        }
        val parentAmount = ReconciliationRules.refundParentAmount(primary)
            ?: throw ReconciliationException(
                "原消费的状态「${primary.status.ifBlank { "空" }}」不可信" +
                    "（失败/取消/关闭/待处理/待复核等），不能作为退款关联的原消费",
            )
        val refundAmount = ReconciliationRules.refundSecondaryAmount(secondary)
            ?: throw ReconciliationException(
                "退款记录必须成功入账且金额大于 0（当前状态「${secondary.status.ifBlank { "空" }}」），不能关联",
            )
        val parentInstant = ReconciliationRules.instant(primary.occurredAtText)
            ?: throw ReconciliationException("原消费的日期「${primary.occurredAtText}」无法确认，不能关联退款")
        val refundInstant = ReconciliationRules.instant(secondary.occurredAtText)
            ?: throw ReconciliationException("退款记录的日期「${secondary.occurredAtText}」无法确认，不能关联")
        if (!refundInstant.notEarlierThan(parentInstant)) {
            throw ReconciliationException("退款时间不能早于原消费时间")
        }
        if (!refundInstant.withinDays(parentInstant, ReconciliationRules.REFUND_WINDOW_DAYS)) {
            throw ReconciliationException(
                "退款与原消费相隔超过 ${ReconciliationRules.REFUND_WINDOW_DAYS} 天，不视为同一笔消费的退款",
            )
        }
        if (dao.eventLinkCountOfKind(secondary.eventId, LinkKind.REFUND.name) > 0) {
            throw ReconciliationException("这笔退款已关联到其他消费，请先取消原关联")
        }
        val shadowIds = dao.allEventLinks()
            .filter { it.kind == LinkKind.SAME_TRANSACTION.name }
            .map { it.secondaryEventId }
            .toSet()
        if (primary.eventId in shadowIds || secondary.eventId in shadowIds) {
            throw ReconciliationException("这笔招商银行流水已作为钱包记录的资金来源，不能再参与退款关联")
        }
        val used = refundedAmount(dao.refundLinksOfEvent(primary.eventId), primary.currency)
        val total = used.add(refundAmount)
        if (total > parentAmount) {
            throw ReconciliationException(
                "退款合计 ${ReconciliationRules.formatAmount(total)} 超过原消费 " +
                    "${ReconciliationRules.formatAmount(parentAmount)}，请核对金额或先取消已有退款关联",
            )
        }
    }

    private suspend fun validateSameTransaction(
        dao: FinanceDao,
        primary: TransactionSummaryRow,
        secondary: TransactionSummaryRow,
    ) {
        if (!ReconciliationRules.isWalletProvider(primary.providerId)) {
            throw ReconciliationException("「同一笔交易」的主记录必须是支付宝/微信记录（规范展示记录）")
        }
        if (secondary.providerId != ProviderKey.CMB.name) {
            throw ReconciliationException("「同一笔交易」的另一侧必须是招商银行流水（原始资金来源）")
        }
        if (primary.direction != secondary.direction) {
            throw ReconciliationException(
                "方向不同（${directionLabel(primary.direction)} / ${directionLabel(secondary.direction)}），" +
                    "不能是同一笔交易",
            )
        }
        if (primary.currency.isBlank() || secondary.currency.isBlank() ||
            !primary.currency.trim().equals(secondary.currency.trim(), ignoreCase = true)
        ) {
            throw ReconciliationException(
                "币种不同（${primary.currency.ifBlank { "空" }} / ${secondary.currency.ifBlank { "空" }}），" +
                    "不做汇率换算，不能关联",
            )
        }
        val primaryAmount = ReconciliationRules.sameTransactionAmount(primary)
            ?: throw ReconciliationException(
                "钱包记录的状态「${primary.status.ifBlank { "空" }}」不可信，不能作为规范记录",
            )
        val secondaryAmount = ReconciliationRules.sameTransactionAmount(secondary)
            ?: throw ReconciliationException(
                "银行流水的状态「${secondary.status.ifBlank { "空" }}」不可信，不能关联",
            )
        if (primaryAmount.compareTo(secondaryAmount) != 0) {
            throw ReconciliationException(
                "金额不同（${ReconciliationRules.formatAmount(primaryAmount)} / " +
                    "${ReconciliationRules.formatAmount(secondaryAmount)}），同一笔交易必须金额完全一致",
            )
        }
        val primaryInstant = ReconciliationRules.instant(primary.occurredAtText)
            ?: throw ReconciliationException("钱包记录的日期「${primary.occurredAtText}」无法确认，不能关联")
        val secondaryInstant = ReconciliationRules.instant(secondary.occurredAtText)
            ?: throw ReconciliationException("银行流水的日期「${secondary.occurredAtText}」无法确认，不能关联")
        if (!primaryInstant.withinDays(secondaryInstant, ReconciliationRules.SAME_TRANSACTION_WINDOW_DAYS)) {
            throw ReconciliationException(
                "两份记录相隔超过 ${ReconciliationRules.SAME_TRANSACTION_WINDOW_DAYS} 天，不视为同一笔交易",
            )
        }
        if (dao.eventLinkCountOfKind(primary.eventId, LinkKind.SAME_TRANSACTION.name) > 0 ||
            dao.eventLinkCountOfKind(secondary.eventId, LinkKind.SAME_TRANSACTION.name) > 0
        ) {
            throw ReconciliationException("其中一笔记录已参与其他「同一笔交易」配对，不能链式关联")
        }
        if (dao.eventLinkCountOfKind(secondary.eventId, LinkKind.REFUND.name) > 0) {
            throw ReconciliationException("这笔招商银行流水已参与退款关联，不能再作为资金来源配对")
        }
    }

    private fun requireNotSelfMarked(decision: String?, role: String) {
        if (SelfTransferDecision.fromIdOrNull(decision) == SelfTransferDecision.SELF) {
            throw ReconciliationException("$role 已标记为本人账户互转，不能参与关联；请先取消该标记")
        }
    }

    // ------------------------------------------------------------- 证据与排序

    private class Evidence(val reasons: List<String>, val score: Int)

    private class ScoredCandidate(
        val row: LinkCandidateRow,
        val reasons: List<String>,
        val score: Int,
        val anchorInstant: EventInstant,
        val candidateInstant: EventInstant,
    )

    /**
     * 只复述真实存在的线索：金额、时间、订单号、商户/商品原文、支付方式原文、状态原文。
     * 不给概率、不说「很可能」，也不会因为金额/时间相近就说「同一笔」。
     * 同一天、同金额的多笔记录同样都会出现在候选里（绝不自动挑一条确认）。
     */
    private fun evidenceOf(
        anchor: LinkCandidateRow,
        candidate: LinkCandidateRow,
        kind: LinkKind,
        anchorInstant: EventInstant,
        candidateInstant: EventInstant,
    ): Evidence {
        val reasons = ArrayList<String>()
        var score = 0
        val anchorAmount = ReconciliationRules.amount(anchor.amountDecimal)
        val candidateAmount = ReconciliationRules.amount(candidate.amountDecimal)
        if (anchorAmount != null && candidateAmount != null) {
            reasons += if (kind == LinkKind.REFUND) {
                "金额 ${ReconciliationRules.formatAmount(candidateAmount)} ${candidate.currency.trim()}" +
                    "，原消费 ${ReconciliationRules.formatAmount(anchorAmount)} ${anchor.currency.trim()}"
            } else {
                "金额完全相同：${ReconciliationRules.formatAmount(candidateAmount)} ${candidate.currency.trim()}"
            }
        }
        val dayDelta = abs(candidateInstant.date.toEpochDay() - anchorInstant.date.toEpochDay())
        when {
            dayDelta == 0L && anchorInstant.hasTimeOfDay && candidateInstant.hasTimeOfDay -> {
                val minutes = abs(candidateInstant.epochMillis - anchorInstant.epochMillis) / 60_000L
                reasons += "同一天（${anchorInstant.date}），时间相差 ${minutes / 60} 小时 ${minutes % 60} 分"
                score += 15
            }

            dayDelta == 0L -> {
                reasons += "同一天（${anchorInstant.date}）；其中一份账单只有日期没有时刻"
                score += 15
            }

            else -> reasons += "相隔 $dayDelta 天（${anchorInstant.date} / ${candidateInstant.date}）"
        }
        val anchorNative = anchor.nativeId?.trim().orEmpty()
        if (anchorNative.isNotEmpty() && anchorNative == candidate.nativeId?.trim()) {
            reasons += "订单号相同：$anchorNative"
            score += 50
        }
        val anchorMerchant = anchor.merchant.trim()
        if (anchorMerchant.isNotEmpty() && anchorMerchant == candidate.merchant.trim()) {
            reasons += "商户相同：$anchorMerchant"
            score += 30
        }
        val anchorProduct = anchor.product.trim()
        if (anchorProduct.isNotEmpty() && anchorProduct == candidate.product.trim()) {
            reasons += "商品相同：$anchorProduct"
            score += 10
        }
        if (kind == LinkKind.SAME_TRANSACTION) {
            val walletPaymentMethod = if (ReconciliationRules.isWalletProvider(anchor.providerId)) {
                anchor.paymentMethod.trim()
            } else {
                candidate.paymentMethod.trim()
            }
            if (walletPaymentMethod.contains("招商") || walletPaymentMethod.contains("招行") ||
                walletPaymentMethod.contains("CMB", ignoreCase = true)
            ) {
                reasons += "钱包记录的支付方式写着「$walletPaymentMethod」"
                score += 20
            }
        }
        val statusText = if (kind == LinkKind.REFUND) candidate.status.trim() else candidate.status.trim()
        if (statusText.isNotEmpty()) reasons += "对方状态原文：$statusText"
        if (statusText == StatementFlowEligibility.CMB_ABSENT_STATUS) {
            reasons += "招商银行流水没有状态列，按已发生的银行流水处理"
        }
        return Evidence(reasons, score)
    }

    // ------------------------------------------------------------- 工具

    private fun refundedAmount(rows: List<RefundLinkRow>, currency: String): BigDecimal {
        val code = currency.trim()
        return rows.filter { it.currency.trim().equals(code, ignoreCase = true) }
            .fold(BigDecimal.ZERO) { acc, row ->
                acc + (ReconciliationRules.amount(row.amountDecimal) ?: BigDecimal.ZERO)
            }
    }

    private fun directionLabel(direction: String): String = when (direction) {
        "IN" -> "入账"
        "OUT" -> "支出"
        else -> "未知"
    }

    companion object {
        /** 候选扫描上限：先按币种/方向/平台/搜索在 SQL 里过滤，再在内存里判定金额与时间。 */
        const val CANDIDATE_SCAN_LIMIT = 5_000

        /** 关联 ID 由方向与两侧事件确定：同一对记录重复确认会被识别为已存在。 */
        fun linkIdOf(kind: LinkKind, primaryEventId: String, secondaryEventId: String): String =
            "LNK|${kind.name}|$primaryEventId|$secondaryEventId"
    }
}
