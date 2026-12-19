package com.relos.personalfinance.data

import android.database.sqlite.SQLiteConstraintException
import androidx.room.Entity
import androidx.room.Index
import androidx.room.PrimaryKey
import androidx.room.withTransaction
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.withContext
import java.math.BigDecimal
import java.time.DateTimeException
import java.time.LocalDate
import java.time.LocalTime
import java.time.ZoneOffset
import java.time.temporal.ChronoUnit
import java.util.Locale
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

/** 关联的写入来源。旧库没有该列，迁移后按 UNKNOWN 处理并默认保护。 */
enum class LinkOrigin {
    AUTO,
    MANUAL,
    UNKNOWN,
    ;

    companion object {
        fun fromIdOrUnknown(id: String?): LinkOrigin =
            entries.firstOrNull { it.name == id } ?: UNKNOWN
    }
}

/**
 * 已确认的关联行（v0.5，Room 表 `event_links`）。
 *
 * - 纯加法表：不改写任何既有事件/金额/方向/状态/质量/指纹/来源/分类；
 * - `(kind, primaryEventId, secondaryEventId)` 唯一，避免重复写入同一对关系；
 * - 退款「一笔退款只能属于一笔原消费」与跨来源「每笔钱包记录最多关联一笔银行流水、
 *   合并付款多笔钱包合计等于银行流水金额」由仓库在同一个事务里校验。
 */
@Entity(
    tableName = "event_links",
    indices = [
        Index(value = ["kind", "primaryEventId", "secondaryEventId"], unique = true),
        Index(value = ["kind", "secondaryEventId"]),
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
    /** 退款关联是否已累计覆盖原付款金额；只用于“排除全额退款”筛选。 */
    @androidx.room.ColumnInfo(defaultValue = "0") val isFullRefund: Boolean = false,
    /**
     * 关联来源。旧版本没有来源字段，迁移时填 UNKNOWN；重建只能替换明确 AUTO 的行，
     * 从而保护用户手动确认和来源不明的历史关联。
     */
    @androidx.room.ColumnInfo(defaultValue = "'UNKNOWN'") val origin: String = LinkOrigin.UNKNOWN.name,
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
    /**
     * v0.13.10：这条候选**满足了几条自动匹配规则**（同平台 / 同币种 / 同标准店名 /
     * 金额相等 / 退款不早于付款 / 在时间窗内 / 退款已完成 / 同订单号）。
     *
     * 手动核对列表默认按它降序：满足规则越多的排越前 —— 用户要的正是「哪些是
     * 自动匹配本来就会选中的」，而不是让我按一个不透明的分数排序。
     */
    val matchedRules: Int = 0,
    /**
     * v0.13.16：1 对多候选。非空表示这条候选不是「一笔退款」，而是
     * **几笔退款合起来正好抵掉这笔付款**（商户一致 + 金额相加相等）。
     *
     * 出现它时 [event] 只是这组里的第一笔（用于复用列表布局），真正要确认的是
     * 整个 [groupParts]，确认时一并建立多条关联。
     */
    val groupParts: List<EventWithProvenance> = emptyList(),
) {
    /** 这条候选实际覆盖的笔数：普通候选 1，组合候选 ≥ 2。 */
    val partCount: Int get() = if (groupParts.isEmpty()) 1 else groupParts.size
}

/** 详情页里已确认的关联：关联本身 + 对方的原始富字段投影（不递归展开对方的关系）。 */
data class LinkedTransaction(
    val link: EventLinkEntity,
    val event: EventWithProvenance,
)

/**
 * v0.13.5 只读自检：账本里的退款数据是否「本可匹配却没匹配」。
 *
 * 起因：用户在明细里找不到一笔真实存在的退款，怀疑是旧版本导入时把记录写坏了。
 * 重导**不会**修复历史行（重复行直接跳过、不更新），所以必须能一眼看出问题出在
 * 数据还是算法。这里只做统计与抽样，**不写任何数据**。
 *
 * - [refundRowCount]：库里识别为退款的记录总数；
 * - [matchableButUnlinked]：订单根号能对上某笔原消费、但两行之间**没有**关联的数量
 *   （> 0 说明只是还没跑自动匹配，点一次即可，不需要重导）；
 * - [unknownDirectionCount]：方向仍是 UNKNOWN 的退款行 —— 这类行不会进收入/支出任何一栏，
 *   在列表里等于「隐身」，是最典型的旧版本写坏形态；
 * - [rootlessCount]：拿不到订单根号的退款行，只能靠店名/金额/日期，命中率天然低；
 * - [rootlessUnlinkedCount]：既没订单号、又还没关联的退款 —— 自检真正需要提醒的风险项；
 * - [orphanRefundSamples]：把原消费状态写成「交易关闭」却没找到退款的记录（抽样）。
 */
data class RefundDataAudit(
    val refundRowCount: Int = 0,
    val linkedRefundCount: Int = 0,
    val matchableButUnlinked: Int = 0,
    val unknownDirectionCount: Int = 0,
    val rootlessCount: Int = 0,
    val rootlessUnlinkedCount: Int = 0,
    val orphanRefundSamples: List<RefundAuditSample> = emptyList(),
) {
    /** 账本健康：没有可匹配未关联、也没有隐身退款。 */
    val isHealthy: Boolean get() = matchableButUnlinked == 0 && unknownDirectionCount == 0

    /** 有订单号缺失导致的匹配风险（不影响「健康」，但要提示）。 */
    val hasMatchRisk: Boolean get() = rootlessUnlinkedCount > 0

    /** 给 UI 的一句话结论。纯文本，**不要**写 Markdown 标记（界面不渲染）。 */
    fun summary(): String = when {
        refundRowCount == 0 -> "账本里还没有退款记录。"
        !isHealthy -> buildString {
            append("发现 ${matchableButUnlinked + unknownDirectionCount} 笔退款可能需要处理：")
            if (matchableButUnlinked > 0) append("${matchableButUnlinked} 笔能对上原消费但尚未关联；")
            if (unknownDirectionCount > 0) append("${unknownDirectionCount} 笔方向未知（不会出现在收入/支出里）。")
        }
        hasMatchRisk ->
            "退款数据正常：${refundRowCount} 笔退款都已有去向，" +
                "但其中 ${rootlessUnlinkedCount} 笔没有订单号，只能靠店名和金额匹配，命中率偏低。"
        rootlessCount == 0 -> "退款数据正常：${refundRowCount} 笔退款都已有去向。"
        else -> "退款数据正常：${refundRowCount} 笔退款都已有去向（${rootlessCount} 笔无订单号，已按店名和金额匹配成功）。"
    }
}

/** 自检抽样行：只给定位问题需要的最少字段。 */
data class RefundAuditSample(
    val eventId: String,
    val occurredAtText: String,
    val amountDecimal: String,
    val merchant: String,
    val status: String,
    val direction: String,
    val nativeId: String?,
)

/**
 * v0.13.6 账本概况（只读）：确认「我搜的那笔是否本该在库里」。
 *
 * 用户反复搜不到 996，需要先排除「这份账单压根没导进来 / 只导了一部分」这种可能，
 * 而不是继续在匹配算法里猜。
 */
data class LedgerOverview(
    val totalRows: Int = 0,
    val earliest: String? = null,
    val latest: String? = null,
    val byProvider: Map<String, Int> = emptyMap(),
    /** 按月统计（yyyy-MM → 笔数），用来确认「某个月到底导没导进来」。 */
    val byMonth: Map<String, Int> = emptyMap(),
    val refundRows: Int = 0,
    val unknownDirection: Int = 0,
    /** 2026-01-01 至 2026-01-31 之间的行数：用户那笔 996 在 1 月，用来验证是否真的导入了 1 月数据。 */
    val january2026Rows: Int = 0,
) {
    fun summary(): String = if (totalRows == 0) {
        "账本里还没有任何交易。"
    } else {
        "共 $totalRows 笔，最早的 $earliest，最新的 $latest；其中 2026 年 1 月 $january2026Rows 笔；退款 $refundRows 笔，方向未知 $unknownDirection 笔。"
    }

    /**
     * 按月一行，从最早月到最晚月连续输出；**中间缺失的月显示「—」，让「某个月完全没导进来」一眼可见**。
     * 不依赖任何平台 API 之外的库：只用 java.time.YearMonth（minSdk 26 起可用）。
     */
    fun monthLines(): List<String> {
        if (byMonth.isEmpty()) return emptyList()
        val months = byMonth.keys.mapNotNull { runCatching { java.time.YearMonth.parse(it) }.getOrNull() }
        if (months.isEmpty()) {
            return byMonth.entries.sortedBy { it.key }.map { (month, count) -> "$month  $count 笔" }
        }
        val from = months.min()
        val to = months.max()
        val lines = mutableListOf<String>()
        var cursor = from
        while (!cursor.isAfter(to)) {
            val key = cursor.toString()
            val count = byMonth[key]
            lines += if (count == null || count == 0) "$key  —（没有记录）" else "$key  $count 笔"
            cursor = cursor.plusMonths(1)
        }
        return lines
    }
}

/**
 * v0.13.6 单笔退款/消费的完整诊断行（只读）。
 *
 * 用户的原话是「那笔 996 的还在啊，没匹配到」——只统计「有多少笔没配上」不够，
 * 必须能直接看到**这一笔**在库里的每一个字段，才能判断是识别没认出、候选没进来、
 * 还是早就被别的东西占住了。
 */
data class RefundRowDiagnosis(
    val eventId: String,
    val providerId: String,
    val occurredAtText: String,
    val amountDecimal: String,
    val currency: String,
    val direction: String,
    val status: String,
    val eventType: String,
    val quality: String,
    val merchant: String,
    val product: String,
    val nativeId: String?,
    /** 订单根号（退款流水号已被 [ReconciliationRules.refundOrderRoot] 切掉）。 */
    val orderRoot: String,
    /** [RefundRecognition.isRefund] 是否把它当退款。 */
    val recognizedAsRefund: Boolean,
    /** 作为「退款行」能否拿到可抵扣金额；null 说明它进不了候选计算。 */
    val refundAmountUsable: Boolean,
    /** 作为「原消费」能否拿到本金；null 说明它进不了候选计算。 */
    val parentAmountUsable: Boolean,
    /** 已作为退款关联到的原消费 eventId（null = 还没关联）。 */
    val linkedParentEventId: String?,
    /** 以它为原消费、已抵扣的退款笔数。 */
    val linkedChildCount: Int,
    /**
     * 同一订单根号的其它行（不含自己），格式「eventId · 方向 · 金额 · 状态」。
     *
     * 空列表有两种完全不同的含义，必须分开说：要么这笔没订单号，
     * 要么**原消费的订单号和它不一致**（旧版本导入时截断/带制表符/写空）。
     */
    val sameRootRows: List<String> = emptyList(),
    /**
     * v0.13.14：同订单号的每一行「为什么没配成」。
     *
     * 用户的原话是「还是匹配不上，我压根就找不到这笔」——只列出行号没有用，
     * 必须逐行说明是方向不对、被当成跨平台副本、被本人互转占住，还是金额对不上。
     * 空列表 = 库里根本没有第二行用这个订单号（这才是「这笔压根不在库里」的意思）。
     */
    val sameRootVerdicts: List<String> = emptyList(),
    /**
     * v0.13.14：它作为「退款原单」被哪一条条件挡住（null = 没被挡住）。
     */
    val paymentBlockReason: String? = null,
    /**
     * 它能否成为自动匹配的「退款锚点」。非 null 表示被某条硬条件挡住，
     * 文案里直接给出挡住它的那一条，不再是「没匹配上」这种无信息量的话。
     */
    val anchorBlockReason: String? = null,
) {
    /** 一句话说明它为什么没被自动匹配。 */
    fun verdict(): String = when {
        !recognizedAsRefund && linkedParentEventId == null && linkedChildCount == 0 ->
            "没被识别为退款：商户/商品/备注、交易类型、状态、eventType 里都没有退款线索。"
        recognizedAsRefund && !refundAmountUsable ->
            "被识别为退款，但方向不是「收入」（当前 $direction），算不出可抵扣金额，所以进不了候选。"
        recognizedAsRefund && linkedParentEventId != null ->
            "已经关联到原消费 $linkedParentEventId。"
        recognizedAsRefund && anchorBlockReason != null ->
            "是未关联的退款，但它进不了自动匹配：$anchorBlockReason"
        recognizedAsRefund && sameRootRows.isNotEmpty() ->
            "是未关联的退款，订单根号 $orderRoot；库里同号的行见下方，逐行写了为什么没配成。"
        recognizedAsRefund && orderRoot.isEmpty() ->
            "是未关联的退款，且没有订单号：只能靠店名 + 金额 + 日期找原消费，命中率低。"
        recognizedAsRefund ->
            "是未关联的退款，订单根号 $orderRoot；但库里**没有第二行**用这个订单号 —— " +
                "原消费那一行要么没订单号、要么订单号和它不一致，所以只能靠店名匹配。"
        paymentBlockReason != null -> "作为退款原单被挡住：$paymentBlockReason"
        parentAmountUsable -> "作为原消费可参与匹配，已抵扣 $linkedChildCount 笔退款。"
        direction == "OUT" && status.contains("关闭") ->
            "是「交易关闭」的支出，既没关联退款、也不被当作可抵扣原消费（关闭单只认同店同额的全额退款）：" +
                "若库里有一笔同商户、同金额、状态「退款成功」的记录，点「全部自动匹配退款」即可配上；" +
                "金额不同（部分退款）不会自动配，需要确认后在详情里手动核对。"
        else -> "方向/状态不支持它作为原消费参与匹配（当前 $direction / $status）。"
    }
}

/**
 * 关联操作的**可理解错误**（中文），供 UI 直接展示。
 *
 * 触发场景：金额超额、币种不同、退款早于消费、状态不可信、记录已被占用、
 * 本人互转标记冲突、日期无法确认等。抛出时事务已回滚，**不会部分写入**。
 */
class ReconciliationException(message: String) : IllegalStateException(message)

/** 关联表的紧凑投影；含创建时间与全额退款标记，撤销时才能原样写回（S7.3）。 */
data class EventLinkRow(
    val linkId: String,
    val kind: String,
    val primaryEventId: String,
    val secondaryEventId: String,
    val origin: String = LinkOrigin.UNKNOWN.name,
    val createdAtEpochMs: Long = 0L,
    val isFullRefund: Boolean = false,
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
 * v0.13.15：一笔原付款下面**某一笔**已匹配退款的展示行。
 *
 * 一笔支付可以分多次退（电商拆单退款、酒店部分取消、机票退改）。只给一个「已退 ¥60」
 * 的合计，用户既看不到到底退了几笔、也定位不到想取消的那一笔。
 */
data class RefundPart(
    val eventId: String,
    val linkId: String,
    val occurredAtText: String,
    val amountDecimal: String,
    val currency: String,
    val status: String,
    val merchant: String,
    val product: String,
    val direction: String,
    val quality: String,
)

/**
 * v0.13.15：一笔原付款的退款拆解（原额、逐笔退款、剩余可退）。
 *
 * [remaining] 不会为负：多退的部分不参与净支出计算，但也不会把「还能退」显示成负数。
 */
data class RefundBreakdown(
    val paymentEventId: String,
    val grossDecimal: String,
    val currency: String,
    val parts: List<RefundPart> = emptyList(),
) {
    val totalRefunded: BigDecimal
        get() = parts.fold(BigDecimal.ZERO) { total, part ->
            total + (part.amountDecimal.toBigDecimalOrNull() ?: BigDecimal.ZERO)
        }

    val remaining: BigDecimal
        get() {
            val gross = grossDecimal.toBigDecimalOrNull() ?: BigDecimal.ZERO
            val left = gross.subtract(totalRefunded)
            return if (left.signum() < 0) BigDecimal.ZERO else left
        }

    val isFullyRefunded: Boolean
        get() = parts.isNotEmpty() && remaining.signum() == 0

    /** 一句话摘要：`已退 2 笔 · 合计 ¥60.00 · 剩余 ¥40.00`。 */
    fun summary(): String = if (parts.isEmpty()) {
        "还没有匹配到退款。"
    } else {
        val total = totalRefunded.stripTrailingZeros().toPlainString()
        val left = remaining.stripTrailingZeros().toPlainString()
        "已退 ${parts.size} 笔 · 合计 $currency $total · 剩余 $currency $left"
    }
}

/**
 * v0.13.16：组合匹配里的一笔退款（已确定 eventId，但还没写关联）。
 */
data class RefundGroupPart(
    val eventId: String,
    val occurredAtText: String,
    val amountDecimal: String,
    val merchant: String,
)

/**
 * v0.13.16：一笔付款 + 多笔退款凑成全额。
 *
 * 真实账单里「一次下单、多次部分退款」很常见（拆单、补退运费、分次取消）。
 * 单看每一笔退款都对不上原金额，但加起来正好等于付款金额、商户也一致时，
 * 这就是足够强的证据 —— 自动匹配应该认，手动匹配也应该排在最前面。
 */
data class RefundGroup(
    val paymentEventId: String,
    val parts: List<RefundGroupPart>,
    val totalDecimal: String,
    val currency: String,
    val store: String,
) {
    /** 一句话说明：`组合匹配：30.00 + 30.00 = 60.00 CNY（2 笔）`。 */
    fun summary(): String =
        "组合匹配：" + parts.joinToString(" + ") { it.amountDecimal } +
            " = $totalDecimal ${currency.trim()}（${parts.size} 笔）"
}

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
    val documentId: String? = null,
    val sourceRowNumber: Int? = null,
    /** v0.6：退款识别与店名归一化需要的展示元数据（默认空串，旧调用方无需改动）。 */
    val transactionType: String = "",
    val sourceCategory: String = "",
)

/**
 * v0.6 全局退款建议：一笔**明确退款线索**的入账（或方向未知的待确认退款）与它之前的付款。
 *
 * - [payment] = 原消费（OUT），[refund] = 退款入账（IN 或方向 UNKNOWN 的待确认退款）；
 * - [reasons] 只复述真实存在的线索（标准店名、金额、日期、状态原文、复核提示），
 *   不给概率、不说「很可能」；
 * - 同店同额可能有多笔：这里只**展示候选**，绝不自动确认或自动抵扣。
 */
data class RefundSuggestion(
    val payment: EventWithProvenance,
    val refund: EventWithProvenance,
    val reasons: List<String>,
)

/** 已确认（手动或自动）的退款抵扣：原消费 + 退款入账。 */
data class RefundMatch(
    val linkId: String,
    val payment: EventWithProvenance,
    val refund: EventWithProvenance,
)

/**
 * 整理页里**没有可匹配付款**的退款记录：单独显示，不混在已匹配或待核对候选里。
 * 原因只复述规则（无同店/同币种/时间窗/剩余额度候选），不猜金额或商户。
 */
data class UnmatchedRefund(
    val refund: EventWithProvenance,
    val reason: String,
)

/** 退款整理页的只读投影：已匹配 + 待核对候选 + 未匹配退款。 */
data class RefundReview(
    val matches: List<RefundMatch> = emptyList(),
    val suggestions: List<RefundSuggestion> = emptyList(),
    val unmatched: List<UnmatchedRefund> = emptyList(),
)

/**
 * 退款批量自动匹配结果。
 *
 * - [matchedPairs]：本次实际写入的退款抵扣；
 * - [ambiguousRefunds]：有候选但金额不同、排序并列或超出原消费剩余额度，保留未匹配；
 * - [unmatchedRefunds]：没有任何同平台/同币种/同店名/时间窗/额度内候选；
 * - [skippedConflicts]：写入前校验失败（与已有关系冲突等）。
 */
data class RefundAutoMatchResult(
    val matchedPairs: Int = 0,
    val ambiguousRefunds: Int = 0,
    val unmatchedRefunds: Int = 0,
    val skippedConflicts: Int = 0,
)

/**
 * v0.13.13「重建退款关联」的结果。
 *
 * [removedLinks] 是清掉的旧关联笔数 —— 它就是「为什么之前点自动匹配没反应」的答案：
 * 旧关联存在时，这笔退款根本不会进入候选。
 */
data class RefundRebuildResult(
    val removedLinks: Int = 0,
    val matched: RefundAutoMatchResult = RefundAutoMatchResult(),
)

/**
 * v0.13.30「重建跨来源关联」的结果。
 *
 * 为什么需要它：`buildSameTransactionPlan` 会把**已参与跨来源关联**的记录整对排除
 * （`sameParticipants`）。所以只要那条关联是错的、或原配对的另一半后来被删了，
 * 这一对就再也进不了候选 —— 点多少次「自动匹配」都不会重看它们。
 * 与退款侧完全同一个坑，只是之前只补了退款那一侧。
 */
data class SameTransactionRebuildResult(
    val removedLinks: Int = 0,
    val matched: SameTransactionAutoMatchResult = SameTransactionAutoMatchResult(),
)

/**
 * v0.14.1 历史重算的「退款 / 跨来源重新对账」只读预演结果（规格 §5.4-4）。
 *
 * 它是把真实重建逻辑跑一遍再回滚得到的，所以 [refundAdded] / [crossSourceAdded] 就是
 * 点「应用」之后真正会写入的笔数；[refundLinksAfter] 是应用后的退款抵扣投影，
 * 供预览金额按同一口径重算（规格 §5.4-5）。
 */
data class LinkReconciliationPreview(
    val refundAdded: Int = 0,
    val refundRemoved: Int = 0,
    val crossSourceAdded: Int = 0,
    val crossSourceRemoved: Int = 0,
    val refundSampleEventIds: List<String> = emptyList(),
    val crossSourceSampleEventIds: List<String> = emptyList(),
    val refundLinksAfter: List<RefundLinkRow> = emptyList(),
    /**
     * 应用后的跨来源关联（S7.4）：预览金额必须按「应用后真正隐藏的副本」重算，
     * 否则同一笔钱会在预览里被算两遍（钱包一条 + 银行一条）。
     */
    val crossLinksAfter: List<EventLinkRow> = emptyList(),
) {
    val hasRefundDelta: Boolean get() = refundAdded > 0 || refundRemoved > 0
    val hasCrossSourceDelta: Boolean get() = crossSourceAdded > 0 || crossSourceRemoved > 0
}

/** 退款自动匹配的排序键：与原消费的时间距离 + 付款 eventId。 */
internal data class RefundCandidateRank(
    val timeDistanceMillis: Long,
    val paymentEventId: String,
)

/** 可审计的退款自动匹配规则；默认优先选择同商户、同币种、同金额的最近付款。 */
enum class RefundAutoMatchRule(val label: String, val description: String) {
    MERCHANT_CURRENCY_AMOUNT_NEAREST("商户 + 币种 + 金额 + 就近", "先要求退款金额与原付款金额一致，再选择时间最近且唯一的付款"),
    MERCHANT_CURRENCY_NEAREST("商户 + 币种 + 就近", "允许部分退款，在剩余额度内选择时间最近且唯一的付款"),
}

object RefundAutoMatchRules {
    /**
     * v0.14.0：默认规则改为「商户 + 币种 + 金额 + 就近」。
     *
     * 原来的默认规则额外要求**商户名一致**才自动抵扣；可真实账单里钱包写的商户是店铺，
     * 招商银行流水写的却是「支付宝-店铺」，两端名称天然不同，于是 0.40 元这类部分退款
     * 只能永远停在「待核对」。改成默认口径（商户、币种、金额、方向、支付语义都符合，
     * 时间最近且唯一）以后，真实账单里的部分退款可以自动还原净支出；
     * 仍然**要求时间最近唯一**，并列一律不自动。
     */
    val DEFAULT: RefundAutoMatchRule = RefundAutoMatchRule.MERCHANT_CURRENCY_NEAREST
}

/** 跨来源同笔的可审计自动规则。默认规则要求金额一致，并按时间距离最近且唯一选择。 */
enum class SameTransactionAutoMatchRule(val label: String, val description: String) {
    SOURCE_AMOUNT_NEAREST("同金额按时间就近匹配", "钱包与招商银行角色、币种、金额、方向和支付语义均符合；候选按时间距离最近，最近距离并列时保留待核对"),
    SOURCE_AMOUNT_NEAREST_STABLE("同日同额按顺序配对", "适用于招商银行只有记账日期的流水；全局按最近距离优先，并用文档与原始行号稳定分配并列候选，保证一笔招行流水只配一笔钱包记录"),
    SOURCE_AMOUNT_TIME_UNIQUE("严格唯一匹配", "钱包与招商银行角色、币种、金额、方向、时间和支付语义均符合，且双方候选都唯一"),
}

object SameTransactionAutoMatchRules {
    /**
     * v0.14.0：默认规则改为「来源 + 金额 + 就近（并列按导入顺序）」。
     *
     * 原来是 [SameTransactionAutoMatchRule.SOURCE_AMOUNT_NEAREST]：招商银行流水只写「记账日期」，
     * 同一天有多笔同额扣款时最近距离并列，于是整组都停在待核对。真实账单里同一笔钱包付款
     * 与招行扣款必须自动合成一笔，否则支出会被算两遍；这里改用稳定分配规则：
     * 硬条件（来源角色、币种、金额、方向、支付语义）全部满足才配对，
     * 同额并列时按【文档哈希 + 原始行号】这种**与导入顺序无关**的稳定次序做一对一分配，
     * 先导入哪个文件不会影响最终关联对象。
     */
    val DEFAULT: SameTransactionAutoMatchRule = SameTransactionAutoMatchRule.SOURCE_AMOUNT_NEAREST
}

/**
 * 退款自动匹配的确定性选择：**唯一最近时间**才自动，距离并列一律不自动。
 *
 * 规则（用户 v0.7 口径）：
 * - 时间距离更近的候选胜出；
 * - 最近距离出现**并列**（两笔付款与退款的间隔完全相同）时不自动，
 *   由整理页的「待核对候选」交给用户判断；
 * - eventId 只用于稳定排序，**不再**用来打破时间并列——那等于凭空挑一笔。
 */
internal object RefundAutoRanking {
    fun choose(candidates: List<RefundCandidateRank>): RefundCandidateRank? {
        if (candidates.isEmpty()) return null
        val sorted = candidates.sortedWith(
            compareBy({ it.timeDistanceMillis }, { it.paymentEventId }),
        )
        val best = sorted.first()
        val runnerUp = sorted.getOrNull(1)
        if (runnerUp != null && runnerUp.timeDistanceMillis == best.timeDistanceMillis) {
            return null
        }
        return best
    }
}

/**
 * 已确认（手动或自动）的跨来源同笔：钱包规范记录 + 招商银行原始扣款。
 *
 * 展示时使用组合来源标签（如「支付宝*招商银行」）；银行流水在常规列表隐藏，
 * 统计只计钱包一次。取消关联后恢复两条原始记录与原始统计。
 */
data class SameTransactionPair(
    val linkId: String,
    val wallet: EventWithProvenance,
    val bank: EventWithProvenance,
    val reasons: List<String> = emptyList(),
)

/**
 * 跨来源候选**不唯一**时保留未匹配：钱包记录仍按原始记录参与统计，
 * 这里只列出候选与原因，交给用户手动核对，绝不自动挑一笔。
 */
data class SameTransactionAmbiguity(
    val wallet: EventWithProvenance,
    val candidates: List<EventWithProvenance>,
    /** 共享同一笔招行流水、同样符合条件的钱包记录数（>1 表示银行侧也不唯一）。 */
    val competingWalletCount: Int,
    val reason: String,
)

/**
 * 候选**唯一但尚未匹配**的一对：自动匹配还没运行、或用户刚取消关联。
 * 只展示，不自动写入；用户可打开整理核对后确认。
 */
data class SameTransactionPending(
    val wallet: EventWithProvenance,
    val bank: EventWithProvenance,
    val reasons: List<String> = emptyList(),
)

/** 整理页「跨来源同笔」的只读投影。 */
data class SameTransactionReview(
    val pairs: List<SameTransactionPair> = emptyList(),
    val pending: List<SameTransactionPending> = emptyList(),
    val ambiguous: List<SameTransactionAmbiguity> = emptyList(),
    /**
     * 没有任何符合来源/金额/币种/时间/方向/支付语义候选的钱包记录（单独一列展示，
     * 最多 [MAX_UNMATCHED_WALLETS_SHOWN] 条；完整数量见 [unmatchedWalletCount]）。
     */
    val unmatchedWallets: List<EventWithProvenance> = emptyList(),
    /** 没有任何符合来源/金额/币种/时间/方向/支付语义候选的钱包记录数。 */
    val unmatchedWalletCount: Int = 0,
)

/**
 * 自动匹配的结果计数。自动匹配只会写入**双向唯一**的钱包↔招行对：
 * 钱包只有一个符合条件的招行候选，且该招行流水也只对应这一笔钱包记录。
 */
data class SameTransactionAutoMatchResult(
    val matchedPairs: Int = 0,
    val ambiguousWallets: Int = 0,
    val ambiguousCandidates: Int = 0,
    val unmatchedWallets: Int = 0,
    val skippedConflicts: Int = 0,
) {
    val changed: Boolean get() = matchedPairs > 0
}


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
        // 常见标准格式快路径：yyyyMMdd、yyyy-MM-dd、yyyy-MM-dd HH:mm、yyyy-MM-dd HH:mm:ss（含 T 分隔），
        // 避免高频循环里逐条执行多次 replace + Regex。所有非常规写法原样回落下方正则逻辑。
        parseStandardFast(raw)?.let { return it }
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

    private fun parseStandardFast(raw: String): EventInstant? {
        val len = raw.length
        if (len == 8) {
            val y = digits(raw, 0, 4)
            val m = digits(raw, 4, 2)
            val d = digits(raw, 6, 2)
            if (y < 0 || m < 0 || d < 0) return null
            val date = dateOfInt(y, m, d) ?: return null
            return EventInstant(date, null)
        }
        if (len != 10 && len != 16 && len != 19) return null
        val sep1 = raw[4]
        val sep2 = raw[7]
        if ((sep1 != '-' && sep1 != '/') || (sep2 != '-' && sep2 != '/')) return null
        val y = digits(raw, 0, 4)
        val m = digits(raw, 5, 2)
        val d = digits(raw, 8, 2)
        if (y < 0 || m < 0 || d < 0) return null
        val date = dateOfInt(y, m, d) ?: return null
        if (len == 10) return EventInstant(date, null)
        val sepT = raw[10]
        if ((sepT != ' ' && sepT != 'T') || raw[13] != ':') return null
        val hour = digits(raw, 11, 2)
        val minute = digits(raw, 14, 2)
        if (hour < 0 || minute < 0) return null
        val second = if (len == 19) {
            if (raw[16] != ':') return null
            val s = digits(raw, 17, 2)
            if (s < 0) return null
            s
        } else {
            0
        }
        val time = try {
            LocalTime.of(hour, minute, second)
        } catch (_: DateTimeException) {
            return null
        }
        return EventInstant(date, time)
    }

    private fun digits(s: String, start: Int, count: Int): Int {
        var value = 0
        for (i in start until start + count) {
            val c = s[i]
            if (c < '0' || c > '9') return -1
            value = value * 10 + (c - '0')
        }
        return value
    }

    private fun dateOfInt(year: Int, month: Int, day: Int): LocalDate? = try {
        LocalDate.of(year, month, day)
    } catch (_: DateTimeException) {
        null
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

    /**
     * v0.14.0：订单根号完全一致时的退款窗口。
     *
     * 「同一订单号的退款」是硬证据（原单号 + 退款流水号），不受商户脱敏、跨月导出影响；
     * 两年足够覆盖真实账单里最长的一笔（约 10 个月），又不会把不同订单混在一起。
     */
    const val REFUND_EXACT_ORDER_WINDOW_DAYS = 730L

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
            merchant = event.merchant,
            product = event.product,
            note = event.note,
            transactionType = event.transactionType,
            sourceCategory = event.sourceCategory,
            paymentMethod = event.paymentMethod,
            nativeId = event.nativeId,
        )

    fun rowOf(row: LinkCandidateRow): TransactionSummaryRow = TransactionSummaryRow(
        eventId = row.eventId,
        providerId = row.providerId,
        amountDecimal = row.amountDecimal,
        currency = row.currency,
        direction = row.direction,
        status = row.status,
        eventType = row.eventType,
        quality = row.quality,
        occurredAtText = row.occurredAtText,
        selfTransferDecision = row.selfTransferDecision,
        merchant = row.merchant,
        product = row.product,
        note = row.note,
        transactionType = row.transactionType,
        sourceCategory = row.sourceCategory,
        paymentMethod = row.paymentMethod,
        nativeId = row.nativeId,
    )

    /** 展示投影 -> 候选紧凑行（只读比较支付语义/金额/时间，不写回任何字段）。 */
    fun candidateRowOf(event: EventWithProvenance): LinkCandidateRow = LinkCandidateRow(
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
        selfTransferDecision = event.selfTransferDecision,
        documentId = event.documentId,
        sourceRowNumber = event.sourceRowNumber,
        transactionType = event.transactionType,
        sourceCategory = event.sourceCategory,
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
        documentId = event.documentId,
        sourceRowNumber = event.sourceRowNumber,
        transactionType = event.transactionType,
        sourceCategory = event.sourceCategory,
    )

    /** 已规范化摘要行 -> 候选紧凑行，供手动确认复用与自动匹配相同的支付语义判定。 */
    fun candidateRowOf(row: TransactionSummaryRow): LinkCandidateRow = LinkCandidateRow(
        eventId = row.eventId,
        providerId = row.providerId,
        direction = row.direction,
        amountDecimal = row.amountDecimal,
        currency = row.currency,
        status = row.status,
        eventType = row.eventType,
        quality = row.quality,
        occurredAtText = row.occurredAtText,
        nativeId = row.nativeId,
        merchant = row.merchant,
        product = row.product,
        note = row.note,
        paymentMethod = row.paymentMethod,
        selfTransferDecision = row.selfTransferDecision,
        transactionType = row.transactionType,
        sourceCategory = row.sourceCategory,
    )


    /**
     * 退款关联的**原消费**是否有效：返回可抵扣的原消费金额，null = 不可信（拒绝关联）。
     *
     * 与 [StatementFlowEligibility.evaluate] 的区别只有一处：方向 OUT 但状态写着退款
     * （`已退款` / `退款成功` / `已全额退款` / `已部分退款`）或 `eventType = REFUND` 的记录，
     * 在**用户手动确认**后被视为有效原消费（净支出 = 原支出 − 退款）。矛盾词（失败/取消/
     * 关闭/待/处理中/未成功…）与未获授权的 `NEEDS_REVIEW` 仍然一律拒绝。
     *
     * @param allowNeedsReview v0.6：仅在**明确退款线索**匹配（退款前缀 + 标准店名相同 +
     *   同平台 + 已完成退款措辞）时才允许 `NEEDS_REVIEW` 的原单参与净额/关联；
     *   失败/处理中/关闭等状态依旧拒绝，且**不抹去**原记录的 `NEEDS_REVIEW`。
     * @param confirmedRefundLink v0.13.33（规格 §3.3-4）：用户**已经确认**的退款关联本身
     *   就是「这笔钱确实发生过」的硬证据 —— 没付款就不可能退款。此时不再要求原单自己的
     *   状态文案看像已付款：支付宝把已退款的携程订单导出成「交易关闭」，旧逻辑会因为
     *   「关闭是矛盾词」把它判成未发生，于是退款凭空变成收入、原付款凭空消失。
     *   仍然要求方向 OUT + 金额/币种可用，绝不放行失败/处理中等普通矛盾词以外的猜测。
     */
    fun refundParentAmount(
        row: TransactionSummaryRow,
        allowNeedsReview: Boolean = false,
        confirmedRefundLink: Boolean = false,
    ): BigDecimal? {
        if (row.quality == DataQuality.NEEDS_REVIEW.name && !allowNeedsReview) return null
        if (row.direction != "OUT") return null
        val amount = amount(row.amountDecimal) ?: return null
        if (amount.signum() <= 0) return null
        if (row.currency.isBlank()) return null
        // 已确认退款关联：证据来自关系而不是状态文案，直接放行。
        if (confirmedRefundLink) return amount
        val status = row.status.trim()
        val completed = StatementFlowEligibility.isExplicitlyCompleted(status)
        val bankAbsentStatus = status == StatementFlowEligibility.CMB_ABSENT_STATUS &&
            row.providerId == ProviderKey.CMB.name
        val refundWording = status.contains("退款") || row.eventType == RefundRecognition.REFUND_TYPE
        // 「已部分退款」含通用矛盾词「部分」，因此先按整词的已完成退款措辞放行，
        // 其余仍走「有退款字样 + 无矛盾词」的保守判断。
        val allowedByRefundWording = refundWording && status.isNotEmpty() &&
            (RefundRecognition.isCompletedRefundStatus(status) ||
                !StatementFlowEligibility.containsContradictoryWording(status))
        if (!completed && !bankAbsentStatus && !allowedByRefundWording) return null
        return amount
    }

    /**
     * 支付宝把已退款原订单导出为“交易关闭”时放行。
     *
     * 支付宝的原支付订单号通常是基础号，退款流水会在同一基础号后追加
     * `_退款流水号`；因此这里不能要求两边 nativeId 完全相等，而要比较订单根号。
     * 根号仍是必要证据，避免把任意“交易关闭”的同商户同金额记录当成原付款。
     */
    fun refundParentAmountForExactRefundOrder(
        payment: LinkCandidateRow,
        refund: LinkCandidateRow,
    ): BigDecimal? {
        // v0.13.9：不再要求 payment 必须是 AUTHORITATIVE。
        // 「交易关闭 + 同订单根号 + 同商户 + 同额已完成退款」这四条同时成立时，
        // 订单号本身就是硬证据；旧版本把「交易关闭」写成 NEEDS_REVIEW 的历史数据
        // 不该因此永久配不上（这正是用户那笔 996 卡住的原因之一）。
        if (payment.direction != "OUT" || !payment.status.contains("关闭")) return null
        if (!RefundRecognition.isRefund(refund) || !RefundRecognition.isCompletedRefundStatus(refund.status)) return null
        if (payment.providerId != refund.providerId) return null
        if (!sameRefundOrderRoot(payment.nativeId, refund.nativeId)) return null
        if (!payment.currency.equals(refund.currency, ignoreCase = true)) return null
        if (RefundRecognition.normalizedMerchant(payment) != RefundRecognition.normalizedMerchant(refund)) return null
        val paymentAmount = amount(payment.amountDecimal) ?: return null
        val refundAmount = amount(refund.amountDecimal) ?: return null
        return paymentAmount.takeIf { it.signum() > 0 && it.compareTo(refundAmount) == 0 }
    }

    fun refundParentAmountForExactRefundOrder(
        payment: TransactionSummaryRow,
        refund: TransactionSummaryRow,
    ): BigDecimal? {
        if (payment.direction != "OUT" || !payment.status.contains("关闭")) return null
        if (!RefundRecognition.isRefund(refund) || !RefundRecognition.isCompletedRefundStatus(refund.status)) return null
        if (payment.providerId != refund.providerId) return null
        if (!sameRefundOrderRoot(payment.nativeId, refund.nativeId)) return null
        if (!payment.currency.equals(refund.currency, ignoreCase = true)) return null
        if (RefundRecognition.normalizedMerchant(payment) != RefundRecognition.normalizedMerchant(refund)) return null
        val paymentAmount = amount(payment.amountDecimal) ?: return null
        val refundAmount = amount(refund.amountDecimal) ?: return null
        return paymentAmount.takeIf { it.signum() > 0 && it.compareTo(refundAmount) == 0 }
    }

    /**
     * v0.13.9：**没有订单号可比时**，退而用「关闭单 + 同商户 + 同额 + 已完成退款」判定。
     *
     * 为什么需要它：支付宝把已退款的原订单导出成「交易关闭」，而 [refundParentAmount]
     * 会按「状态含矛盾词 → 拒绝」把这类原单整个挡掉；一旦历史数据里订单号缺失/被写坏，
     * 关闭单就既进不了订单号路径、也进不了普通原消费路径，于是永远停在待匹配。
     *
     * v0.13.11 收紧（回应「真正的交易关闭会不会混进来」）：
     * - **方向必须是支出**。「真正的交易关闭」在支付宝里记成「不计收支」（钱没动），
     *   方向是 UNKNOWN；付过款又被全额退回的原单才记成「支出」。真实账单 37 条
     *   交易关闭里，`支出 + 有同根号退款 = 33`、`不计收支 + 无退款 = 4`，没有交叉，
     *   所以「方向」就是这两类关闭单的区分依据。
     * - **两边订单号都非空且不同 → 直接拒绝**。否则「订单号不同」会先让
     *   [refundParentAmountForExactRefundOrder] 返回 null，再被这里用店名兜底接住，
     *   等于把两笔不同订单强行配上。
     *
     * 其余条件仍要求**全额相等**（不是「不超过」）、同平台、同币种、同标准店名、
     * 退款状态已完成；同店同额的多笔候选仍会进入「候选不唯一」，不会被自动确认。
     */
    fun closedOrderStoreParentAmount(
        payment: LinkCandidateRow,
        refund: LinkCandidateRow,
    ): BigDecimal? {
        if (payment.direction != "OUT" || !payment.status.contains("关闭")) return null
        if (orderRootsConflict(payment.nativeId, refund.nativeId)) return null
        if (!RefundRecognition.isRefund(refund) || !RefundRecognition.isCompletedRefundStatus(refund.status)) return null
        if (payment.providerId != refund.providerId) return null
        if (!payment.currency.equals(refund.currency, ignoreCase = true)) return null
        val store = RefundRecognition.normalizedMerchant(payment)
        if (store.isEmpty() || store != RefundRecognition.normalizedMerchant(refund)) return null
        val paymentAmount = amount(payment.amountDecimal) ?: return null
        val refundAmount = amount(refund.amountDecimal) ?: return null
        if (paymentAmount.signum() <= 0) return null
        return paymentAmount.takeIf { it.compareTo(refundAmount) == 0 }
    }

    /** [closedOrderStoreParentAmount] 的汇总行版本（确认关联时的二次校验要用）。 */
    fun closedOrderStoreParentAmount(
        payment: TransactionSummaryRow,
        refund: TransactionSummaryRow,
    ): BigDecimal? {
        if (payment.direction != "OUT" || !payment.status.contains("关闭")) return null
        if (orderRootsConflict(payment.nativeId, refund.nativeId)) return null
        if (!RefundRecognition.isRefund(refund) || !RefundRecognition.isCompletedRefundStatus(refund.status)) return null
        if (payment.providerId != refund.providerId) return null
        if (!payment.currency.equals(refund.currency, ignoreCase = true)) return null
        val store = RefundRecognition.normalizedMerchant(payment)
        if (store.isEmpty() || store != RefundRecognition.normalizedMerchant(refund)) return null
        val paymentAmount = amount(payment.amountDecimal) ?: return null
        val refundAmount = amount(refund.amountDecimal) ?: return null
        if (paymentAmount.signum() <= 0) return null
        return paymentAmount.takeIf { it.compareTo(refundAmount) == 0 }
    }

    /** 两边都写了订单根号、却不是同一个 → 这是两笔不同订单，任何兜底都不许把它们配在一起。 */
    private fun orderRootsConflict(paymentNativeId: String?, refundNativeId: String?): Boolean {
        val paymentRoot = refundOrderRoot(paymentNativeId)
        val refundRoot = refundOrderRoot(refundNativeId)
        return paymentRoot.isNotEmpty() && refundRoot.isNotEmpty() && paymentRoot != refundRoot
    }

    /**
     * 比较支付宝原支付与退款流水的订单根号。
     * 例如 `ORDER123` 与 `ORDER123_REFUND456` 是同一笔订单；两个空号不放行。
     */
    private fun sameRefundOrderRoot(paymentNativeId: String?, refundNativeId: String?): Boolean {
        val paymentId = paymentNativeId?.trim()?.takeIf { it.isNotEmpty() } ?: return false
        val refundId = refundNativeId?.trim()?.takeIf { it.isNotEmpty() } ?: return false
        fun root(id: String): String = id.substringBefore('_').trim()
        val paymentRoot = root(paymentId)
        val refundRoot = root(refundId)
        return paymentRoot.isNotEmpty() && paymentRoot == refundRoot
    }

    /**
     * v0.14.0：两笔记录是否指向同一张「原订单」。
     *
     * 钱包（支付宝/微信）的退款行订单号形如 `原单号_退款流水号…`，跨来源（招行账单 ↔ 钱包明细）
     * 的同一笔退款也必须能按根号认出来；双方都必须有单号，空号一律不放行。
     */
    fun isSameRefundOrderRoot(paymentNativeId: String?, refundNativeId: String?): Boolean =
        sameRefundOrderRoot(paymentNativeId, refundNativeId)

    /**
     * v0.14.0：退款行是否在**订单号**上指向这笔付款。
     *
     * 真实账单里退款行的订单号是 `原单号_退款流水号`（支付宝），
     * 而 [refundOrderRoot] 取的是第一段，因此 `根号相同` 就等于「这是原单的退款」。
     * 招行/微信这种没有订单号的来源只需要商户 + 时间 + 金额，不放行。
     */
    fun refundBelongsToParent(paymentNativeId: String?, refundNativeId: String?): Boolean {
        val parent = paymentNativeId?.trim().orEmpty()
        val child = refundNativeId?.trim().orEmpty()
        if (parent.isEmpty() || child.isEmpty()) return false
        return child.startsWith("${parent}_") || sameRefundOrderRoot(parent, child)
    }

    /**
     * v0.6 退款入账（含待确认的「不计收支」退款）金额。
     *
     * 严格口径：方向 IN + [StatementFlowEligibility] 可信（含质量/金额/币种/状态白名单）。
     *
     * @param allowReviewException 允许支付宝「不计收支」留下的 方向 UNKNOWN + 待复核 记录
     *   作为**待确认退款**候选：必须同时满足「明确退款线索（[RefundRecognition]）+
     *   已完成退款状态 + 金额 > 0 + 币种非空」。这里**只解释角色**为退款入账，
     *   绝不修改原始方向/质量；用户确认关联后才会真正参与统计。
     */
    fun refundSecondaryAmount(
        row: TransactionSummaryRow,
        allowReviewException: Boolean = false,
    ): BigDecimal? {
        val eligible = StatementFlowEligibility.evaluate(row)
        if (eligible != null) {
            return if (eligible.direction == FlowDirection.IN) eligible.amount else null
        }
        if (!allowReviewException) return null
        if (!RefundRecognition.isRefund(row)) return null
        if (row.direction != "UNKNOWN" && row.direction != "IN") return null
        if (!RefundRecognition.isCompletedRefundStatus(row.status)) return null
        val amount = amount(row.amountDecimal) ?: return null
        if (amount.signum() <= 0) return null
        if (row.currency.isBlank()) return null
        return amount
    }


    /** 同一笔交易（钱包 ↔ 银行）两侧都要求：方向明确、金额 > 0、状态有效、质量可信。 */
    fun sameTransactionAmount(row: TransactionSummaryRow): BigDecimal? =
        StatementFlowEligibility.evaluate(row)?.amount

    /**
     * v0.13.14：跨来源同笔配对用的金额 —— 额外接受「交易关闭」的钱包记录。
     *
     * 支付宝把「已全额退款」的原订单导出成「交易关闭」，钱确实扣过、又退回来了；
     * 银行账单里那笔扣款是真实的。若不放宽，钱包侧副本进不了配对，银行侧副本就会
     * 单独留下被当成真实支出（用户看到「996 的消费还在，明明退过款」）。
     */
    fun sameTransactionPairAmount(row: TransactionSummaryRow): BigDecimal? =
        StatementFlowEligibility.evaluateForSameTransaction(row)?.amount

    /** 状态文本里是否出现退款字样（用于候选理由，不做任何推断）。 */
    fun mentionsRefund(row: TransactionSummaryRow): Boolean =
        row.status.contains("退款") || row.eventType == RefundRecognition.REFUND_TYPE ||
            row.direction == "IN" && row.status.contains("退")

    /**
     * v0.13.5：支付宝订单根号 —— 原单号即根号，退款流水是 `根号_退款流水号`。
     *
     * 个别导出形如 `根号_流水_advance` 或 `根号_refund-UUID`，因此只取第一段。
     * 空号返回空串（调用方据此跳过索引，绝不把「双方都没有单号」当成同一笔）。
     */
    fun refundOrderRoot(nativeId: String?): String =
        nativeId?.trim()?.takeIf { it.isNotEmpty() }?.substringBefore('_')?.trim().orEmpty()

    /** 两笔记录的订单根号是否相同（双方都必须有单号）。 */
    fun isExactRefundOrderPair(payment: LinkCandidateRow, refund: LinkCandidateRow): Boolean {
        val paymentRoot = refundOrderRoot(payment.nativeId)
        val refundRoot = refundOrderRoot(refund.nativeId)
        return paymentRoot.isNotEmpty() && paymentRoot == refundRoot
    }
}

/**
 * v0.5 关联仓库：候选建议、手动确认、取消关联、详情读取。
 *
 * v0.6 追加：`refundSuggestions()` 全局退款候选（店名 + 金额 + 同平台），以及
 * 「明确退款线索」下的待复核例外（见 [ReconciliationRules.refundParentAmount] /
 * [ReconciliationRules.refundSecondaryAmount] 的 `allow*` 参数）。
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
        // 跨来源（钱包 ↔ 银行）的同一笔交易会把银行侧记录遮住；只有在允许「已关联付款的退款」
        // 以影子身份参与时，才保留这些影子行 —— 否则退款会挂在影子行上、对主行毫无作用。
        val shadowIds = sameLinks.map { it.secondaryEventId }.toSet()
        val shadowOf = sameLinks.groupBy({ it.secondaryEventId }, { it.primaryEventId })
        val sameParticipants = sameLinks.flatMap { listOf(it.primaryEventId, it.secondaryEventId) }.toSet()
        val refundParticipants = refundLinks.flatMap { listOf(it.primaryEventId, it.secondaryEventId) }.toSet()
        val refundSecondaryIds = refundLinks.map { it.secondaryEventId }.toSet()
        val refundRows = dao.refundLinkRows()

        // 银行影子不能参与任何关联：既不能当退款的原消费/退款，也不能再配一次。
        if (anchorEventId in shadowIds) return@withContext emptyList()

        val targetDirections: List<String>
        val targetProviderId: String
        val excludedProviderId: String
        var refundRemaining: BigDecimal? = null
        var anchorRefundAmount: BigDecimal? = null
        // 「交易关闭」的原单被 refundParentAmount 保守口径拒绝时置为 true：
        // 它仍可展示候选，但每个候选必须过硬证据校验（订单号同根 或 关闭单同店同额）。
        var closedOrderAnchorOnly = false
        when (kind) {
            LinkKind.REFUND -> {
                if (anchorRow.direction == "OUT") {
                    // anchor 是原消费（含待复核原单，见 refundParentAmount 的授权例外），找退款入账。
                    val strictParent = ReconciliationRules.refundParentAmount(anchorRow, allowNeedsReview = true)
                    val parent = if (strictParent != null) {
                        strictParent
                    } else if (anchorRow.status.contains("关闭")) {
                        // v0.13.9：支付宝把「已全额退款」的原订单导出成「交易关闭」，
                        // 而 refundParentAmount 的保守口径会整条拒绝它 —— 结果是用户点进这笔
                        // 关闭单后候选列表是空的（「手动匹配界面搜不到另一笔」）。
                        // 这里允许它继续展示候选，但每个候选必须过硬证据校验（见下方
                        // closedOrderAnchorOnly 分支），不会因为放宽而随意配错。
                        closedOrderAnchorOnly = true
                        ReconciliationRules.amount(anchorRow.amountDecimal)?.takeIf { it.signum() > 0 }
                            ?: return@withContext emptyList()
                    } else {
                        return@withContext emptyList()
                    }
                    val used = refundedAmount(
                        refundRows.filter { it.primaryEventId == anchorEventId },
                        anchorRow.currency,
                    )
                    val remaining = parent.subtract(used)
                    if (remaining.signum() <= 0) return@withContext emptyList()
                    refundRemaining = remaining
                    // 支付宝把退款记为「不计收支」时会留下方向 UNKNOWN 的记录：
                    // 作为**待确认退款候选**一并列出，后续严格按 RefundRecognition 过滤。
                    targetDirections = listOf("IN", "UNKNOWN")
                } else if (anchorRow.direction == "IN" || anchorRow.direction == "UNKNOWN") {
                    // anchor 是退款入账（或待确认的退款线索），找原消费。
                    anchorRefundAmount =
                        ReconciliationRules.refundSecondaryAmount(anchorRow, allowReviewException = true)
                            ?: return@withContext emptyList()
                    if (anchorEventId in refundSecondaryIds) return@withContext emptyList()
                    targetDirections = listOf("OUT")
                } else {
                    return@withContext emptyList()

                }
                targetProviderId = ""
                excludedProviderId = ""
            }

            LinkKind.SAME_TRANSACTION -> {
                if (anchorEventId in sameParticipants) return@withContext emptyList()
                // 规格 §4.4：候选与人工确认必须用**同一套**付款资金证据。
                // 以前这里用严格版 sameTransactionAmount，而确认路径（匹配理由、
                // 配对金额复核）用宽松版 sameTransactionPairAmount —— 于是
                // 「钱包原付款后来变成交易关闭、银行侧真实扣款」的组合会「明明可确认但候选为空」
                // （用户看到的 ¥996）。锚点放宽后，严格性由下面的同额 + 时间窗 + 方向校验保证。
                val anchorAmount = ReconciliationRules.sameTransactionPairAmount(anchorRow)
                if (anchorAmount == null) {
                    return@withContext emptyList()
                }
                when {
                    ReconciliationRules.isBankProvider(anchor.providerId) -> {
                        // 银行流水不能同时参与退款关联。
                        if (anchorEventId in refundParticipants) return@withContext emptyList()
                        targetDirections = listOf(anchorRow.direction)
                        targetProviderId = ""
                        excludedProviderId = ProviderKey.CMB.name
                    }

                    ReconciliationRules.isWalletProvider(anchor.providerId) -> {
                        targetDirections = listOf(anchorRow.direction)
                        targetProviderId = ProviderKey.CMB.name
                        excludedProviderId = ""
                    }

                    else -> return@withContext emptyList()
                }
            }
        }

        val rows = dao.candidateRows(
            currency = anchorRow.currency.trim(),
            directions = targetDirections,
            directionsEmpty = if (targetDirections.isEmpty()) 1 else 0,
            providerId = targetProviderId,
            excludeProviderId = excludedProviderId,
            search = search.trim(),
            scanLimit = CANDIDATE_SCAN_LIMIT,
        )

        val anchorStore = RefundRecognition.normalizedMerchant(anchorCandidateRow)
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
                        if (closedOrderAnchorOnly &&
                            ReconciliationRules.refundParentAmountForExactRefundOrder(anchorCandidateRow, row) == null &&
                            ReconciliationRules.closedOrderStoreParentAmount(anchorCandidateRow, row) == null
                        ) {
                            continue
                        }
                        val refundAmount =
                            ReconciliationRules.refundSecondaryAmount(candidateRow, allowReviewException = true)
                                ?: continue
                        if (row.eventId in refundSecondaryIds) continue
                        if (!candidateInstant.notEarlierThan(anchorInstant)) continue
                        if (!candidateInstant.withinDays(anchorInstant, ReconciliationRules.REFUND_WINDOW_DAYS)) continue
                        if (refundAmount > refundRemaining!!) continue
                        if (candidateRow.direction == "UNKNOWN") {
                            // 方向未知的退款线索只有在店名与平台都一致时才可能被确认，
                            // 因此候选里也只列这种可确认的组合（其余不放行）。
                            val candidateStore = RefundRecognition.normalizedMerchant(candidateRow)
                            if (candidateStore.isEmpty() || candidateStore != anchorStore) continue
                            if (candidateRow.providerId != anchorRow.providerId) continue
                        }
                    } else {
                        if ((ReconciliationRules.refundParentAmount(candidateRow, allowNeedsReview = true)
                            ?: ReconciliationRules.refundParentAmountForExactRefundOrder(row, anchorCandidateRow)
                            ?: ReconciliationRules.closedOrderStoreParentAmount(row, anchorCandidateRow)) == null
                        ) {
                            continue
                        }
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
                    // 与锚点同样的放宽（规格 §4.4）：银行侧「交易关闭」的对副本也要能被找出来，
                    // 否则用户点确认时看到的是「可确认但没有候选」。
                    if (ReconciliationRules.sameTransactionPairAmount(candidateRow) == null) continue
                    if (row.providerId == ProviderKey.CMB.name && row.eventId in refundParticipants) continue
                    if (amount.compareTo(anchorAmount) != 0) continue
                    if (!candidateInstant.withinDays(anchorInstant, ReconciliationRules.SAME_TRANSACTION_WINDOW_DAYS)) continue
                }
            }

            val evidence = evidenceOf(anchorCandidateRow, row, kind, anchorInstant, candidateInstant)
            scored += ScoredCandidate(
                row,
                evidence.reasons,
                evidence.score,
                anchorInstant,
                candidateInstant,
                evidence.matchedRules,
            )
        }

        // v0.13.10：先按「命中几条自动匹配规则」降序 —— 用户要的是「自动匹配本来会选中的
        // 排最前」；条数相同再按原有证据分、时间接近度、时间文本、事件 id 兜底，保证确定性。
        val chosen = scored
            .sortedWith(
                compareByDescending<ScoredCandidate> { it.matchedRules }
                    .thenByDescending { it.score }
                    .thenBy { abs(it.candidateInstant.epochMillis - it.anchorInstant.epochMillis) }
                    .thenBy { it.row.occurredAtText }
                    .thenBy { it.row.eventId },
            )
            .take(limit)

        // v0.13.16：1 对多候选 —— 几笔退款加起来正好抵掉这笔付款的剩余额度。
        // 这类候选排在普通候选之前：它不是「可能相关」，而是金额加总对得上的硬约束。
        val groupCandidates = ArrayList<LinkCandidate>()
        val remainingForGroups = refundRemaining
        if (kind == LinkKind.REFUND && remainingForGroups != null && anchorRow.direction == "OUT") {
            val pool = refundGroupPool(
                anchorCandidateRow,
                remainingForGroups,
                rows,
                // 该路径只做候选展示：付款行的订单根号直接取原文（跨来源搭档的根号在组合匹配里用）。
                { row -> ReconciliationRules.refundOrderRoot(row.nativeId) },
                refundSecondaryIds + shadowIds,
            )
            if (pool.size >= 2) {
                val groups = exactRefundGroups(pool, remainingForGroups)
                if (groups.isNotEmpty()) {
                    val partIds = groups.flatten().map { it.eventId }.distinct()
                    val partProjections = dao.eventsWithProvenanceByIds(partIds).associateBy { it.eventId }
                    for (parts in groups) {
                        val events = parts.mapNotNull { partProjections[it.eventId] }
                        if (events.size != parts.size) continue
                        val total = parts.fold(BigDecimal.ZERO) { sum, part ->
                            sum + (ReconciliationRules.amount(part.amountDecimal) ?: BigDecimal.ZERO)
                        }
                        groupCandidates += LinkCandidate(
                            event = events.first(),
                            reasons = listOf(
                                "组合匹配：${parts.joinToString(" + ") { it.amountDecimal }} = " +
                                    "${total.stripTrailingZeros().toPlainString()} ${anchorRow.currency}（${parts.size} 笔）",
                                "同商户、同币种，几笔退款合计正好等于这笔付款的剩余可抵扣额度 " +
                                    remainingForGroups.stripTrailingZeros().toPlainString() +
                                    "；确认后一次建立 ${parts.size} 条退款关联。",
                            ),
                            matchedRules = 9,
                            groupParts = events,
                        )
                    }
                }
            }
        }

        val ids = chosen.map { it.row.eventId }
        if (ids.isEmpty() && groupCandidates.isEmpty()) return@withContext emptyList()
        val projections = dao.eventsWithProvenanceByIds(ids).associateBy { it.eventId }
        val singles = chosen.mapNotNull { scoredCandidate ->
            projections[scoredCandidate.row.eventId]?.let { event ->
                LinkCandidate(event, scoredCandidate.reasons, scoredCandidate.matchedRules)
            }
        }
        (groupCandidates + singles).take(limit)
    }

    /**
     * 全局退款候选（只读）：按标准店名 + 金额 + 时间给出候选，最多 [limit] 条。
     * 只展示，不自动确认；自动匹配走 [autoMatchRefunds]。
     */
    suspend fun refundSuggestions(limit: Int = 30): List<RefundSuggestion> =
        withContext(Dispatchers.IO) {
            if (limit <= 0) return@withContext emptyList()
            ensureActive()
            val dao = database.dao()
            val links = dao.allEventLinks()
            val compact = dao.compactRows(COMPACT_SCAN_LIMIT)
            ensureActive()
            val plan = buildRefundPlan(dao, compact, links)
            suggestionsFromPlan(dao, plan, limit)
        }

    /**
     * v0.7 退款整理页投影：已匹配、待核对候选、没有候选的未匹配退款。
     *
     * 只读，不写库；自动匹配后的「已匹配/未匹配」由这里刷新。
     */
    // v0.14.0：界面复核默认只看**还没关联**的退款；已自动关联的退款再出现在建议里，会让用户以为重复。
    suspend fun refundReview(limit: Int = 30, includeRefundsOfLinkedPayments: Boolean = false): RefundReview =
        withContext(Dispatchers.IO) {
            if (limit <= 0) return@withContext RefundReview()
            val dao = database.dao()
            val links = dao.allEventLinks()
            val compact = dao.compactRows(COMPACT_SCAN_LIMIT)
            ensureActive()
            val plan = buildRefundPlan(
                dao,
                compact,
                links,
                includeRefundsOfLinkedPayments = includeRefundsOfLinkedPayments,
            )
            val suggestions = suggestionsFromPlan(dao, plan, limit)

            val refundLinks = links.filter { it.kind == LinkKind.REFUND.name }
            val matchIds = refundLinks
                .flatMap { listOf(it.primaryEventId, it.secondaryEventId) }
                .distinct()
            val matchProjections = loadProjections(dao, matchIds).associateBy { it.eventId }
            val matches = refundLinks.mapNotNull { link ->
                val payment = matchProjections[link.primaryEventId] ?: return@mapNotNull null
                val refund = matchProjections[link.secondaryEventId] ?: return@mapNotNull null
                RefundMatch(link.linkId, payment, refund)
            }.sortedByDescending { it.refund.occurredAtText }

            val unmatchedAnchors = plan.anchors
                .filter { plan.candidatesByAnchor[it.eventId].isNullOrEmpty() }
                .take(limit)
            val unmatchedProjections = loadProjections(
                dao,
                unmatchedAnchors.map { it.eventId },
            ).associateBy { it.eventId }
            val unmatched = unmatchedAnchors.mapNotNull { anchor ->
                val refund = unmatchedProjections[anchor.eventId] ?: return@mapNotNull null
                UnmatchedRefund(
                    refund = refund,
                    reason = "没有同平台、同币种、同标准店名，且在时间窗和原消费剩余额度内的付款候选",
                )
            }
            RefundReview(matches = matches, suggestions = suggestions, unmatched = unmatched)
        }

    /**
     * v0.7 **退款批量自动匹配**：用户点一次按钮，按现有退款规则自动确认确定性候选。
     *
     * 自动确认口径：
     * 1. 候选必须通过既有 [buildRefundPlan] 的全部规则（同平台、同币种、同标准店名、
     *    退款不早于付款、365 天窗口、原消费状态可信、剩余可抵扣额度足够）；
     * 2. 没有候选 -> 留在未匹配；
     * 3. 有多个候选但**付款金额不同** -> 不自动（保留待核对）；
     * 4. 同额同店多候选 -> 按「与原消费时间距离最近」选唯一最近的一笔；
     *    最近距离**并列**时不自动（保留待核对），不再用 eventId 打破并列；
     * 5. 多笔退款选中同一笔原消费时，先校验合计不超过剩余额度；超出的整组保留待核对，
     *    避免按处理顺序任意牺牲某一笔。
     *
     * 写入仍走 [insertLinkLocked] 的完整校验；任何一笔失败只跳过该笔，不部分覆盖其他关系。
     */
    /**
     * v0.14.0：按批次删除关联。
     *
     * 真实账单全量重建时一处导出就有上千条 AUTO 关联，一次性 `IN (…)` 会超过
     * SQLite 的绑定变量上限（`too many SQL variables`），重建直接失败。
     * 这里控制在 [LINK_DELETE_BATCH] 条以内，语义不变（仍在一个事务里）。
     */
    private suspend fun deleteLinksInBatches(dao: FinanceDao, linkIds: Collection<String>) {
        if (linkIds.isEmpty()) return
        linkIds.toList().chunked(LINK_DELETE_BATCH).forEach { batch -> dao.deleteEventLinksByIds(batch) }
    }

    /**
     * 原子重建退款关联：只替换明确标记为 AUTO 的历史行。
     * MANUAL/UNKNOWN 关联参与容量校验并始终保留；任何新写入冲突都会让整个事务回滚。
     */
    suspend fun rebuildRefundLinks(rule: RefundAutoMatchRule = RefundAutoMatchRules.DEFAULT): RefundRebuildResult =
        withContext(Dispatchers.IO) {
            database.withTransaction {
                val dao = database.dao()
                val replaceable = dao.allEventLinks()
                    .filter { it.kind == LinkKind.REFUND.name && LinkOrigin.fromIdOrUnknown(it.origin) == LinkOrigin.AUTO }
                    .map { it.linkId }
                    .toSet()
                deleteLinksInBatches(dao, replaceable)
                val matched = autoMatchRefundsLocked(
                    dao = dao,
                    rule = rule,
                    ignoredRefundLinkIds = replaceable,
                    // v0.14.0：重建是**整本账**的批量操作，不能因为某一笔银行流水
                    // 已经作为钱包记录的资金来源（同一笔物理交易的另一条腿）就整批失败：
                    // 这类冲突按「跳过并计数」处理，冲突明细由 skippedConflicts 报告。
                    failOnConflict = false,
                )
                RefundRebuildResult(removedLinks = replaceable.size, matched = matched)
            }
        }

    /**
     * 原子重建跨来源关联：只替换明确标记为 AUTO 的历史行，人工/未知来源保留。
     */
    suspend fun rebuildSameTransactionLinks(
        documentId: String? = null,
        rule: SameTransactionAutoMatchRule = SameTransactionAutoMatchRules.DEFAULT,
    ): SameTransactionRebuildResult = withContext(Dispatchers.IO) {
        database.withTransaction {
            val dao = database.dao()
            val scopedEventIds = documentId?.let { dao.eventIdsForDocument(it).toSet() }
            val allSameLinks = dao.allEventLinks()
                .filter { it.kind == LinkKind.SAME_TRANSACTION.name }
            val linksBySecondary = allSameLinks.groupBy { it.secondaryEventId }
            val replaceable = linksBySecondary.values
                .filter { group ->
                    group.all { LinkOrigin.fromIdOrUnknown(it.origin) == LinkOrigin.AUTO } &&
                        (scopedEventIds == null || group.any {
                            it.primaryEventId in scopedEventIds || it.secondaryEventId in scopedEventIds
                        })
                }
                .flatten()
                .map { it.linkId }
                .toSet()
            deleteLinksInBatches(dao, replaceable)
            val matched = autoMatchSameTransactionsLocked(
                dao = dao,
                documentId = documentId,
                rule = rule,
                ignoredSameLinkIds = replaceable,
                failOnConflict = true,
            )
            SameTransactionRebuildResult(removedLinks = replaceable.size, matched = matched)
        }
    }

    suspend fun autoMatchRefunds(rule: RefundAutoMatchRule = RefundAutoMatchRules.DEFAULT): RefundAutoMatchResult =
        withContext(Dispatchers.IO) {
            database.withTransaction { autoMatchRefundsLocked(database.dao(), rule) }
        }

    /**
     * 历史重算（规格 §5.4-4）：退款 / 跨来源重新对账的**只读预演**。
     *
     * 实现方式是把真实的 [rebuildSameTransactionLinks] + [rebuildRefundLinks] 在一个事务里
     * 跑一遍，拿到结果后**主动回滚**。这样预览与实际应用永远同源，不会出现
     * 「预览算一套、应用写另一套」——那正是规格里反复强调不能有的假成功。
     */
    suspend fun previewLinkReconciliation(): LinkReconciliationPreview = withContext(Dispatchers.IO) {
        val dao = database.dao()
        val before = dao.allEventLinks()
        var after: List<EventLinkRow> = before
        try {
            database.withTransaction {
                rebuildSameTransactionLinks()
                rebuildRefundLinks()
                after = dao.allEventLinks()
                throw LinkPreviewRollback()
            }
        } catch (_: LinkPreviewRollback) {
            // 预期路径：事务已经整体回滚，库内没有留下任何写入。
        }
        val amounts = dao.compactRows(COMPACT_SCAN_LIMIT).associateBy { it.eventId }
        fun refundRowsOf(links: List<EventLinkRow>): List<RefundLinkRow> = links
            .filter { it.kind == LinkKind.REFUND.name }
            .mapNotNull { link ->
                val refund = amounts[link.secondaryEventId] ?: return@mapNotNull null
                RefundLinkRow(
                    linkId = link.linkId,
                    primaryEventId = link.primaryEventId,
                    secondaryEventId = link.secondaryEventId,
                    amountDecimal = refund.amountDecimal,
                    currency = refund.currency,
                )
            }
        val beforeIds = before.map { it.linkId }.toSet()
        val afterIds = after.map { it.linkId }.toSet()
        val added = after.filter { it.linkId !in beforeIds }
        val removed = before.filter { it.linkId !in afterIds }
        LinkReconciliationPreview(
            refundAdded = added.count { it.kind == LinkKind.REFUND.name },
            refundRemoved = removed.count { it.kind == LinkKind.REFUND.name },
            crossSourceAdded = added.count { it.kind == LinkKind.SAME_TRANSACTION.name },
            crossSourceRemoved = removed.count { it.kind == LinkKind.SAME_TRANSACTION.name },
            refundSampleEventIds = added.filter { it.kind == LinkKind.REFUND.name }
                .take(SAMPLE_LINKS)
                .map { it.primaryEventId },
            crossSourceSampleEventIds = added.filter { it.kind == LinkKind.SAME_TRANSACTION.name }
                .take(SAMPLE_LINKS)
                .map { it.primaryEventId },
            refundLinksAfter = refundRowsOf(after),
            crossLinksAfter = after.filter { it.kind == LinkKind.SAME_TRANSACTION.name },
        )
    }

    /** 预演用的内部信号：抛出即回滚，不写库、不报错。 */
    private class LinkPreviewRollback : RuntimeException()

    /** Must be called from the caller's single Room transaction. */
    private suspend fun autoMatchRefundsLocked(
        dao: FinanceDao,
        rule: RefundAutoMatchRule,
        ignoredRefundLinkIds: Set<String> = emptySet(),
        failOnConflict: Boolean = false,
    ): RefundAutoMatchResult {
        val links = dao.allEventLinks()
        val compact = dao.compactRows(COMPACT_SCAN_LIMIT)
        currentCoroutineContext().ensureActive()
        // 「自动匹配全部」处理扫描范围内的全部退款锚点，不沿用 UI 候选的 50 条上限。
        val plan = buildRefundPlan(
            dao,
            compact,
            links,
            maxAnchors = COMPACT_SCAN_LIMIT,
            ignoredRefundLinkIds = ignoredRefundLinkIds,
            // v0.14.0: whole-ledger rebuild also clears cross-source links, so no shadow
            // row needs to be skipped; wallet-side payments may take part as shadows so
            // refunds hang on the row the user sees, not only on the bank copy.
            includeRefundsOfLinkedPayments = true,
        )
        val orderRootOf = orderRootOfFactory(compact, links.filter { it.kind == LinkKind.SAME_TRANSACTION.name })

        var ambiguous = 0
        var unmatched = 0

        // v0.13.16 组合匹配（1 对多）：商户一致、多笔退款加起来正好等于剩余额度。
        // 放在单笔匹配之前 —— 这类证据比「单笔部分退款」强，也能避免
        // 「先随便配上一笔小的、剩下的越差越远」。
        val groupRefundIds = mutableSetOf<String>()
        val groupTotals = LinkedHashMap<String, BigDecimal>()
        val groupLinks = LinkedHashMap<String, List<LinkCandidateRow>>()
        val claimedBy = HashMap<String, MutableList<String>>()
        val tentative = ArrayList<Pair<String, List<LinkCandidateRow>>>()
        for (payment in plan.payments) {
            currentCoroutineContext().ensureActive()
            val gross = ReconciliationRules.amount(payment.amountDecimal) ?: continue
            val used = refundedAmount(plan.refundedByParent[payment.eventId].orEmpty(), payment.currency)
            val remaining = gross.subtract(used)
            if (remaining.signum() <= 0) continue
            val pool = refundGroupPool(payment, remaining, plan.anchors, orderRootOf, groupRefundIds)
            if (pool.size < 2) continue
            val groups = exactRefundGroups(pool, remaining)
            // 有且只有一种凑法时才自动配：两种以上凑法说明证据不足，交给人判断。
            if (groups.size != 1) continue
            val parts = groups.single()
            tentative += payment.eventId to parts
            parts.forEach { claimedBy.getOrPut(it.eventId) { ArrayList() } += payment.eventId }
        }
        // 同一笔退款被两笔付款同时认领 → 两边都不自动配，避免凭空造出关联。
        for ((paymentId, parts) in tentative) {
            if (parts.any { (claimedBy[it.eventId]?.size ?: 0) > 1 }) {
                ambiguous++
                continue
            }
            groupLinks[paymentId] = parts
            parts.forEach { groupRefundIds += it.eventId }
            groupTotals[paymentId] = parts.fold(BigDecimal.ZERO) { total, part ->
                total + (ReconciliationRules.amount(part.amountDecimal) ?: BigDecimal.ZERO)
            }
        }

        val eligible = LinkedHashMap<String, List<ScoredSuggestion>>()
        val orderedAnchors = plan.anchors.sortedWith(compareBy({ it.occurredAtText }, { it.eventId }))
        for (anchor in orderedAnchors) {
            currentCoroutineContext().ensureActive()
            if (anchor.eventId in groupRefundIds) continue
            val candidates = plan.candidatesByAnchor[anchor.eventId].orEmpty()
            if (candidates.isEmpty()) {
                unmatched++
                continue
            }
            // 默认规则：只要存在同商户、同币种、同金额候选，就优先在这组里按时间最近选择；
            // 真实账单里一笔退款常常同时对上「订单号相同的付款」和「店名相近但无订单号的付款」，
            // 旧口径把这两组一起交给「最近时间唯一」投票，于是本该自动确认的退款永远停在待核对。
            val orderRootCandidates = candidates.filter { suggestion ->
                ReconciliationRules.isSameRefundOrderRoot(suggestion.payment.nativeId, suggestion.anchor.nativeId)
            }
            val primaryCandidates = orderRootCandidates.ifEmpty { candidates }
            val primaryExact = primaryCandidates.filter { it.paymentAmount.compareTo(it.refundAmount) == 0 }
            val ruleCandidates = when (rule) {
                RefundAutoMatchRule.MERCHANT_CURRENCY_AMOUNT_NEAREST -> primaryExact.ifEmpty { primaryCandidates }
                RefundAutoMatchRule.MERCHANT_CURRENCY_NEAREST -> primaryCandidates
            }
            if (ruleCandidates.isEmpty() ||
                (primaryExact.isEmpty() && ruleCandidates.map { it.paymentAmount.stripTrailingZeros() }.distinct().size > 1)
            ) {
                ambiguous++
                continue
            }
            eligible[anchor.eventId] = ruleCandidates
        }

        // 多笔退款争抢同一付款时，只有所有候选都指向这一笔付款且总额超出额度，
        // 才整组保留待核对；存在多笔同额付款时按剩余额度逐笔分配。
        val blockedByCapacity = mutableSetOf<String>()
        eligible.values.flatten().groupBy { it.payment.eventId }.forEach { (paymentId, candidates) ->
            val anchorsForPayment = candidates.map { it.anchor.eventId }.distinct()
            val onlyThisPayment = anchorsForPayment.all { anchorId ->
                eligible[anchorId].orEmpty().map { it.payment.eventId }.distinct() == listOf(paymentId)
            }
            if (onlyThisPayment) {
                val payment = candidates.first().payment
                val existingUsed = refundedAmount(plan.refundedByParent[paymentId].orEmpty(), payment.currency)
                val demand = candidates.distinctBy { it.anchor.eventId }
                    .fold(BigDecimal.ZERO) { total, suggestion -> total + suggestion.refundAmount }
                if (demand > candidates.first().paymentAmount.subtract(existingUsed)) blockedByCapacity += anchorsForPayment
            }
        }

        val allocated = HashMap<String, BigDecimal>(groupTotals)
        val chosen = ArrayList<ScoredSuggestion>()
        for (anchor in orderedAnchors) {
            val candidates = eligible[anchor.eventId] ?: continue
            if (anchor.eventId in blockedByCapacity) {
                ambiguous++
                continue
            }
            val available = candidates.filter { candidate ->
                val existingUsed = refundedAmount(plan.refundedByParent[candidate.payment.eventId].orEmpty(), candidate.payment.currency)
                val alreadyAllocated = allocated[candidate.payment.eventId] ?: BigDecimal.ZERO
                candidate.refundAmount <= candidate.paymentAmount.subtract(existingUsed).subtract(alreadyAllocated)
            }
            val rank = RefundAutoRanking.choose(
                available.map { RefundCandidateRank(refundTimeDistance(it), it.payment.eventId) },
            )
            if (rank == null) {
                ambiguous++
                continue
            }
            val selected = available.first {
                it.payment.eventId == rank.paymentEventId && refundTimeDistance(it) == rank.timeDistanceMillis
            }
            chosen += selected
            allocated[selected.payment.eventId] = (allocated[selected.payment.eventId] ?: BigDecimal.ZERO) + selected.refundAmount
        }

        var matched = 0
        var skipped = 0
        // 组合匹配一次性落库：几笔退款必须一起写，单独写一半会让净额中途变成错的。
        for ((paymentId, parts) in groupLinks) {
            currentCoroutineContext().ensureActive()
            for (part in parts) {
                currentCoroutineContext().ensureActive()
                try {
                    insertLinkLocked(dao, LinkKind.REFUND, paymentId, part.eventId, LinkOrigin.AUTO)
                    matched++
                } catch (error: ReconciliationException) {
                    if (failOnConflict) throw error
                    skipped++
                }
            }
        }
        for ((paymentId, group) in chosen.groupBy { it.payment.eventId }) {
            currentCoroutineContext().ensureActive()
            for (suggestion in group.sortedWith(compareBy({ it.anchor.occurredAtText }, { it.anchor.eventId }))) {
                currentCoroutineContext().ensureActive()
                try {
                    insertLinkLocked(dao, LinkKind.REFUND, paymentId, suggestion.anchor.eventId, LinkOrigin.AUTO)
                    matched++
                } catch (error: ReconciliationException) {
                    if (failOnConflict) throw error
                    skipped++
                }
            }
        }
        return RefundAutoMatchResult(
            matchedPairs = matched,
            ambiguousRefunds = ambiguous,
            unmatchedRefunds = unmatched,
            skippedConflicts = skipped,
        )
    }

    private suspend fun suggestionsFromPlan(
        dao: FinanceDao,
        plan: RefundPlan,
        limit: Int,
    ): List<RefundSuggestion> {
        if (limit <= 0 || plan.anchors.isEmpty()) return emptyList()
        val scored = plan.anchors.flatMap { anchor ->
            plan.candidatesByAnchor[anchor.eventId].orEmpty().take(SUGGESTIONS_PER_ANCHOR)
        }
        val chosen = scored
            .sortedWith(
                compareByDescending<ScoredSuggestion> { it.score }
                    .thenByDescending { it.anchor.occurredAtText }
                    .thenBy { it.payment.eventId },
            )
            .take(limit)
        if (chosen.isEmpty()) return emptyList()
        val ids = (chosen.map { it.payment.eventId } + chosen.map { it.anchor.eventId }).distinct()
        val byId = loadProjections(dao, ids).associateBy { it.eventId }
        return chosen.mapNotNull { suggestion ->
            val payment = byId[suggestion.payment.eventId] ?: return@mapNotNull null
            val refund = byId[suggestion.anchor.eventId] ?: return@mapNotNull null
            RefundSuggestion(payment, refund, suggestion.reasons)
        }
    }

    /**
     * v0.13.5 只读自检：回答「我的退款数据是不是坏的」。
     *
     * 全部基于既有投影与 [buildRefundPlan]，**不写库**，也不会改变任何关联状态。
     * 用于区分两种情况：
     * - 能对上原消费但未关联 → 只是没跑自动匹配，点一次即可；
     * - 方向未知 / 无订单号 → 数据形态问题，重导也不会修（重复行直接跳过）。
     */
    suspend fun auditRefundData(sampleLimit: Int = 20): RefundDataAudit = withContext(Dispatchers.IO) {
        val dao = database.dao()
        val compact = dao.compactRows(COMPACT_SCAN_LIMIT)
        val links = dao.allEventLinks()
        ensureActive()

        val refundRows = compact.filter { RefundRecognition.isRefund(it) }
        if (refundRows.isEmpty()) return@withContext RefundDataAudit()

        val linkedRefundIds = links
            .filter { it.kind == LinkKind.REFUND.name }
            .map { it.secondaryEventId }
            .toSet()
        val plan = buildRefundPlan(dao, compact, links, maxAnchors = COMPACT_SCAN_LIMIT)
        val unlinkedMatchable = plan.anchors.filter { anchor ->
            anchor.eventId !in linkedRefundIds && plan.candidatesByAnchor[anchor.eventId].orEmpty().isNotEmpty()
        }
        RefundDataAudit(
            refundRowCount = refundRows.size,
            linkedRefundCount = refundRows.count { it.eventId in linkedRefundIds },
            matchableButUnlinked = unlinkedMatchable.size,
            unknownDirectionCount = refundRows.count { it.direction.equals("UNKNOWN", ignoreCase = true) },
            rootlessCount = refundRows.count { ReconciliationRules.refundOrderRoot(it.nativeId).isEmpty() },
            rootlessUnlinkedCount = refundRows.count {
                it.eventId !in linkedRefundIds && ReconciliationRules.refundOrderRoot(it.nativeId).isEmpty()
            },
            orphanRefundSamples = unlinkedMatchable.take(sampleLimit).map { anchor ->
                RefundAuditSample(
                    eventId = anchor.eventId,
                    occurredAtText = anchor.occurredAtText,
                    amountDecimal = anchor.amountDecimal,
                    merchant = anchor.merchant,
                    status = anchor.status,
                    direction = anchor.direction,
                    nativeId = anchor.nativeId,
                )
            },
        )
    }

    /**
     * v0.13.6：账本概况（只读）。先确认「本该在库里的那笔是否真的导进来了」。
     *
     * 用户「996 搜不到」的第一种解释不是匹配算法，而是**这份账单根本没导进来**，
     * 所以这里给出总笔数、起止时间、逐月笔数、退款数，用来把「数据没进来」和
     * 「数据进来了但没配上」彻底分开。
     */
    suspend fun ledgerOverview(): LedgerOverview = withContext(Dispatchers.IO) {
        val rows = database.dao().compactRows(COMPACT_SCAN_LIMIT)
        ensureActive()
        if (rows.isEmpty()) return@withContext LedgerOverview()
        val dates = rows.map { it.occurredAtText.trim() }.filter { it.length >= 7 }
        LedgerOverview(
            totalRows = rows.size,
            earliest = dates.minOrNull(),
            latest = dates.maxOrNull(),
            byProvider = rows.groupingBy { it.providerId }.eachCount().toSortedMap(),
            byMonth = rows
                .map { it.occurredAtText.trim().take(7) }
                .filter { it.length == 7 && it[4] == '-' }
                .groupingBy { it }
                .eachCount()
                .toSortedMap(),
            refundRows = rows.count { RefundRecognition.isRefund(it) },
            unknownDirection = rows.count {
                it.direction.isBlank() || it.direction.equals("UNKNOWN", ignoreCase = true)
            },
            january2026Rows = rows.count { it.occurredAtText.trim().startsWith("2026-01") },
        )
    }

    /**
     * v0.13.6：把「某一笔」退款/消费在库里的真实字段全部摊开（只读）。
     *
     * 只统计数量无法回答「那笔 996 到底怎么了」，所以这里接受任意子串（金额、商户、订单号片段），
     * 命中后返回完整字段 + 一句话结论 [RefundRowDiagnosis.verdict]。
     */
    suspend fun diagnoseRows(query: String, limit: Int = 30): List<RefundRowDiagnosis> =
        withContext(Dispatchers.IO) {
            val needle = query.trim().lowercase(Locale.ROOT)
            if (needle.isEmpty()) return@withContext emptyList()
            val dao = database.dao()
            val compact = dao.compactRows(COMPACT_SCAN_LIMIT)
            ensureActive()
            val links = dao.allEventLinks()
            val parentOfRefund = links
                .filter { it.kind == LinkKind.REFUND.name }
                .associate { it.secondaryEventId to it.primaryEventId }
            val childrenByParent = links
                .filter { it.kind == LinkKind.REFUND.name }
                .groupingBy { it.primaryEventId }
                .eachCount()
            val shadowIds = links.filter { it.kind == LinkKind.SAME_TRANSACTION.name }
                .map { it.secondaryEventId }
                .toSet()
            val refundSecondaryIds = parentOfRefund.keys
            // v0.14.0：两端是否是「同一笔钱」要看每一行已有的关联数量，而不是只看同订单号。
            val eventLinkCounts = links
                .flatMap { listOf(it.primaryEventId, it.secondaryEventId) }
                .groupingBy { it }
                .eachCount()
            val rowsByRoot = compact
                .filter { ReconciliationRules.refundOrderRoot(it.nativeId).isNotEmpty() }
                .groupBy { ReconciliationRules.refundOrderRoot(it.nativeId) }
            compact
                .asSequence()
                .filter { row ->
                    listOf(
                        row.amountDecimal,
                        row.merchant,
                        row.product,
                        row.status,
                        row.occurredAtText,
                        row.nativeId.orEmpty(),
                    ).any { it.lowercase(Locale.ROOT).contains(needle) }
                }
                .take(limit)
                .map { row ->
                    val root = ReconciliationRules.refundOrderRoot(row.nativeId)
                    val siblings = rowsByRoot[root].orEmpty()
                        .filter { it.eventId != row.eventId }
                        .map { "${it.eventId} · ${it.direction} · ${it.amountDecimal} · ${it.status}" }
                    val isRefund = RefundRecognition.isRefund(row)
                    // v0.13.14：逐行说明「同订单号的那一行为什么没配成」。
                    // 用户已经三次反馈「还是匹配不上」，只给 eventId 等于什么都没说。
                    val siblingVerdicts = rowsByRoot[root].orEmpty()
                        .filter { it.eventId != row.eventId }
                        .map { sibling -> "${sibling.eventId} · ${sibling.direction} · ${sibling.amountDecimal} · ${sibling.status} —— ${siblingBlockReason(sibling, row, shadowIds, refundSecondaryIds, eventLinkCounts)}" }
                    val paymentBlock = when {
                        row.direction != "OUT" -> "方向是 ${row.direction}，只有支出才能当退款原单。"
                        row.eventId in shadowIds ->
                            "它被标记为另一笔交易的银行影子行（同一笔的跨平台副本），不参与退款匹配。"
                        SelfTransferDecision.fromIdOrNull(row.selfTransferDecision) == SelfTransferDecision.SELF ->
                            "它被本人标记为「本人账户互转」，不参与退款匹配。"
                        ReconciliationRules.refundParentAmount(
                            ReconciliationRules.rowOf(row),
                            allowNeedsReview = true,
                        ) == null && !row.status.contains("关闭") ->
                            "状态「${row.status}」不是已完成的付款，也不是「交易关闭」，所以不能当退款原单。"
                        else -> null
                    }
                    val blockReason = when {
                        // v0.13.18：账单没写退款字样、但方向是入账且金额可用的记录。
                        //
                        // 招行把退款写成普通入账（`林斌浩 +6.22 银联快捷支付`，状态「未知」），
                        // 于是它既不算「退款线索」也不会被自动匹配 —— 用户看到的结论只有
                        // 「没被识别为退款」，没有任何下一步。这里直接告诉他能怎么办。
                        !isRefund -> if ((row.direction == "IN" || row.direction == "UNKNOWN") &&
                            ReconciliationRules.refundSecondaryAmount(
                                ReconciliationRules.rowOf(row),
                                allowReviewException = true,
                            ) != null
                        ) {
                            "账单没写退款字样，所以它不算「退款线索」，不会被自动匹配。" +
                                "但它的方向是入账、金额可用 —— 可以作为退款入账去找同额的原消费：" +
                                "在「退款匹配」里按金额搜一笔同额支出，或在这笔的详情里手动关联。"
                        } else {
                            null
                        }
                        row.direction != "IN" && row.direction != "UNKNOWN" ->
                            "方向是 ${row.direction}，而退款锚点只取「收入」或「方向未知」。"
                        row.eventId in shadowIds ->
                            "它被标记为另一笔交易的银行影子行（同一笔的跨平台副本），不参与匹配。"
                        row.eventId in refundSecondaryIds ->
                            "它已经作为退款关联到别的原消费了。"
                        SelfTransferDecision.fromIdOrNull(row.selfTransferDecision) == SelfTransferDecision.SELF ->
                            "它被本人手动标记为「本人账户互转」，不参与退款匹配。"
                        ReconciliationRules.refundSecondaryAmount(
                            ReconciliationRules.rowOf(row),
                            allowReviewException = true,
                        ) == null -> "算不出可抵扣金额（状态「${row.status}」不是已完成的退款）。"
                        else -> null
                    }
                    RefundRowDiagnosis(
                        eventId = row.eventId,
                        providerId = row.providerId,
                        occurredAtText = row.occurredAtText,
                        amountDecimal = row.amountDecimal,
                        currency = row.currency,
                        direction = row.direction,
                        status = row.status,
                        eventType = row.eventType,
                        quality = row.quality,
                        merchant = row.merchant,
                        product = row.product,
                        nativeId = row.nativeId,
                        orderRoot = root,
                        recognizedAsRefund = isRefund,
                        refundAmountUsable = ReconciliationRules
                            .refundSecondaryAmount(ReconciliationRules.rowOf(row), allowReviewException = true) != null,
                        parentAmountUsable = ReconciliationRules
                            .refundParentAmount(ReconciliationRules.rowOf(row), allowNeedsReview = true) != null,
                        linkedParentEventId = parentOfRefund[row.eventId],
                        linkedChildCount = childrenByParent[row.eventId] ?: 0,
                        sameRootRows = siblings,
                        sameRootVerdicts = siblingVerdicts,
                        paymentBlockReason = paymentBlock,
                        anchorBlockReason = blockReason,
                    )
                }
                .toList()
        }

    /**
     * v0.13.14：同订单号的某一行**为什么没配成**这一行。
     *
     * 只回答「哪一条硬条件挡住的」，不猜、不给概率。
     */
    private fun siblingBlockReason(
        sibling: LinkCandidateRow,
        row: LinkCandidateRow,
        shadowIds: Set<String>,
        refundSecondaryIds: Set<String>,
        eventLinkCounts: Map<String, Int>,
    ): String {
        if (sibling.eventId in shadowIds) {
            return "它被当成另一笔交易的跨平台副本（银行影子行），不参与退款匹配"
        }
        if (SelfTransferDecision.fromIdOrNull(sibling.selfTransferDecision) == SelfTransferDecision.SELF) {
            return "它被标记为「本人账户互转」，不参与退款匹配"
        }
        if (sibling.eventId in refundSecondaryIds) {
            return "它已经作为退款关联到别的原消费了"
        }
        if (sibling.eventId == row.eventId) return "它是这一行本身"
        if (row.direction == "IN" || row.direction == "UNKNOWN") {
            // 这一行是退款，那兄弟行必须是「支出」才有资格当原单。
            if (sibling.direction != "OUT") {
                return "方向是「${sibling.direction}」，而退款原单必须是「支出」"
            }
            val mine = ReconciliationRules.amount(row.amountDecimal)
            val theirs = ReconciliationRules.amount(sibling.amountDecimal)
            if (mine != null && theirs != null && mine.compareTo(theirs) != 0) {
                return "金额 ${sibling.amountDecimal} 与这笔退款 ${row.amountDecimal} 不一致（部分退款需要自己确认）"
            }
            if (!sibling.status.contains("关闭") &&
                ReconciliationRules.refundParentAmount(ReconciliationRules.rowOf(sibling), allowNeedsReview = true) == null
            ) {
                return "状态「${sibling.status}」不是已完成的付款，也不是「交易关闭」"
            }
            if (!isJointlyAutoLinkable(sibling, row, eventLinkCounts)) {
                return "同一笔交易在两端都出现过（跨来源已关联），退款要在任意一端的原付款上关联；" +
                    "这一行的对应端已经关联了，按「同一笔交易」计算，不需要再挂一次退款"
            }
            return "条件都满足了 —— 如果它还是没配上，说明问题在别的环节，这条诊断本身有 bug，请反馈"
        }
        // 这一行是支出，兄弟行是退款。
        if (sibling.direction == "IN" || sibling.direction == "UNKNOWN") {
            if (!RefundRecognition.isRefund(sibling) &&
                ReconciliationRules.refundSecondaryAmount(ReconciliationRules.rowOf(sibling), allowReviewException = true) == null
            ) {
                // v0.14.0：招商银行把退款写成普通入账（`支付宝-Heycars +0.40 / 未知`），
                // 没有「退款」字样，但方向是入账、金额可用 —— 可以当退款候选，
                // 只是「是不是退款」需要人工确认，这里如实说出来。
                return "方向是收入但没有退款字样（招商银行常把退款写成普通入账），" +
                    "金额可用时可以当退款候选，需要人工确认；自动匹配不会把普通入账当退款"
            }
            val mine = ReconciliationRules.amount(row.amountDecimal)
            val theirs = ReconciliationRules.amount(sibling.amountDecimal)
            if (mine != null && theirs != null && mine.compareTo(theirs) != 0) {
                return "退款金额 ${sibling.amountDecimal} 与原单 ${row.amountDecimal} 不一致（部分退款需要自己确认）"
            }
            if (!isJointlyAutoLinkable(row, sibling, eventLinkCounts)) {
                return "同一笔交易在两端都出现过（跨来源已关联），退款要在任意一端的原付款上关联；" +
                    "这一行的对应端已经关联了，按「同一笔交易」计算，不需要再挂一次退款"
            }
            return "条件都满足了 —— 如果它还是没配上，说明问题在别的环节，这条诊断本身有 bug，请反馈"
        }
        return "方向是「${sibling.direction}」，与这一行既不构成退款也不构成原单"
    }

    /**
     * v0.14.0：同订单号的两行是否还能**一起**自动关联。
     *
     * 原始账单里「支付宝-Heycars -16.80」和招行「支付宝-Heycars -16.80」是同一笔钱的两端；
     * 其中一端和它的退款可能已经通过「同一笔交易」关联上了（招行侧写的是「支付宝-Heycars」，
     * 所以退款在招行那端配对最直接）。这种时候再给另一端挂一次同一个退款，只是第二份投影；
     * 只有两端都**还没有任何关联**时，才把「原付款 ↔ 退款」自动挂到这一行上。
     */
    private fun isJointlyAutoLinkable(
        first: LinkCandidateRow,
        second: LinkCandidateRow,
        eventLinkCounts: Map<String, Int>,
    ): Boolean = eventLinkCounts[first.eventId].orZero() == 0 && eventLinkCounts[second.eventId].orZero() == 0

    private fun Int?.orZero(): Int = this ?: 0

    private class RefundPlan(
        val anchors: List<LinkCandidateRow>,
        val candidatesByAnchor: Map<String, List<ScoredSuggestion>>,
        val refundedByParent: Map<String, List<RefundLinkRow>>,
        /** v0.13.16：可作为退款原付款的支出行（组合匹配要按付款反查）。 */
        val payments: List<LinkCandidateRow> = emptyList(),
    )
    /**
     * 一次性计算退款锚点与全部候选（不截断），供候选展示、批量自动匹配和整理页共用。
     */
    private suspend fun buildRefundPlan(
        dao: FinanceDao,
        compact: List<LinkCandidateRow>,
        links: List<EventLinkRow>,
        maxAnchors: Int = MAX_REFUND_ANCHORS,
        ignoredRefundLinkIds: Set<String> = emptySet(),
        includeRefundsOfLinkedPayments: Boolean = false,
    ): RefundPlan {
        val sameLinks = links.filter { it.kind == LinkKind.SAME_TRANSACTION.name }
        val refundLinks = links.filter {
            it.kind == LinkKind.REFUND.name && it.linkId !in ignoredRefundLinkIds
        }
        // 跨来源（钱包 ↔ 银行）的同一笔交易会把银行侧记录遮住；只有在允许「已关联付款的退款」
        // 以影子身份参与时，才保留这些影子行 —— 否则退款会挂在影子行上、对主行毫无作用。
        val shadowIds = sameLinks.map { it.secondaryEventId }.toSet()
        val shadowOf = sameLinks.groupBy({ it.secondaryEventId }, { it.primaryEventId })
        val refundSecondaryIds = refundLinks.map { it.secondaryEventId }.toSet()
        // v0.14.0: a REAL refund row (refund wording + completed status) is a refund candidate no
        // matter which leg owns it. The wallet copy of a refund is often linked to the bank copy
        // first (cross-source), so filtering anchors by "not a refund secondary" silently dropped
        // such refunds and left the wallet payment at its full amount.
        val refundRows = compact.filter { RefundRecognition.isRefund(it) }.map { it.eventId }.toSet()
        // 已经确认抵扣的退款不再当锚点：否则它会在「待核对候选」里重复出现，
        // 用户会以为自动匹配没生效。重建（rebuild）前会先删掉 AUTO 关联，因此那里不受影响。
        val alreadyLinkedRefunds = refundSecondaryIds
        val refundedByParent = dao.refundLinkRows()
            .filter { it.linkId !in ignoredRefundLinkIds }
            .groupBy { it.primaryEventId }

        // v0.14.0：支付宝把退款行导出成「不计收支」，解析后的方向是 OUT —— 只在 IN/UNKNOWN 里找
        // 退款锚点会漏掉这一整类真实退款。凡是**退款语义**（`RefundRecognition`）且金额可作退款入账的
        // 记录都可以当锚点，方向只用来收窄候选项（同方向不能跟自己配对，见下方 `payment.eventId == anchor.eventId`）。
        val anchors = compact
            .asSequence()
            .filter {
                it.direction == "IN" || it.direction == "UNKNOWN" || RefundRecognition.isRefund(it)
            }
            // 重建（includeRefundsOfLinkedPayments = true）时，被跨来源关联遮蔽的退款行照样要当锚点，
            // 否则银行腿的退款永远等不到自己的付款；界面上的「待核对」列表则要跳过这类影子行，
            // 否则已经通过钱包腿抵扣过的退款会以「未匹配」再出现一次。
            .filter { includeRefundsOfLinkedPayments || it.eventId !in shadowIds }
            .filter { it.eventId !in alreadyLinkedRefunds }
            .filter { SelfTransferDecision.fromIdOrNull(it.selfTransferDecision) != SelfTransferDecision.SELF }
            .filter { RefundRecognition.isRefund(it) }
            .filter {
                ReconciliationRules.refundSecondaryAmount(
                    ReconciliationRules.rowOf(it),
                    allowReviewException = true,
                ) != null
            }
            .filter { ReconciliationRules.instant(it.occurredAtText) != null }
            .sortedByDescending { it.occurredAtText }
            .take(maxAnchors)
            .toList()

        if (anchors.isEmpty()) return RefundPlan(emptyList(), emptyMap(), refundedByParent, emptyList())

        // v0.13.5 修复「支付宝退款漏配」的根因：
        // 支付宝导出把卖家名永久脱敏成 `zo**9` / `tb**2`，同店名候选表因此经常查不到东西；
        // 真正的强证据是订单号根号（`<原单号>` vs `<原单号>_<退款流水号>`）+ 金额 + 时间，
        // 它不受脱敏影响。修复前只有「标准店名命中」才会继续往下走，店名对不上时这些证据
        // 根本没有机会被检查，于是 2026-04-26 ¥11.80、2026-01-07 ¥996.00 这类
        // 「交易关闭 + 全额退款」永远停在待匹配。现在两条路径取并集。
        // v0.14.0：付款是否「被另一来源的真实付款遮住」必须按候选逐一判断 —— 招行账单与支付宝的订单号、
        // 移出付款池，导致「钱包侧付款 + 钱包侧退款」永远配不上、净支出停在全额。
        // 【写死】A 被某种关联遮蔽、B 是 A 的伙伴，则 B 与 A 是同一笔物理交易，B 也必须视为遮蔽。
        // 只放行方向为支出的行。客户端的「退款整理」允许沿用旧的宽松口径
        // （includeRefundsOfLinkedPayments = true）。
        fun camouflagedByOtherSourcePayment(row: LinkCandidateRow): Boolean =
            shadowOf[row.eventId].orEmpty().any { primary ->
                primary != row.eventId &&
                    compact.any { other ->
                        other.eventId == primary &&
                            other.direction == "OUT" &&
                            !RefundRecognition.isRefund(other) &&
                            ReconciliationRules.refundParentAmount(
                                ReconciliationRules.rowOf(other),
                                allowNeedsReview = true,
                            ) != null
                    }
            }
        val payments = compact
            .asSequence()
            .filter { it.direction == "OUT" || it.direction == "UNKNOWN" }
            .filter { includeRefundsOfLinkedPayments || it.eventId !in shadowIds || !camouflagedByOtherSourcePayment(it) }
            .filter { SelfTransferDecision.fromIdOrNull(it.selfTransferDecision) != SelfTransferDecision.SELF }
            .filter {
                ReconciliationRules.refundParentAmount(ReconciliationRules.rowOf(it), allowNeedsReview = true) != null ||
                    (it.direction == "OUT" && it.status.contains("关闭"))
            }
            .toList()

        val paymentsByKey = payments
            .mapNotNull { row ->
                val store = RefundRecognition.normalizedMerchant(row)
                if (store.isEmpty()) {
                    null
                } else {
                    PaymentKey(row.providerId, row.currency.trim().uppercase(Locale.ROOT), store) to row
                }
            }
            .groupBy({ it.first }, { it.second })

        // 订单根号索引：支付宝原单号是基础号，退款流水在其后追加 `_退款流水号`
        // （个别是 `_refund-uuid` 或 `_20260121ALRP001847461805` 这种非纯数字流水号）。
        // 这是唯一不受商户名脱敏影响的硬证据，因此单独成表、与店名命中互为补充。
        val paymentsByOrderRoot = payments
            .mapNotNull { row ->
                val root = ReconciliationRules.refundOrderRoot(row.nativeId)
                if (root.isEmpty()) {
                    null
                } else {
                    OrderKey(row.providerId, row.currency.trim().uppercase(Locale.ROOT), root) to row
                }
            }
            .groupBy({ it.first }, { it.second })

        val candidatesByAnchor = LinkedHashMap<String, List<ScoredSuggestion>>(anchors.size)
        for (anchor in anchors) {
            currentCoroutineContext().ensureActive()
            val anchorRow = ReconciliationRules.rowOf(anchor)
            val anchorAmount = ReconciliationRules.refundSecondaryAmount(anchorRow, allowReviewException = true)
                ?: continue
            val anchorInstant = ReconciliationRules.instant(anchor.occurredAtText) ?: continue
            val anchorStore = RefundRecognition.normalizedMerchant(anchor)
            // 两条独立路径取并集：同店名（原有规则）+ 同订单根号（v0.13.5 新增）。
            // 任一路径都可能为空，不能因为店名为空或原名查不到就直接放弃这笔退款。
            val orderRoot = ReconciliationRules.refundOrderRoot(anchor.nativeId)
            val orderRootCurrency = anchor.currency.trim().uppercase(Locale.ROOT)
            val storeCandidates = if (anchorStore.isEmpty()) {
                emptyList()
            } else {
                val own = paymentsByKey[PaymentKey(anchor.providerId, orderRootCurrency, anchorStore)].orEmpty()
                // v0.14.0: 支付宝退款行的商户常被写成「退款」或另一段写法，店名路径会落空。
                // 订单号是真实的付款行才有的硬证据 —— 退款继承它的店名，仍要求金额与时间窗口。
                own.ifEmpty {
                    if (orderRoot.isEmpty()) {
                        emptyList()
                    } else {
                        paymentsByOrderRoot[OrderKey(anchor.providerId, orderRootCurrency, orderRoot)]
                            .orEmpty()
                            .mapNotNull { payment ->
                                val store = RefundRecognition.normalizedMerchant(payment)
                                if (store.isEmpty()) {
                                    null
                                } else {
                                    paymentsByKey[PaymentKey(anchor.providerId, orderRootCurrency, store)]
                                }
                            }
                            .flatten()
                            .distinctBy { it.eventId }
                    }
                }
            }
            val orderCandidates = if (orderRoot.isEmpty()) {
                emptyList()
            } else {
                paymentsByOrderRoot[OrderKey(anchor.providerId, orderRootCurrency, orderRoot)].orEmpty()
            }
            val candidates = (orderCandidates + storeCandidates).distinctBy { it.eventId }
            if (candidates.isEmpty()) continue
            val perAnchor = ArrayList<ScoredSuggestion>()
            for (payment in candidates) {
                if (payment.eventId == anchor.eventId) continue
                val exactOrder = ReconciliationRules.isExactRefundOrderPair(payment, anchor)
                val paymentAmount = ReconciliationRules.refundParentAmount(
                    ReconciliationRules.rowOf(payment),
                    allowNeedsReview = true,
                ) ?: ReconciliationRules.refundParentAmountForExactRefundOrder(payment, anchor)
                    ?: ReconciliationRules.closedOrderStoreParentAmount(payment, anchor)
                    ?: continue
                val paymentInstant = ReconciliationRules.instant(payment.occurredAtText) ?: continue
                if (!anchorInstant.notEarlierThan(paymentInstant)) continue
                if (!windowed(anchorInstant, paymentInstant, exactOrder)) continue
                val used = refundedAmount(refundedByParent[payment.eventId].orEmpty(), payment.currency)
                val remaining = paymentAmount.subtract(used)
                if (remaining.signum() <= 0) continue
                if (anchorAmount > remaining) continue
                val reasons = suggestionReasons(payment, anchor, paymentAmount, remaining, anchorAmount)
                var score = 0
                if (anchorAmount.compareTo(paymentAmount) == 0) score += 100
                if (anchorInstant.date == paymentInstant.date) score += 20
                if (RefundRecognition.isRefund(anchor)) score += 5
                // 同订单根号是最硬的证据：商户名脱敏、日期跨天、退款流水号形态各异都不影响。
                if (exactOrder) score += 1000
                perAnchor += ScoredSuggestion(
                    payment = payment,
                    anchor = anchor,
                    reasons = if (exactOrder) {
                        listOf("订单号同一笔：${ReconciliationRules.refundOrderRoot(payment.nativeId)}（退款流水号另加）") +
                            reasons
                    } else {
                        reasons
                    },
                    score = score,
                    anchorInstant = anchorInstant,
                    paymentInstant = paymentInstant,
                    paymentAmount = paymentAmount,
                    refundAmount = anchorAmount,
                )
            }
            candidatesByAnchor[anchor.eventId] = perAnchor.sortedWith(
                compareByDescending<ScoredSuggestion> { it.score }
                    .thenBy { refundTimeDistance(it) }
                    .thenBy { it.payment.occurredAtText }
                    .thenBy { it.payment.eventId },
            )
        }
        return RefundPlan(anchors, candidatesByAnchor, refundedByParent, payments)
    }

    /**
     * v0.14.0：退款的「时间窗口」。
     *
     * 默认沿用 [ReconciliationRules.REFUND_WINDOW_DAYS]；只有**订单根号完全一致**
     * （`原单号_退款流水号`）时才放宽到 [ReconciliationRules.REFUND_EXACT_ORDER_WINDOW_DAYS]：
     * 真实账单里同一笔订单的退款可能跨了将近一年（支付宝 11.00 的消费在十个月后分两笔 3.11 退回），
     * 订单号本身已经比时间更像 Evidence，硬砍窗口只会让真账悬空。
     * 没有订单号（银行流水）的配对**绝不放宽**。
     */
    private fun windowed(from: EventInstant, to: EventInstant, exactOrder: Boolean): Boolean =
        from.withinDays(
            to,
            if (exactOrder) {
                ReconciliationRules.REFUND_EXACT_ORDER_WINDOW_DAYS
            } else {
                ReconciliationRules.REFUND_WINDOW_DAYS
            },
        )

    private fun refundTimeDistance(suggestion: ScoredSuggestion): Long =
        abs(suggestion.anchorInstant.epochMillis - suggestion.paymentInstant.epochMillis)

    /**
     * v0.13.16：为一笔付款找出所有「多笔退款加起来正好等于剩余额度」的组合。
     *
     * 只枚举 2~3 笔：真实账单里 4 笔以上同店同窗口的小额退款极罕见，枚举到 3 笔
     * 已经覆盖拆单/分次退款，而 24 笔池子枚举 3 组合最多 2024 次，代价可接受。
     */
    private fun exactRefundGroups(
        pool: List<LinkCandidateRow>,
        target: BigDecimal,
        maxSize: Int = 3,
        limit: Int = 8,
    ): List<List<LinkCandidateRow>> {
        if (pool.size < 2) return emptyList()
        val amounts = pool.map { ReconciliationRules.amount(it.amountDecimal) ?: BigDecimal.ZERO }
        val results = ArrayList<List<LinkCandidateRow>>()
        fun consider(a: Int, b: Int, c: Int = -1) {
            val sum = amounts[a] + amounts[b] + (if (c >= 0) amounts[c] else BigDecimal.ZERO)
            if (sum.compareTo(target) == 0) {
                results += (if (c >= 0) listOf(pool[a], pool[b], pool[c]) else listOf(pool[a], pool[b]))
            }
        }
        for (i in pool.indices) {
            for (j in i + 1 until pool.size) {
                consider(i, j)
                if (results.size >= limit) return results
            }
        }
        if (maxSize >= 3) {
            for (i in pool.indices) {
                for (j in i + 1 until pool.size) {
                    for (k in j + 1 until pool.size) {
                        consider(i, j, k)
                        if (results.size >= limit) return results
                    }
                }
            }
        }
        return results
    }

    /**
     * v0.14.0：付款行的订单根号。
     *
     * 银行账单没有订单号，但它的跨来源搭档（钱包行）有；根号属于同一笔物理交易，
     * 退款组合匹配必须认这一份根号，否则「招行侧付款 + 两笔钱包侧退款」永远配不上。
     */
    private fun orderRootOfFactory(
        compact: List<LinkCandidateRow>,
        sameLinks: List<EventLinkRow>,
    ): (LinkCandidateRow) -> String {
        val partners = HashMap<String, MutableList<String>>()
        for (link in sameLinks) {
            partners.getOrPut(link.primaryEventId) { ArrayList() } += link.secondaryEventId
            partners.getOrPut(link.secondaryEventId) { ArrayList() } += link.primaryEventId
        }
        val byId = compact.associateBy { it.eventId }
        return { payment ->
            ReconciliationRules.refundOrderRoot(payment.nativeId).ifEmpty {
                partners[payment.eventId].orEmpty()
                    .asSequence()
                    .map { partnerId -> ReconciliationRules.refundOrderRoot(byId[partnerId]?.nativeId) }
                    .firstOrNull { it.isNotEmpty() }
                    .orEmpty()
            }
        }
    }

    /**
     * v0.13.16：一笔付款可参与组合匹配的退款池。
     *
     * 条件全部是硬条件：同平台、同币种、标准店名相同、退款已完成、不早于付款、
     * 在退款窗口内、单笔不超过剩余额度。任何一条不满足都不进池子。
     */
    private fun refundGroupPool(
        payment: LinkCandidateRow,
        remaining: BigDecimal,
        refunds: List<LinkCandidateRow>,
        orderRootOf: (LinkCandidateRow) -> String,
        excluded: Set<String>,
    ): List<LinkCandidateRow> {
        // v0.14.0: 银行账单没有订单号，但它的跨来源搭档（钱包行）有；根号属于同一笔物理交易，
        // 所以组合匹配也必须认这一份根号，否则「招行侧付款 + 两笔钱包侧退款」永远配不上。
        val orderRoot = orderRootOf(payment)
        val store = RefundRecognition.normalizedMerchant(payment)
        val paymentInstant = ReconciliationRules.instant(payment.occurredAtText) ?: return emptyList()
        if (store.isEmpty() && orderRoot.isEmpty()) return emptyList()
        return refunds.asSequence()
            .filter { it.eventId !in excluded }
            .filter { it.currency.trim().equals(payment.currency.trim(), ignoreCase = true) }
            // v0.14.0：订单根号完全一致时，店名不同、来源不同也放行 —— 招行账单与钱包明细
            // 会把同一笔退款各写一行，只是店名写法（`支付宝-店铺` vs `店铺`）不同。
            .filter {
                RefundRecognition.normalizedMerchant(it) == store ||
                    (orderRoot.isNotEmpty() && ReconciliationRules.refundOrderRoot(it.nativeId) == orderRoot)
            }
            .filter { it.providerId == payment.providerId || orderRoot.isNotEmpty() }
            // 银行账单没有「状态」列，原文一律是「未知」；这里必须与单笔匹配同一口径
            // （refundSecondaryAmount 的待复核例外），否则「同店 + 两笔退款正好加总」
            // 这种最硬的证据会因为一个空状态列被整体否掉 —— 用户 1899.68 = 967.29 + 932.39
            // 就是这么被漏掉的。
            .filter {
                ReconciliationRules.refundSecondaryAmount(
                    ReconciliationRules.rowOf(it),
                    allowReviewException = true,
                ) != null
            }
            .filter {
                val instant = ReconciliationRules.instant(it.occurredAtText) ?: return@filter false
                instant.notEarlierThan(paymentInstant) &&
                    windowed(
                        instant,
                        paymentInstant,
                        exactOrder = orderRoot.isNotEmpty() &&
                            ReconciliationRules.refundOrderRoot(it.nativeId) == orderRoot,
                    )
            }
            .filter { (ReconciliationRules.amount(it.amountDecimal) ?: BigDecimal.ZERO) <= remaining }
            .sortedWith(compareBy({ it.occurredAtText }, { it.eventId }))
            .take(24)
            .toList()
    }

    /**
     * v0.13.5：按订单根号索引原消费时的键。
     *
     * 与 [PaymentKey] 的区别在于「商户」→「订单根号」，是**不受商户名脱敏影响**的硬证据。
     */
    private data class OrderKey(val providerId: String, val currency: String, val orderRoot: String)

    /** 全局建议的理由：只复述真实存在的线索（标准店名/金额/日期/状态/复核提示）。 */
    private fun suggestionReasons(
        payment: LinkCandidateRow,
        refund: LinkCandidateRow,
        paymentAmount: BigDecimal,
        remaining: BigDecimal,
        refundAmount: BigDecimal,
    ): List<String> {
        val reasons = ArrayList<String>()
        val store = RefundRecognition.stripRefundLabel(payment.merchant.ifBlank { payment.product })
        if (store.isNotBlank()) reasons += "标准店名相同：$store"
        reasons += "币种相同：${payment.currency.trim().uppercase()}"
        if (refundAmount.compareTo(paymentAmount) == 0) {
            reasons += "退款金额与原消费相同：${ReconciliationRules.formatAmount(refundAmount)} ${payment.currency.trim()}"
        } else {
            reasons += "部分退款：退款 ${ReconciliationRules.formatAmount(refundAmount)}，" +
                "原消费 ${ReconciliationRules.formatAmount(paymentAmount)} ${payment.currency.trim()}"
        }
        if (remaining.compareTo(paymentAmount) != 0) {
            reasons += "原消费已抵扣 ${ReconciliationRules.formatAmount(paymentAmount.subtract(remaining))}，" +
                "剩余 ${ReconciliationRules.formatAmount(remaining)}"
        }
        reasons += "日期：退款 ${refund.occurredAtText}，原消费 ${payment.occurredAtText}"
        if (refund.direction == "UNKNOWN") {
            reasons += "账单把退款记为不计收支（方向未知），确认后仅按退款入账解释，原始方向/质量不变"
        }
        if (payment.quality == DataQuality.NEEDS_REVIEW.name || refund.quality == DataQuality.NEEDS_REVIEW.name) {
            reasons += "其中一笔记录待复核，本次确认只确认退款关系"
        }
        reasons += "原消费状态原文：${payment.status.ifBlank { "空" }}；退款状态原文：${refund.status.ifBlank { "空" }}"
        return reasons
    }

    private data class PaymentKey(val providerId: String, val currency: String, val store: String)

    private class ScoredSuggestion(
        val payment: LinkCandidateRow,
        val anchor: LinkCandidateRow,
        val reasons: List<String>,
        val score: Int,
        val anchorInstant: EventInstant,
        val paymentInstant: EventInstant,
        val paymentAmount: BigDecimal,
        val refundAmount: BigDecimal,
    )

    /**
     * v0.7 **跨来源自动匹配**：把金额一致、按规则选出最近且唯一、支付语义可核对的钱包↔招行记录写成
     * [LinkKind.SAME_TRANSACTION] 关联。
     *
     * 自动匹配的硬条件（全部满足才写入）：
     * 1. 来源角色固定：primary = 支付宝/微信钱包记录，secondary = 招商银行流水；
     * 2. 同币种、金额 BigDecimal **完全相等**、方向一致（同为支出或同为入账）；
     * 3. 时间在 [ReconciliationRules.SAME_TRANSACTION_WINDOW_DAYS] 天内；
     * 4. 支付语义可核对（见 [SourceSemantics]）：钱包记录显示招商银行来源，或招行流水
     *    显示经该钱包扣款；明确使用其他银行卡/余额/零钱/花呗或另一个钱包品牌时拒绝；
     * 5. 默认规则按时间距离最近且唯一选择；选中的招行流水仍不能同时对应多笔钱包记录。
     *    可切回 [SameTransactionAutoMatchRule.SOURCE_AMOUNT_TIME_UNIQUE]，要求全部候选双向唯一。
     *
     * 商户显示名**不参与**判定：钱包侧是店铺、招行侧可能是「支付宝」等渠道名。
     * 最近距离并列（或一笔招行流水对应多笔钱包记录）时**保留未匹配**，只进入
     * [sameTransactionReview] 的待核对列表；不使用 eventId 打破并列。
     *
     * @param documentId 只匹配「至少一侧来自本次新导入文档」的记录，避免用户手动取消
     *   关联后，下一次导入其他账单又把旧配对自动写回；为 null 时扫描全部记录
     *   （整理页的显式「自动匹配」按钮）。
     * @return 本次实际写入的配对数与未匹配/不唯一计数；幂等，重复执行不会重复写入。
     */
    suspend fun autoMatchSameTransactions(
        documentId: String? = null,
        rule: SameTransactionAutoMatchRule = SameTransactionAutoMatchRules.DEFAULT,
    ): SameTransactionAutoMatchResult = withContext(Dispatchers.IO) {
        database.withTransaction {
            autoMatchSameTransactionsLocked(database.dao(), documentId, rule)
        }
    }

    /** Must be called from the caller's single Room transaction. */
    private suspend fun autoMatchSameTransactionsLocked(
        dao: FinanceDao,
        documentId: String?,
        rule: SameTransactionAutoMatchRule,
        ignoredSameLinkIds: Set<String> = emptySet(),
        failOnConflict: Boolean = false,
    ): SameTransactionAutoMatchResult {
        val links = dao.allEventLinks()
        // v0.14.2（规格 S7.5）：已经确认「重复来源」的记录是同一条物理交易的另一份投影，
        // 不能再参与跨来源配对 —— 否则它会和自己的副本抢同一笔银行流水，
        // 让本来唯一的一对变成「同日同额多笔」而放弃自动关联。
        val duplicates = dao.allDuplicateSourceDecisions().map { it.duplicateEventId }.toSet()
        val rows = dao.compactRows(COMPACT_SCAN_LIMIT)
            .filter { it.eventId !in duplicates }
        currentCoroutineContext().ensureActive()
        val plan = buildSameTransactionPlan(dao, rows, links, documentId, rule, ignoredSameLinkIds)

        var matched = 0
        var skipped = 0
        for ((wallet, bank) in plan.pairs) {
            val link = EventLinkEntity(
                linkId = linkIdOf(LinkKind.SAME_TRANSACTION, wallet.eventId, bank.eventId),
                kind = LinkKind.SAME_TRANSACTION.name,
                primaryEventId = wallet.eventId,
                secondaryEventId = bank.eventId,
                createdAtEpochMs = clock(),
                origin = LinkOrigin.AUTO.name,
            )
            try {
                dao.insertEventLink(link)
                matched++
            } catch (error: SQLiteConstraintException) {
                if (failOnConflict) throw error
                // 并发/重复执行时已有关系：保持原样，不部分覆盖。
                skipped++
            }
        }
        return SameTransactionAutoMatchResult(
            matchedPairs = matched,
            ambiguousWallets = plan.ambiguous.size,
            ambiguousCandidates = plan.ambiguous.sumOf { it.banks.size },
            unmatchedWallets = plan.unmatchedWalletCount,
            skippedConflicts = skipped,
        )
    }

    /**
     * 整理页「跨来源同笔」的只读投影：已匹配对 + 候选唯一但尚未匹配的对 +
     * 候选不唯一的待核对组。
     *
     * 只读，不写库、不改统计。
     *
     * @param limit 最多返回多少组待匹配/候选不唯一的钱包记录（默认 50）。
     */
    suspend fun sameTransactionReview(
        limit: Int = 50,
        rule: SameTransactionAutoMatchRule = SameTransactionAutoMatchRules.DEFAULT,
    ): SameTransactionReview =
        withContext(Dispatchers.IO) {
            if (limit <= 0) return@withContext SameTransactionReview()
            val dao = database.dao()
            val links = dao.allEventLinks()
            val sameLinks = links.filter { it.kind == LinkKind.SAME_TRANSACTION.name }
            val rows = dao.compactRows(COMPACT_SCAN_LIMIT)
            ensureActive()

            val matchedIds = sameLinks
                .flatMap { listOf(it.primaryEventId, it.secondaryEventId) }
                .distinct()
            val matchedProjections = loadProjections(dao, matchedIds).associateBy { it.eventId }
            val matchedGroupSizes = sameLinks.groupingBy { it.secondaryEventId }.eachCount()
            val pairs = sameLinks.mapNotNull { link ->
                val wallet = matchedProjections[link.primaryEventId] ?: return@mapNotNull null
                val bank = matchedProjections[link.secondaryEventId] ?: return@mapNotNull null
                val groupSize = matchedGroupSizes[link.secondaryEventId] ?: 1
                SameTransactionPair(
                    linkId = link.linkId,
                    wallet = wallet,
                    bank = bank,
                    reasons = buildList {
                        if (groupSize >= 2) {
                            add("合并付款（共 $groupSize 笔钱包记录合计 ${bank.amountDecimal} 对应此笔招行流水）")
                        }
                        SourceSemantics.evidence(
                            ReconciliationRules.candidateRowOf(wallet),
                            ReconciliationRules.candidateRowOf(bank),
                        )?.let(::add)
                    },
                )
            }.sortedByDescending { it.wallet.occurredAtText }

            val plan = buildSameTransactionPlan(dao, rows, links, documentId = null, rule = rule)
            val ambiguousPlans = plan.ambiguous.take(limit)
            val pendingPlans = plan.pairs.take(limit)
            val pendingGroupSizes = plan.pairs.groupingBy { it.second.eventId }.eachCount()
            val unmatchedPlans = plan.unmatchedWallets
                .sortedByDescending { it.occurredAtText }
                .take(minOf(limit, MAX_UNMATCHED_WALLETS_SHOWN))
            val ambiguousIds = ambiguousPlans
                .flatMap { ambiguity -> listOf(ambiguity.wallet.eventId) + ambiguity.banks.map { it.eventId } }
            val pendingIds = pendingPlans.flatMap { (wallet, bank) -> listOf(wallet.eventId, bank.eventId) }
            val projections = loadProjections(dao, ambiguousIds + pendingIds + unmatchedPlans.map { it.eventId })
                .associateBy { it.eventId }
            val ambiguous = ambiguousPlans.mapNotNull { ambiguity ->
                val wallet = projections[ambiguity.wallet.eventId] ?: return@mapNotNull null
                SameTransactionAmbiguity(
                    wallet = wallet,
                    candidates = ambiguity.banks.mapNotNull { projections[it.eventId] },
                    competingWalletCount = ambiguity.competingWalletCount,
                    reason = ambiguity.reason,
                )
            }
            val pending = pendingPlans.mapNotNull { (walletRow, bankRow) ->
                val wallet = projections[walletRow.eventId] ?: return@mapNotNull null
                val bank = projections[bankRow.eventId] ?: return@mapNotNull null
                val groupSize = pendingGroupSizes[bankRow.eventId] ?: 1
                SameTransactionPending(
                    wallet = wallet,
                    bank = bank,
                    reasons = buildList {
                        if (groupSize >= 2) {
                            add("合并付款（共 $groupSize 笔钱包记录合计 ${bank.amountDecimal} 对应此笔招行流水）")
                        }
                        SourceSemantics.evidence(walletRow, bankRow)?.let(::add)
                    },
                )
            }
            SameTransactionReview(
                pairs = pairs,
                pending = pending,
                ambiguous = ambiguous,
                unmatchedWallets = unmatchedPlans.mapNotNull { projections[it.eventId] },
                unmatchedWalletCount = plan.unmatchedWalletCount,
            )
        }

    private suspend fun loadProjections(
        dao: FinanceDao,
        eventIds: List<String>,
    ): List<EventWithProvenance> {
        if (eventIds.isEmpty()) return emptyList()
        val result = ArrayList<EventWithProvenance>(eventIds.size)
        eventIds.distinct().chunked(REFUND_LOOKUP_BATCH).forEach { batch ->
            result += dao.eventsWithProvenanceByIds(batch)
        }
        return result
    }

    private class SameTransactionAmbiguityPlan(
        val wallet: LinkCandidateRow,
        val banks: List<LinkCandidateRow>,
        val competingWalletCount: Int,
        val reason: String,
    )

    private class SameTransactionPlan(
        val pairs: List<Pair<LinkCandidateRow, LinkCandidateRow>>,
        val ambiguous: List<SameTransactionAmbiguityPlan>,
        val unmatchedWallets: List<LinkCandidateRow>,
    ) {
        /** 没有任何符合来源/币种/金额/时间/方向/支付语义候选的钱包记录数。 */
        val unmatchedWalletCount: Int get() = unmatchedWallets.size
    }

    /**
     * 计算所有符合条件（但不一定唯一）的钱包↔招行对，并按双向唯一性分类。
     * 纯内存计算 + 一次文档范围查询；调用方负责事务/IO。
     */
    private suspend fun buildSameTransactionPlan(
        dao: FinanceDao,
        rows: List<LinkCandidateRow>,
        links: List<EventLinkRow>,
        documentId: String?,
        rule: SameTransactionAutoMatchRule = SameTransactionAutoMatchRules.DEFAULT,
        ignoredSameLinkIds: Set<String> = emptySet(),
    ): SameTransactionPlan {
        val sameParticipants = links
            .filter { it.kind == LinkKind.SAME_TRANSACTION.name && it.linkId !in ignoredSameLinkIds }
            .flatMap { listOf(it.primaryEventId, it.secondaryEventId) }
            .toSet()
        val refundParticipants = links
            .filter { it.kind == LinkKind.REFUND.name }
            .flatMap { listOf(it.primaryEventId, it.secondaryEventId) }
            .toSet()
        val scopedIds = documentId?.let { dao.eventIdsForDocument(it).toSet() }

        val walletInstants = HashMap<String, EventInstant>()
        val wallets = rows.filter { row ->
            if (!ReconciliationRules.isWalletProvider(row.providerId)) return@filter false
            if (row.eventId in sameParticipants) return@filter false
            if (SelfTransferDecision.fromIdOrNull(row.selfTransferDecision) == SelfTransferDecision.SELF) {
                return@filter false
            }
            if (row.direction != "IN" && row.direction != "OUT") return@filter false
            if (ReconciliationRules.sameTransactionPairAmount(ReconciliationRules.rowOf(row)) == null) {
                return@filter false
            }
            val instant = ReconciliationRules.instant(row.occurredAtText) ?: return@filter false
            walletInstants[row.eventId] = instant
            true
        }

        val bankInstants = HashMap<String, EventInstant>()
        val banks = rows.filter { row ->
            if (!ReconciliationRules.isBankProvider(row.providerId)) return@filter false
            if (row.eventId in sameParticipants) return@filter false
            // 已参与退款关联的银行流水不能再作为资金来源。
            if (row.eventId in refundParticipants) return@filter false
            if (SelfTransferDecision.fromIdOrNull(row.selfTransferDecision) == SelfTransferDecision.SELF) {
                return@filter false
            }
            if (row.direction != "IN" && row.direction != "OUT") return@filter false
            if (ReconciliationRules.sameTransactionPairAmount(ReconciliationRules.rowOf(row)) == null) {
                return@filter false
            }
            val instant = ReconciliationRules.instant(row.occurredAtText) ?: return@filter false
            bankInstants[row.eventId] = instant
            true
        }

        if (wallets.isEmpty() || banks.isEmpty()) {
            // 没有招行流水时，钱包记录全部属于「没有候选」；导入作用域仍只统计本次文档。
            return SameTransactionPlan(
                emptyList(),
                emptyList(),
                wallets.filter { scopedIds == null || it.eventId in scopedIds },
            )
        }

        val banksByKey = banks
            .mapNotNull { bank -> sameTransactionKey(bank)?.let { it to bank } }
            .groupBy({ it.first }, { it.second })

        /** 所有硬条件候选；稳定规则还需要它来做全局一对一分配。 */
        val allWalletCandidates = LinkedHashMap<String, List<LinkCandidateRow>>(wallets.size)
        val walletCandidates = LinkedHashMap<String, List<LinkCandidateRow>>(wallets.size)
        val bankCandidateCounts = HashMap<String, Int>()
        for (wallet in wallets) {
            val key = sameTransactionKey(wallet) ?: continue
            val walletInstant = walletInstants.getValue(wallet.eventId)
            val candidates = banksByKey[key].orEmpty()
                .asSequence()
                .filter { bank ->
                    scopedIds == null || wallet.eventId in scopedIds || bank.eventId in scopedIds
                }
                .filter { bank -> bank.direction == wallet.direction }
                .filter { bank ->
                    bankInstants.getValue(bank.eventId)
                        .withinDays(walletInstant, ReconciliationRules.SAME_TRANSACTION_WINDOW_DAYS)
                }
                .filter { bank -> SourceSemantics.sameTransaction(wallet, bank) == SourceSemantics.SourcePaymentMatch.MATCH }
                .sortedBy { bank ->
                    abs(bankInstants.getValue(bank.eventId).epochMillis - walletInstant.epochMillis)
                }
                .toList()
            allWalletCandidates[wallet.eventId] = candidates
            val selected = when (rule) {
                SameTransactionAutoMatchRule.SOURCE_AMOUNT_TIME_UNIQUE -> candidates
                SameTransactionAutoMatchRule.SOURCE_AMOUNT_NEAREST -> {
                    val nearestDistance = candidates.minOfOrNull { bank ->
                        abs(bankInstants.getValue(bank.eventId).epochMillis - walletInstant.epochMillis)
                    }
                    if (nearestDistance == null) emptyList()
                    else candidates.filter { bank ->
                        abs(bankInstants.getValue(bank.eventId).epochMillis - walletInstant.epochMillis) == nearestDistance
                    }
                }
                // Stable matching is assigned globally below so that multiple wallets
                // cannot all claim the same date-only bank row.
                SameTransactionAutoMatchRule.SOURCE_AMOUNT_NEAREST_STABLE -> emptyList()
            }
            if (rule != SameTransactionAutoMatchRule.SOURCE_AMOUNT_NEAREST_STABLE) {
                walletCandidates[wallet.eventId] = selected
                selected.forEach { bank -> bankCandidateCounts.merge(bank.eventId, 1, Int::plus) }
            }
        }

        if (rule == SameTransactionAutoMatchRule.SOURCE_AMOUNT_NEAREST_STABLE) {
            /**
             * 同日同额时，仅按每个钱包各自取第一笔会让多个钱包抢到同一笔招行流水，
             * 结果全部因银行侧冲突而无法匹配。这里做确定性的最大基数一对一分配：
             * 先处理候选更少的钱包，候选按时间距离、文档 ID、原始行号和事件 ID 排序，
             * 必要时通过增广路径把已分配的钱包换到它的下一笔候选。
             */
            val walletById = wallets.associateBy { it.eventId }
            val orderedWallets = wallets.sortedWith(
                compareBy<LinkCandidateRow>(
                    { allWalletCandidates[it.eventId].orEmpty().size },
                    { it.documentId.orEmpty() },
                    { it.sourceRowNumber ?: Int.MAX_VALUE },
                    { it.eventId },
                ),
            )
            val bankOwner = HashMap<String, String>()
            val walletBank = HashMap<String, String>()

            fun orderedCandidates(wallet: LinkCandidateRow): List<LinkCandidateRow> {
                val walletInstant = walletInstants.getValue(wallet.eventId)
                return allWalletCandidates[wallet.eventId].orEmpty().sortedWith(
                    compareBy<LinkCandidateRow>(
                        { abs(bankInstants.getValue(it.eventId).epochMillis - walletInstant.epochMillis) },
                        { it.documentId.orEmpty() },
                        { it.sourceRowNumber ?: Int.MAX_VALUE },
                        { it.eventId },
                    ),
                )
            }

            fun assign(walletId: String, seenBanks: MutableSet<String>): Boolean {
                val wallet = walletById[walletId] ?: return false
                for (bank in orderedCandidates(wallet)) {
                    if (!seenBanks.add(bank.eventId)) continue
                    val previousWallet = bankOwner[bank.eventId]
                    if (previousWallet == null || assign(previousWallet, seenBanks)) {
                        bankOwner[bank.eventId] = walletId
                        walletBank[walletId] = bank.eventId
                        return true
                    }
                }
                return false
            }

            orderedWallets.forEach { wallet -> assign(wallet.eventId, HashSet()) }
            wallets.forEach { wallet ->
                walletBank[wallet.eventId]?.let { bankId ->
                    val bank = allWalletCandidates[wallet.eventId].orEmpty().first { it.eventId == bankId }
                    walletCandidates[wallet.eventId] = listOf(bank)
                    bankCandidateCounts.merge(bank.eventId, 1, Int::plus)
                } ?: run { walletCandidates[wallet.eventId] = emptyList() }
            }
        }

        val pairs = ArrayList<Pair<LinkCandidateRow, LinkCandidateRow>>()
        val ambiguous = ArrayList<SameTransactionAmbiguityPlan>()
        val unmatched = ArrayList<LinkCandidateRow>()
        for (wallet in wallets) {
            val candidates = walletCandidates[wallet.eventId].orEmpty()
            val allCandidates = allWalletCandidates[wallet.eventId].orEmpty()
            when {
                candidates.isEmpty() && allCandidates.isEmpty() -> {
                    // 导入作用域只统计本次新导入的钱包记录，避免把整库「没有招行候选」
                    // 的历史记录都报进本次导入结果。
                    if (scopedIds == null || wallet.eventId in scopedIds) unmatched += wallet
                }
                candidates.isEmpty() -> {
                    val competing = allCandidates.maxOfOrNull { bank ->
                        allWalletCandidates.values.count { other -> other.any { it.eventId == bank.eventId } }
                    } ?: 1
                    ambiguous += SameTransactionAmbiguityPlan(
                        wallet = wallet,
                        banks = allCandidates,
                        competingWalletCount = competing,
                        reason = "候选招行流水已被其他钱包记录按导入顺序占用，无法唯一分配；可手动核对",
                    )
                }
                candidates.size > 1 -> {
                    val dateOnlyTie = candidates.all { bank -> !bankInstants.getValue(bank.eventId).hasTimeOfDay } &&
                        candidates.map { bank -> bankInstants.getValue(bank.eventId).date }.distinct().size == 1
                    ambiguous += SameTransactionAmbiguityPlan(
                        wallet = wallet,
                        banks = candidates,
                        competingWalletCount = 1,
                        reason = if (dateOnlyTie) {
                            "无法唯一确定：招商银行流水只有记账日期，${candidates.size} 笔候选同日同额，无法从时间判断哪一笔；可在对账规则中选择并列按导入顺序"
                        } else {
                            "有 ${candidates.size} 笔招商银行流水同时满足来源、币种、金额、时间和支付语义，无法唯一确定"
                        },
                    )
                }
                else -> {
                    val bank = candidates.single()
                    val competing = bankCandidateCounts[bank.eventId] ?: 1
                    if (competing <= 1) {
                        pairs += wallet to bank
                    } else {
                        ambiguous += SameTransactionAmbiguityPlan(
                            wallet = wallet,
                            banks = candidates,
                            competingWalletCount = competing,
                            reason = "这笔招商银行流水同时匹配 $competing 笔钱包记录，无法唯一确定",
                        )
                    }
                }
            }
        }
        // Phase 2：合并付款（N 对 1）—— 只在 1 对 1 匹配完毕后，对完全没有 1 对 1 候选的
        // 剩余钱包记录与剩余招行流水进行匹配（同平台、同币种、同方向、同卡、时间紧密相邻、
        // 金额精确加和等于单笔招行扣款，且组合唯一）。
        val phase1MatchedWalletIds = pairs.map { it.first.eventId }.toSet()
        val phase1MatchedBankIds = pairs.map { it.second.eventId }.toSet()
        val phase1AmbiguousWalletIds = ambiguous.map { it.wallet.eventId }.toSet()
        val phase1AmbiguousBankIds = ambiguous.flatMap { it.banks.map { b -> b.eventId } }.toSet()
        val remWallets = wallets.filter {
            it.eventId !in phase1MatchedWalletIds && it.eventId !in phase1AmbiguousWalletIds
        }
        val remBanks = banks.filter {
            it.eventId !in phase1MatchedBankIds && it.eventId !in phase1AmbiguousBankIds
        }
        val mergedGroups = MergedPaymentMatcher.findMatches(
            wallets = remWallets,
            banks = remBanks,
            walletInstants = walletInstants,
            bankInstants = bankInstants,
            scopedIds = scopedIds,
        )
        if (mergedGroups.isNotEmpty()) {
            val mergedWalletIds = HashSet<String>()
            for ((groupWallets, bank) in mergedGroups) {
                for (wallet in groupWallets) {
                    pairs += wallet to bank
                    mergedWalletIds += wallet.eventId
                }
            }
            unmatched.removeAll { it.eventId in mergedWalletIds }
        }
        val scopedAmbiguous = if (scopedIds == null) {
            ambiguous
        } else {
            // 本次导入涉及的候选不唯一组：钱包或任一候选来自本次文档。
            ambiguous.filter { ambiguity ->
                ambiguity.wallet.eventId in scopedIds ||
                    ambiguity.banks.any { it.eventId in scopedIds }
            }
        }
        return SameTransactionPlan(pairs, scopedAmbiguous, unmatched)
    }

    private fun sameTransactionKey(row: LinkCandidateRow): String? {
        val amount = ReconciliationRules.amount(row.amountDecimal) ?: return null
        val currency = row.currency.trim().uppercase(Locale.ROOT)
        if (currency.isEmpty()) return null
        return "$currency|${amount.stripTrailingZeros().toPlainString()}"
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
            insertLinkLocked(database.dao(), kind, primaryEventId, secondaryEventId)
        }
    }

    /**
     * v0.13.16：1 对多确认 —— 一次把几笔退款都关联到同一笔付款。
     *
     * 放在**同一个事务**里：只写进一半会让净支出短暂变成错的（例如 100 = 30 + 70，
     * 只写了 30 就中断，界面上会显示「已退 30、剩 70」这种不存在的中间态）。
     */
    suspend fun confirmRefundGroup(
        paymentEventId: String,
        refundEventIds: List<String>,
    ): Int = withContext(Dispatchers.IO) {
        if (paymentEventId.isBlank()) throw ReconciliationException("请选择要抵扣的原消费")
        val ids = refundEventIds.filter { it.isNotBlank() && it != paymentEventId }.distinct()
        if (ids.isEmpty()) throw ReconciliationException("请选择要抵扣的退款")
        val dao = database.dao()
        database.withTransaction {
            for (refundEventId in ids) {
                insertLinkLocked(dao, LinkKind.REFUND, paymentEventId, refundEventId)
            }
        }
        ids.size
    }

    /**
     * 合并付款确认（N 对 1）：在同一个事务里把多笔钱包记录关联到同一笔招行扣款，
     * 校验币种/方向/时间/支付语义与精确加和守恒，避免只写入半组。
     */
    suspend fun confirmSameTransactionGroup(
        walletEventIds: List<String>,
        bankEventId: String,
    ): Int = withContext(Dispatchers.IO) {
        val ids = walletEventIds.filter { it.isNotBlank() && it != bankEventId }.distinct()
        if (ids.size < 2 || bankEventId.isBlank()) {
            throw ReconciliationException("合并付款需要至少两笔钱包记录与一笔招行流水")
        }
        database.withTransaction {
            val dao = database.dao()
            val bank = dao.eventById(bankEventId)
                ?: throw ReconciliationException("找不到招行流水，可能已被删除；请刷新后重试")
            val bankDecision = dao.eventTransfer(bankEventId)?.decision
            requireNotSelfMarked(bankDecision, "招行流水")
            val bankRow = ReconciliationRules.rowOf(bank, bankDecision)
            if (!ReconciliationRules.isBankProvider(bankRow.providerId)) {
                throw ReconciliationException("目标记录不是招商银行流水，不能建立合并付款关联")
            }
            val bankAmount = ReconciliationRules.sameTransactionPairAmount(bankRow)
                ?: throw ReconciliationException("招行流水状态不可信，不能关联")
            val bankInstant = ReconciliationRules.instant(bankRow.occurredAtText)
                ?: throw ReconciliationException("招行流水日期无法确认，不能关联")
            if (dao.eventLinkCountOfKind(bankEventId, LinkKind.SAME_TRANSACTION.name) > 0) {
                throw ReconciliationException("这笔招行流水已参与其他「同一笔交易」配对")
            }
            if (dao.eventLinkCountOfKind(bankEventId, LinkKind.REFUND.name) > 0) {
                throw ReconciliationException("这笔招行流水已参与退款关联，不能再作为资金来源配对")
            }

            var sum = BigDecimal.ZERO
            var expectedProvider: String? = null
            for (walletId in ids) {
                val wallet = dao.eventById(walletId)
                    ?: throw ReconciliationException("找不到钱包记录，可能已被删除；请刷新后重试")
                val walletDecision = dao.eventTransfer(walletId)?.decision
                requireNotSelfMarked(walletDecision, "钱包记录")
                val walletRow = ReconciliationRules.rowOf(wallet, walletDecision)
                if (!ReconciliationRules.isWalletProvider(walletRow.providerId)) {
                    throw ReconciliationException("合并付款的主记录必须来自支付宝或微信")
                }
                if (expectedProvider == null) expectedProvider = walletRow.providerId
                else if (walletRow.providerId != expectedProvider) {
                    throw ReconciliationException("合并付款的钱包记录必须来自同一个平台")
                }
                if (walletRow.direction != bankRow.direction) {
                    throw ReconciliationException("方向不一致，不能建立合并付款关联")
                }
                if (!walletRow.currency.trim().equals(bankRow.currency.trim(), ignoreCase = true)) {
                    throw ReconciliationException("币种不一致，不做汇率换算，不能建立合并付款关联")
                }
                val walletAmount = ReconciliationRules.sameTransactionPairAmount(walletRow)
                    ?: throw ReconciliationException("钱包记录状态不可信，不能关联")
                val walletInstant = ReconciliationRules.instant(walletRow.occurredAtText)
                    ?: throw ReconciliationException("钱包记录日期无法确认，不能关联")
                if (!walletInstant.withinDays(bankInstant, ReconciliationRules.SAME_TRANSACTION_WINDOW_DAYS)) {
                    throw ReconciliationException("钱包记录与招行流水相隔过远，不能视为同一次合并付款")
                }
                if (
                    SourceSemantics.sameTransaction(
                        ReconciliationRules.candidateRowOf(walletRow),
                        ReconciliationRules.candidateRowOf(bankRow),
                    ) == SourceSemantics.SourcePaymentMatch.CONFLICT
                ) {
                    throw ReconciliationException("支付账户或钱包渠道明确冲突，不能关联")
                }
                if (dao.eventLinkCountOfKind(walletId, LinkKind.SAME_TRANSACTION.name) > 0) {
                    throw ReconciliationException("其中一笔钱包记录已参与其他「同一笔交易」配对")
                }
                sum = sum.add(walletAmount)
            }
            if (sum.compareTo(bankAmount) != 0) {
                throw ReconciliationException(
                    "合并金额不等（钱包合计 ${ReconciliationRules.formatAmount(sum)} / 招行 ${ReconciliationRules.formatAmount(bankAmount)}），必须精确相等",
                )
            }
            val now = clock()
            for (walletId in ids) {
                val link = EventLinkEntity(
                    linkId = linkIdOf(LinkKind.SAME_TRANSACTION, walletId, bankEventId),
                    kind = LinkKind.SAME_TRANSACTION.name,
                    primaryEventId = walletId,
                    secondaryEventId = bankEventId,
                    createdAtEpochMs = now,
                    origin = LinkOrigin.MANUAL.name,
                )
                try {
                    dao.insertEventLink(link)
                } catch (_: SQLiteConstraintException) {
                    throw ReconciliationException("该合并关联与已有关系冲突，请刷新后重试")
                }
            }
        }
        ids.size
    }

    /**
     * 在调用方已开启的事务里校验并写入一条关联。手动确认与批量自动匹配共用，
     * 保证自动写入也走完全相同的金额/方向/时间/占用/额度校验。
     */
    private suspend fun insertLinkLocked(
        dao: FinanceDao,
        kind: LinkKind,
        primaryEventId: String,
        secondaryEventId: String,
        origin: LinkOrigin = LinkOrigin.MANUAL,
    ): String {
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
            isFullRefund = kind == LinkKind.REFUND && refundFullyCovers(dao, primaryEventId, primaryRow, secondaryRow),
            origin = origin.name,
        )
        try {
            dao.insertEventLink(link)
        } catch (_: SQLiteConstraintException) {
            throw ReconciliationException("该关联与已有关系冲突，请刷新后重试")
        }
        return linkId
    }

    /**
     * 取消关联：只删除 `event_links` 行，恢复列表与统计；原始事件一条都不删。
     * 若取消的是合并付款（多笔钱包 ↔ 单笔银行）中的任意一条 `SAME_TRANSACTION`，
     * 会整组同步解绑，避免银行流水残缺半组隐藏。不存在的 `linkId` 视为已取消（幂等）。
     */
    suspend fun unlink(linkId: String) {
        if (linkId.isBlank()) return
        withContext(Dispatchers.IO) {
            database.withTransaction {
                val dao = database.dao()
                val existing = dao.eventLink(linkId) ?: return@withTransaction
                if (existing.kind == LinkKind.SAME_TRANSACTION.name) {
                    dao.deleteEventLinksByKindAndSecondary(
                        LinkKind.SAME_TRANSACTION.name,
                        existing.secondaryEventId,
                    )
                } else {
                    dao.deleteEventLink(linkId)
                }
            }
        }
    }

    /**
     * v0.13.15：一笔原付款的退款拆解（原额 / 逐笔退款 / 剩余可退）。
     *
     * 只读。[parts] 按退款发生时间升序，界面直接照顺序展示，不再二次排序。
     */
    suspend fun refundBreakdown(paymentEventId: String): RefundBreakdown? =
        withContext(Dispatchers.IO) {
            val dao = database.dao()
            val payment = dao.eventById(paymentEventId) ?: return@withContext null
            RefundBreakdown(
                paymentEventId = paymentEventId,
                grossDecimal = payment.amountDecimal,
                currency = payment.currency,
                parts = dao.refundParts(paymentEventId),
            )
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
        if (secondary.direction != "IN" && secondary.direction != "UNKNOWN") {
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
        // v0.6：待复核原单 / 方向未知的退款只有在「明确退款线索 + 标准店名相同 + 同平台」
        // 时才允许例外；失败/处理中/关闭等状态依然拒绝，且不改动原方向与质量。
        val refundClue = RefundRecognition.isRefund(secondary)
        val primaryStore = RefundRecognition.normalizedMerchant(primary)
        val secondaryStore = RefundRecognition.normalizedMerchant(secondary)
        val sameStore = primaryStore.isNotEmpty() && primaryStore == secondaryStore
        val sameProvider = primary.providerId == secondary.providerId
        val reviewException = refundClue && sameStore && sameProvider

        val parentAmount = ReconciliationRules.refundParentAmount(
            primary,
            allowNeedsReview = reviewException,
        ) ?: ReconciliationRules.refundParentAmountForExactRefundOrder(primary, secondary)
        ?: ReconciliationRules.closedOrderStoreParentAmount(primary, secondary)
        ?: throw ReconciliationException(
            "原消费的状态「${primary.status.ifBlank { "空" }}」不可信" +
                "（失败/取消/关闭/待处理/待复核等），不能作为退款关联的原消费",
        )
        val refundAmount = ReconciliationRules.refundSecondaryAmount(
            secondary,
            allowReviewException = reviewException,
        ) ?: throw ReconciliationException(
            "退款记录必须成功入账且金额大于 0（当前状态「${secondary.status.ifBlank { "空" }}」），不能关联",
        )
        if (secondary.direction == "UNKNOWN" || secondary.quality == DataQuality.NEEDS_REVIEW.name) {
            if (!refundClue) {
                throw ReconciliationException(
                    "这笔退款没有明确的退款线索（「退款-」前缀 / 退款类型 / 已完成退款状态），" +
                        "方向或状态待复核时不能关联",
                )
            }
            if (!sameStore) {
                throw ReconciliationException(
                    "退款记录待复核时，标准店名必须与原消费一致（" +
                        "「${RefundRecognition.stripRefundLabel(primary.merchant).ifBlank { "空" }}」/「" +
                        "${RefundRecognition.stripRefundLabel(secondary.merchant).ifBlank { "空" }}」），不能关联",
                )
            }
            if (!sameProvider) {
                throw ReconciliationException("退款记录待复核时，必须与原消费来自同一平台，不能关联")
            }
        }
        if (primary.quality == DataQuality.NEEDS_REVIEW.name && !reviewException) {
            throw ReconciliationException(
                "原记录待复核，只有明确的退款线索（退款前缀 + 相同店名 + 同平台）才能确认退款关系",
            )
        }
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
        val primaryAmount = ReconciliationRules.sameTransactionPairAmount(primary)
            ?: throw ReconciliationException(
                "钱包记录的状态「${primary.status.ifBlank { "空" }}」不可信，不能作为规范记录",
            )
        val secondaryAmount = ReconciliationRules.sameTransactionPairAmount(secondary)
            ?: throw ReconciliationException(
                "银行流水的状态「${secondary.status.ifBlank { "空" }}」不可信，不能关联",
            )
        if (primaryAmount.compareTo(secondaryAmount) != 0) {
            throw ReconciliationException(
                "金额不同（${ReconciliationRules.formatAmount(primaryAmount)} / " +
                    "${ReconciliationRules.formatAmount(secondaryAmount)}），同一笔交易必须金额完全一致",
            )
        }
        when (
            SourceSemantics.sameTransaction(
                ReconciliationRules.candidateRowOf(primary),
                ReconciliationRules.candidateRowOf(secondary),
            )
        ) {
            SourceSemantics.SourcePaymentMatch.CONFLICT ->
                throw ReconciliationException("支付账户或钱包渠道明确冲突，不能关联")
            SourceSemantics.SourcePaymentMatch.MATCH,
            SourceSemantics.SourcePaymentMatch.UNKNOWN -> Unit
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

    private class Evidence(val reasons: List<String>, val score: Int, val matchedRules: Int = 0)

    private class ScoredCandidate(
        val row: LinkCandidateRow,
        val reasons: List<String>,
        val score: Int,
        val anchorInstant: EventInstant,
        val candidateInstant: EventInstant,
        val matchedRules: Int = 0,
    )

    /**
     * 只复述真实存在的线索：金额、时间、订单号、商户/商品原文、支付方式原文、状态原文。
     * 不给概率、不说「很可能」，也不会因为金额/时间相近就说「同一笔」。
     * 同一天、同金额的多笔记录同样都会出现在候选里（绝不自动挑一条确认）。
     */
    /**
     * v0.13.10：把「自动匹配会看的条件」逐条列出来，命中的收进列表。
     *
     * 目的不是算分，而是让**手动核对列表能按命中条数排序**：满足 7 条的候选一定比
     * 只撞上金额的候选更值得先看。宁可多列一条明确条件，也不要给一个不透明的分数。
     */
    private fun matchedRuleLabels(
        anchor: LinkCandidateRow,
        candidate: LinkCandidateRow,
        kind: LinkKind,
        anchorInstant: EventInstant,
        candidateInstant: EventInstant,
    ): List<String> = when (kind) {
        LinkKind.REFUND -> {
            val refundIsCandidate = RefundRecognition.isRefund(candidate)
            val refundSide = if (refundIsCandidate) candidate else anchor
            val paymentSide = if (refundIsCandidate) anchor else candidate
            val paymentInstant = if (refundIsCandidate) anchorInstant else candidateInstant
            val refundInstant = if (refundIsCandidate) candidateInstant else anchorInstant
            buildList {
                if (paymentSide.providerId == refundSide.providerId) add("同平台")
                if (paymentSide.currency.trim().equals(refundSide.currency.trim(), ignoreCase = true)) {
                    add("同币种")
                }
                val paymentStore = RefundRecognition.normalizedMerchant(paymentSide)
                if (paymentStore.isNotEmpty() && paymentStore == RefundRecognition.normalizedMerchant(refundSide)) {
                    add("同商户")
                }
                val paymentAmount = ReconciliationRules.amount(paymentSide.amountDecimal)
                val refundAmount = ReconciliationRules.amount(refundSide.amountDecimal)
                if (paymentAmount != null && refundAmount != null && paymentAmount.compareTo(refundAmount) == 0) {
                    add("金额相等")
                }
                if (refundInstant.notEarlierThan(paymentInstant)) add("退款不早于付款")
                if (refundInstant.withinDays(paymentInstant, ReconciliationRules.REFUND_WINDOW_DAYS)) {
                    add("在 ${ReconciliationRules.REFUND_WINDOW_DAYS} 天内")
                }
                if (RefundRecognition.isCompletedRefundStatus(refundSide.status)) add("退款已完成")
                val paymentRoot = ReconciliationRules.refundOrderRoot(paymentSide.nativeId)
                if (paymentRoot.isNotEmpty() &&
                    paymentRoot == ReconciliationRules.refundOrderRoot(refundSide.nativeId)
                ) {
                    add("同订单号")
                }
            }
        }

        LinkKind.SAME_TRANSACTION -> {
            val walletIsAnchor = ReconciliationRules.isWalletProvider(anchor.providerId)
            val walletRow = if (walletIsAnchor) anchor else candidate
            val bankRow = if (walletIsAnchor) candidate else anchor
            val walletInstant = if (walletIsAnchor) anchorInstant else candidateInstant
            val bankInstant = if (walletIsAnchor) candidateInstant else anchorInstant
            buildList {
                if (walletRow.providerId != bankRow.providerId) add("不同平台（钱包 ↔ 银行）")
                if (walletRow.currency.trim().equals(bankRow.currency.trim(), ignoreCase = true)) add("同币种")
                val walletAmount = ReconciliationRules.amount(walletRow.amountDecimal)
                val bankAmount = ReconciliationRules.amount(bankRow.amountDecimal)
                if (walletAmount != null && bankAmount != null && walletAmount.compareTo(bankAmount) == 0) {
                    add("金额相等")
                }
                if (bankInstant.withinDays(walletInstant, ReconciliationRules.SAME_TRANSACTION_WINDOW_DAYS)) {
                    add("在 ${ReconciliationRules.SAME_TRANSACTION_WINDOW_DAYS} 天内")
                }
                if (SourceSemantics.sameTransaction(walletRow, bankRow) ==
                    SourceSemantics.SourcePaymentMatch.MATCH
                ) {
                    add("支付来源一致")
                }
                val walletRoot = walletRow.nativeId?.trim().orEmpty()
                if (walletRoot.isNotEmpty() && walletRoot == bankRow.nativeId?.trim()) add("同订单号")
            }
        }
    }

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
        // v0.6：店名比较用**标准店名**（去掉「退款-」前缀、空白与常见连字符），
        // 否则「退款-示例便利店」与之前的付款「示例便利店」永远配不上。
        val anchorStore = RefundRecognition.normalizedMerchant(anchor)
        val candidateStore = RefundRecognition.normalizedMerchant(candidate)
        if (anchorStore.isNotEmpty() && anchorStore == candidateStore) {
            reasons += "店名相同：${RefundRecognition.stripRefundLabel(candidate.merchant.ifBlank { candidate.product })}"
            score += 30
        } else {
            val anchorMerchant = anchor.merchant.trim()
            if (anchorMerchant.isNotEmpty() && anchorMerchant == candidate.merchant.trim()) {
                reasons += "商户相同：$anchorMerchant"
                score += 30
            }
        }
        val anchorProduct = anchor.product.trim()
        if (anchorProduct.isNotEmpty() && anchorProduct == candidate.product.trim()) {
            reasons += "商品相同：$anchorProduct"
            score += 10
        }
        if (kind == LinkKind.REFUND) {
            val refundSide = if (RefundRecognition.isRefund(candidate)) candidate else anchor
            if (RefundRecognition.isRefund(refundSide)) {
                val label = RefundRecognition.stripRefundLabel(
                    refundSide.merchant.ifBlank { refundSide.product.ifBlank { refundSide.note } },
                )
                if (label.isNotEmpty() && label != refundSide.merchant.trim()) {
                    reasons += "退款记录原文「${refundSide.merchant.ifBlank { refundSide.product }}」，标准店名「$label」"
                }
            }
            if (refundSide.direction == "UNKNOWN") {
                reasons += "账单把退款记为不计收支（方向未知），确认后仅按退款入账解释，原始方向/质量不变"
            }
            if (refundSide.quality == DataQuality.NEEDS_REVIEW.name || anchor.quality == DataQuality.NEEDS_REVIEW.name) {
                reasons += "其中一笔记录待复核，本次确认只确认退款关系"
            }
        }

        if (kind == LinkKind.SAME_TRANSACTION) {
            // v0.7：手动核对也复述支付语义，避免把「余额/其他银行卡」或另一个钱包的
            // 扣款当成招行资金来源。这里只影响候选理由与排序，不阻止用户自行确认。
            val walletRow = if (ReconciliationRules.isWalletProvider(anchor.providerId)) anchor else candidate
            val bankRow = if (ReconciliationRules.isBankProvider(anchor.providerId)) anchor else candidate
            when (SourceSemantics.sameTransaction(walletRow, bankRow)) {
                SourceSemantics.SourcePaymentMatch.MATCH -> {
                    SourceSemantics.evidence(walletRow, bankRow)?.let { reasons += it }
                    score += 20
                }
                SourceSemantics.SourcePaymentMatch.UNKNOWN -> {
                    reasons += "账单未写明这次扣款的支付来源，需人工核对；不能仅凭金额/时间自动判定为同一笔"
                }
                SourceSemantics.SourcePaymentMatch.CONFLICT -> {
                    reasons += "支付来源不一致（钱包侧写了其他银行卡/余额/零钱，或招行流水写了另一个钱包），请核对是否另一笔消费"
                }
            }
        }
        val statusText = if (kind == LinkKind.REFUND) candidate.status.trim() else candidate.status.trim()
        if (statusText.isNotEmpty()) reasons += "对方状态原文：$statusText"
        if (statusText == StatementFlowEligibility.CMB_ABSENT_STATUS) {
            reasons += "招商银行流水没有状态列，按已发生的银行流水处理"
        }
        // v0.13.10：把「命中几条自动匹配规则」放在最前面，手动核对列表据此降序排列。
        val rules = matchedRuleLabels(anchor, candidate, kind, anchorInstant, candidateInstant)
        if (rules.isNotEmpty()) {
            reasons.add(0, "符合 ${rules.size} 条自动匹配规则：${rules.joinToString("、")}")
        }
        return Evidence(reasons, score, rules.size)
    }

    // ------------------------------------------------------------- 工具

    private fun refundedAmount(rows: List<RefundLinkRow>, currency: String): BigDecimal {
        val code = currency.trim()
        return rows.filter { it.currency.trim().equals(code, ignoreCase = true) }
            .fold(BigDecimal.ZERO) { acc, row ->
                acc + (ReconciliationRules.amount(row.amountDecimal) ?: BigDecimal.ZERO)
            }
    }

    /**
     * 判断这笔新增的退款关联是否让原消费**累计退款覆盖（达到）原付款金额**，即「全额退款」。
     *
     * 只用于「排除已匹配退款对」筛选：全额退款的整对（原消费 + 退款）从列表/统计中隐藏，
     * 部分退款对保留。用 BigDecimal 精确求和（SQL 里绝不做 REAL 求和），与原消费的可信金额比较；
     * 任何一侧金额不可读时保守判定为 `false`（不隐藏）。
     */
    private suspend fun refundFullyCovers(
        dao: FinanceDao,
        primaryEventId: String,
        primaryRow: TransactionSummaryRow,
        secondaryRow: TransactionSummaryRow,
    ): Boolean {
        val existingTotal = refundedAmount(dao.refundLinksOfEvent(primaryEventId), primaryRow.currency)
        val newAmount = ReconciliationRules.refundSecondaryAmount(secondaryRow) ?: return false
        val gross = ReconciliationRules.refundParentAmount(primaryRow, allowNeedsReview = true)
            ?: ReconciliationRules.refundParentAmountForExactRefundOrder(primaryRow, secondaryRow)
            ?: return false
        return existingTotal + newAmount >= gross
    }

    private fun directionLabel(direction: String): String = when (direction) {
        "IN" -> "入账"
        "OUT" -> "支出"
        else -> "未知"
    }

    companion object {
        /** 候选扫描上限：先按币种/方向/平台/搜索在 SQL 里过滤，再在内存里判定金额与时间。 */
        const val CANDIDATE_SCAN_LIMIT = 5_000

        /** v0.6 全局退款建议的紧凑投影扫描上限（一次查询，不做 N×5000 富投影）。 */
        const val COMPACT_SCAN_LIMIT = 5_000

        /**
         * v0.6 全局退款建议最多分析多少个退款锚点。
         *
         * v0.13.13 修正：原来写死 50，只按时间倒序看**最近 50 笔**退款。
         * 真实账本有 160 笔退款时，2026-01-21 那笔 996 早就落在窗口外，
         * 于是「全部自动匹配退款」对老退款根本不起作用 —— 这正是用户反复
         * 「点了还是没匹配上」的原因。锚点数量现在跟随紧凑扫描上限（覆盖全库），
         * 每个锚点仍靠订单号/店名索引做 O(1) 查找，不会变慢。
         */
        const val MAX_REFUND_ANCHORS = COMPACT_SCAN_LIMIT

        /** v0.6 每个退款锚点最多展示几个付款候选（同店同额可能有多笔，只展示不确认）。 */
        const val SUGGESTIONS_PER_ANCHOR = 3

        /** 富投影批量查询上限（避开 SQLite 999 绑定参数上限）。 */
        const val REFUND_LOOKUP_BATCH = 400

        /** v0.14.0：关联批量删除的批次大小，避开 SQLite 绑定变量上限。 */
        const val LINK_DELETE_BATCH = 400

        /** v0.14.1：历史重算预演时，每类关联变更最多带几个样本事件 ID 给界面展示。 */
        const val SAMPLE_LINKS = 10

        /** 整理页「未匹配 · 无招行候选」一列最多展示多少笔钱包记录（数量仍按全量报告）。 */
        const val MAX_UNMATCHED_WALLETS_SHOWN = 20

        /** 关联 ID 由方向与两侧事件确定：同一对记录重复确认会被识别为已存在。 */
        fun linkIdOf(kind: LinkKind, primaryEventId: String, secondaryEventId: String): String =
            "LNK|${kind.name}|$primaryEventId|$secondaryEventId"
    }

}

/**
 * 合并付款（N 对 1）跨来源匹配器（纯内存计算，无数据库/Android 依赖）。
 *
 * 典型场景：在支付宝/微信一次合并结账（如闲鱼商品 + 验货宝服务费、淘宝多店合单），
 * 钱包账单会拆成 2–6 条同一分钟内、同一张招行卡支付的子订单，而招行借记卡/信用卡流水
 * 只有 1 条合计金额的扣款记录。
 *
 * 硬性条件（全部满足且唯一才自动关联，绝不猜测）：
 * 1. 只处理 Phase 1（1 对 1）完全未匹配、且无 1 对 1 候选的剩余记录；
 * 2. 钱包侧必须同平台（全为支付宝或全为微信）、同币种、同方向，且全部有具体时分秒，
 *    最早与最晚子单相隔 ≤ [WALLET_SPAN_MS]（2 分钟）；
 * 3. 每笔子单都通过 [SourceSemantics.sameTransaction] 语义核对（MATCH），且子单之间
 *    不混用不同卡尾号、不混用储蓄卡与信用卡；
 * 4. 招行流水含时刻时须与子单簇相隔 ≤ [BANK_TIME_TOLERANCE_MS]（30 分钟）；
 *    招行流水仅含日期时须在 [BANK_DATE_ONLY_WINDOW_DAYS]（2 天）内；
 * 5. 子单金额 BigDecimal 精确加和 == 招行金额，且在该招行流水的最小时间距离上唯一，
 *    也不与其他招行流水争抢同一笔钱包子单。
 */
internal object MergedPaymentMatcher {
    const val MAX_PARTS = 6
    const val MAX_WINDOW_WALLETS = 12
    const val WALLET_SPAN_MS = 120_000L
    const val BANK_TIME_TOLERANCE_MS = 30L * 60L * 1000L
    const val BANK_DATE_ONLY_WINDOW_DAYS = 2L

    private data class CandidateSubset(
        val wallets: List<LinkCandidateRow>,
        val distanceScore: Long,
    )

    fun findMatches(
        wallets: List<LinkCandidateRow>,
        banks: List<LinkCandidateRow>,
        walletInstants: Map<String, EventInstant>,
        bankInstants: Map<String, EventInstant>,
        scopedIds: Set<String>? = null,
    ): List<Pair<List<LinkCandidateRow>, LinkCandidateRow>> {
        if (wallets.size < 2 || banks.isEmpty()) return emptyList()

        val walletAmounts = HashMap<String, BigDecimal>(wallets.size)
        val walletTails = HashMap<String, Set<String>>(wallets.size)
        val walletKinds = HashMap<String, String?>(wallets.size)
        val timedWallets = wallets.filter { w ->
            val inst = walletInstants[w.eventId] ?: return@filter false
            if (!inst.hasTimeOfDay) return@filter false
            val amt = ReconciliationRules.amount(w.amountDecimal) ?: return@filter false
            if (amt.signum() <= 0) return@filter false
            walletAmounts[w.eventId] = amt
            walletTails[w.eventId] = SourceSemantics.walletCardTails(w)
            walletKinds[w.eventId] = SourceSemantics.walletCardKind(w)
            true
        }
        if (timedWallets.size < 2) return emptyList()

        val uniqueByBank = ArrayList<Pair<List<LinkCandidateRow>, LinkCandidateRow>>()
        for (bank in banks) {
            val bankAmount = ReconciliationRules.amount(bank.amountDecimal) ?: continue
            if (bankAmount.signum() <= 0) continue
            val bankInstant = bankInstants[bank.eventId] ?: continue
            val bankCurrency = bank.currency.trim().uppercase(Locale.ROOT)
            if (bankCurrency.isEmpty()) continue

            val compatible = timedWallets.filter { w ->
                if (w.direction != bank.direction) return@filter false
                if (!w.currency.trim().equals(bankCurrency, ignoreCase = true)) return@filter false
                val wAmt = walletAmounts.getValue(w.eventId)
                if (wAmt >= bankAmount) return@filter false
                val wInst = walletInstants.getValue(w.eventId)
                if (!withinBankProximity(wInst, bankInstant)) return@filter false
                SourceSemantics.sameTransaction(w, bank) == SourceSemantics.SourcePaymentMatch.MATCH
            }
            if (compatible.size < 2) continue

            val discovered = LinkedHashMap<List<String>, CandidateSubset>()
            val byProvider = compatible.groupBy { it.providerId }
            for ((_, providerWallets) in byProvider) {
                if (providerWallets.size < 2) continue
                val ordered = providerWallets.sortedWith(
                    compareBy<LinkCandidateRow>(
                        { walletInstants.getValue(it.eventId).epochMillis },
                        { it.documentId.orEmpty() },
                        { it.sourceRowNumber ?: Int.MAX_VALUE },
                        { it.eventId },
                    ),
                )
                for (startIdx in ordered.indices) {
                    val startEpoch = walletInstants.getValue(ordered[startIdx].eventId).epochMillis
                    val window = ArrayList<LinkCandidateRow>()
                    for (j in startIdx until ordered.size) {
                        val candidate = ordered[j]
                        if (walletInstants.getValue(candidate.eventId).epochMillis - startEpoch <= WALLET_SPAN_MS) {
                            window += candidate
                        } else {
                            break
                        }
                    }
                    if (window.size < 2 || window.size > MAX_WINDOW_WALLETS) continue
                    val first = window[0]
                    val current = ArrayList<LinkCandidateRow>(MAX_PARTS).apply { add(first) }
                    searchSubsets(
                        window = window,
                        nextIndex = 1,
                        current = current,
                        runningSum = walletAmounts.getValue(first.eventId),
                        currentTails = walletTails.getValue(first.eventId),
                        currentKind = walletKinds[first.eventId],
                        target = bankAmount,
                        walletAmounts = walletAmounts,
                        walletTails = walletTails,
                        walletKinds = walletKinds,
                        bank = bank,
                        bankInstant = bankInstant,
                        walletInstants = walletInstants,
                        scopedIds = scopedIds,
                        out = discovered,
                    )
                }
            }
            if (discovered.isEmpty()) continue
            val minDistance = discovered.values.minOf { it.distanceScore }
            val best = discovered.values.filter { it.distanceScore == minDistance }
            if (best.size == 1) {
                uniqueByBank += best.single().wallets to bank
            }
        }
        if (uniqueByBank.isEmpty()) return emptyList()

        // 任一钱包子单被多笔招行流水同时认领时，保守放弃冲突组，绝不猜测。
        val walletClaims = HashMap<String, Int>()
        for ((groupWallets, _) in uniqueByBank) {
            for (w in groupWallets) {
                walletClaims.merge(w.eventId, 1, Int::plus)
            }
        }
        return uniqueByBank.filter { (groupWallets, _) ->
            groupWallets.all { (walletClaims[it.eventId] ?: 0) == 1 }
        }
    }

    private fun withinBankProximity(walletInstant: EventInstant, bankInstant: EventInstant): Boolean =
        if (bankInstant.hasTimeOfDay) {
            abs(bankInstant.epochMillis - walletInstant.epochMillis) <= BANK_TIME_TOLERANCE_MS
        } else {
            bankInstant.withinDays(walletInstant, BANK_DATE_ONLY_WINDOW_DAYS)
        }

    private fun searchSubsets(
        window: List<LinkCandidateRow>,
        nextIndex: Int,
        current: MutableList<LinkCandidateRow>,
        runningSum: BigDecimal,
        currentTails: Set<String>,
        currentKind: String?,
        target: BigDecimal,
        walletAmounts: Map<String, BigDecimal>,
        walletTails: Map<String, Set<String>>,
        walletKinds: Map<String, String?>,
        bank: LinkCandidateRow,
        bankInstant: EventInstant,
        walletInstants: Map<String, EventInstant>,
        scopedIds: Set<String>?,
        out: MutableMap<List<String>, CandidateSubset>,
    ) {
        if (current.size >= 2 && runningSum.compareTo(target) == 0) {
            if (scopedIds == null || bank.eventId in scopedIds || current.any { it.eventId in scopedIds }) {
                val key = current.map { it.eventId }.sorted()
                val distance = computeDistance(current, bankInstant, walletInstants)
                val existing = out[key]
                if (existing == null || distance < existing.distanceScore) {
                    out[key] = CandidateSubset(current.toList(), distance)
                }
            }
            return
        }
        if (current.size >= MAX_PARTS || nextIndex >= window.size) return

        for (i in nextIndex until window.size) {
            val candidate = window[i]
            val candAmt = walletAmounts.getValue(candidate.eventId)
            val nextSum = runningSum.add(candAmt)
            if (nextSum > target) continue

            val candTails = walletTails.getValue(candidate.eventId)
            val mergedTails = when {
                currentTails.isEmpty() -> candTails
                candTails.isEmpty() -> currentTails
                else -> currentTails.intersect(candTails)
            }
            if (currentTails.isNotEmpty() && candTails.isNotEmpty() && mergedTails.isEmpty()) continue

            val candKind = walletKinds[candidate.eventId]
            if (currentKind != null && candKind != null && currentKind != candKind) continue
            val mergedKind = currentKind ?: candKind

            current.add(candidate)
            searchSubsets(
                window = window,
                nextIndex = i + 1,
                current = current,
                runningSum = nextSum,
                currentTails = mergedTails,
                currentKind = mergedKind,
                target = target,
                walletAmounts = walletAmounts,
                walletTails = walletTails,
                walletKinds = walletKinds,
                bank = bank,
                bankInstant = bankInstant,
                walletInstants = walletInstants,
                scopedIds = scopedIds,
                out = out,
            )
            current.removeAt(current.lastIndex)
        }
    }

    private fun computeDistance(
        wallets: List<LinkCandidateRow>,
        bankInstant: EventInstant,
        walletInstants: Map<String, EventInstant>,
    ): Long = if (bankInstant.hasTimeOfDay) {
        wallets.minOf { abs(bankInstant.epochMillis - walletInstants.getValue(it.eventId).epochMillis) }
    } else {
        wallets.minOf { abs(ChronoUnit.DAYS.between(walletInstants.getValue(it.eventId).date, bankInstant.date)) }
    }
}
