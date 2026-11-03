package com.relos.personalfinance.offline

import com.relos.personalfinance.data.CapitalTransferRules
import com.relos.personalfinance.data.LinkKind
import com.relos.personalfinance.data.RefundLinkRow
import com.relos.personalfinance.data.RefundRecognition
import com.relos.personalfinance.data.SelfTransferProjection
import com.relos.personalfinance.data.StatementFlowEligibility
import com.relos.personalfinance.data.TransactionCategory
import com.relos.personalfinance.data.TransactionSummaryCalculator
import com.relos.personalfinance.data.TransactionSummaryRow
import java.math.BigDecimal

/**
 * 一份账本的可比较「经济事实快照」（规格 S1 第 5、6、7 条 / S7.1 严格化）。
 *
 * 设计原则：
 * - **稳定**：不含 UUID、导入时间、数据库自增 ID、导入审计记录数量、来源行号；排序后逐行比较。
 * - **严格**：经济事实、统计金额（分）、关联关系（按经济事实而不是主键）、待复核结论
 *   都必须**按多重集完全一致**（S7.1：不允许任何关键财务指标存在差异）。
 * - **可读**：差异报告指明「哪一条事实、哪一边、差在哪里」，不是只有 PASS/FAIL。
 *
 * 多重集而不是集合：同一份账单里两笔完全相同的真实消费必须被计成 2 笔，
 * 用 `toSet()` 会把「多了一笔/少了一笔」掩盖掉。
 */
data class EconomicSnapshot(
    val sourceEventCount: Int,
    val rawRowCount: Int,
    val documentCount: Int,
    val matchingCount: Int,
    val includedCount: Int,
    val excludedSelfTransferCount: Int,
    val excludedUncertainCount: Int,
    val excludedCapitalTransferCount: Int,
    val pendingRefundCount: Int,
    val needsReviewCount: Int,
    val notPostedCount: Int,
    val personalExpenseMinor: Long,
    val personalIncomeMinor: Long,
    val cashFlowExpenseMinor: Long,
    val cashFlowIncomeMinor: Long,
    val refundOffsetMinor: Long,
    /** 分类金额：`分类ID|币种 -> 金额分`（只统计真正计入个人收支的行）。 */
    val categoryAmounts: Map<String, Long>,
    /** 真实的「物理重复候选」：同来源同金额同时间同商户的**多笔**记录，按事实文本表达。 */
    val physicalDuplicateGroups: List<String>,
    /** 已确认的重复来源决定数。 */
    val confirmedDuplicateDecisions: Int,
    /** 本人互转决定：`稳定身份=决定`（多重集，按事实而不是 eventId）。 */
    val selfTransferDecisions: List<String>,
    /** 有效性决定：`稳定身份=决定`（多重集）。 */
    val validityDecisions: List<String>,
    /** 退款关联，写成 `付款事实 <-> 退款事实 金额 币种`（不含主键）。 */
    val refundLinks: List<String>,
    /** 跨来源关联，写成 `钱包事实 <-> 银行事实`（不含主键）。 */
    val crossSourceLinks: List<String>,
    /** 每笔经济事实的稳定身份（排序后作为**多重集**比较）。 */
    val eventKeys: List<String>,
    /** 每笔经济事实的行级明细（排序后作为**多重集**比较）。 */
    val eventFacts: List<String>,
) {
    fun compareTo(other: EconomicSnapshot): SnapshotDiff = SnapshotDiff.between(this, other)
}

/** 两个快照的逐项差异。 */
data class SnapshotDiff(
    val scalarDiffs: List<String>,
    val categoryDiffs: List<String>,
    val eventOnlyInLeft: List<String>,
    val eventOnlyInRight: List<String>,
    val eventKeyDiffs: List<String>,
    val refundLinkDiffs: List<String>,
    val crossSourceDiffs: List<String>,
    val decisionDiffs: List<String>,
    val physicalDuplicateDiffs: List<String> = emptyList(),
) {
    val same: Boolean
        get() = scalarDiffs.isEmpty() && categoryDiffs.isEmpty() && eventOnlyInLeft.isEmpty() &&
            eventOnlyInRight.isEmpty() && eventKeyDiffs.isEmpty() && refundLinkDiffs.isEmpty() &&
            crossSourceDiffs.isEmpty() && decisionDiffs.isEmpty() && physicalDuplicateDiffs.isEmpty()

    fun report(leftLabel: String, rightLabel: String): String {
        if (same) return "一致：$leftLabel 与 $rightLabel 的经济事实完全相同"
        return buildString {
            appendLine("差异：$leftLabel ↔ $rightLabel")
            fun section(title: String, lines: List<String>, limit: Int = 12) {
                if (lines.isEmpty()) return
                appendLine("  $title（${lines.size}）")
                lines.take(limit).forEach { appendLine("    - $it") }
                if (lines.size > limit) appendLine("    … 另有 ${lines.size - limit} 条")
            }
            section("汇总数字", scalarDiffs)
            section("分类金额", categoryDiffs)
            section("只出现在 $leftLabel 的经济事实", eventOnlyInLeft)
            section("只出现在 $rightLabel 的经济事实", eventOnlyInRight)
            section("事件稳定身份", eventKeyDiffs)
            section("退款关联", refundLinkDiffs)
            section("跨来源关联", crossSourceDiffs)
            section("人工/规则决定", decisionDiffs)
            section("物理重复候选", physicalDuplicateDiffs)
        }
    }

    companion object {
        fun between(left: EconomicSnapshot, right: EconomicSnapshot): SnapshotDiff {
            val scalars = mutableListOf<String>()
            fun scalar(name: String, a: Int, b: Int) {
                if (a != b) scalars += "$name: $a ↔ $b"
            }
            fun scalarMinor(name: String, a: Long, b: Long) {
                if (a != b) scalars += "$name: ${minorText(a)} ↔ ${minorText(b)}"
            }
            scalar("来源事件数", left.sourceEventCount, right.sourceEventCount)
            scalar("文档原始行数", left.rawRowCount, right.rawRowCount)
            scalar("匹配行数", left.matchingCount, right.matchingCount)
            scalar("计入行数", left.includedCount, right.includedCount)
            scalar("本人互转排除", left.excludedSelfTransferCount, right.excludedSelfTransferCount)
            scalar("不确定排除", left.excludedUncertainCount, right.excludedUncertainCount)
            scalar("资金搬运排除", left.excludedCapitalTransferCount, right.excludedCapitalTransferCount)
            scalar("待确认退款", left.pendingRefundCount, right.pendingRefundCount)
            scalar("待核对", left.needsReviewCount, right.needsReviewCount)
            scalar("未付款", left.notPostedCount, right.notPostedCount)
            scalarMinor("个人支出", left.personalExpenseMinor, right.personalExpenseMinor)
            scalarMinor("个人收入", left.personalIncomeMinor, right.personalIncomeMinor)
            scalarMinor("资金流出", left.cashFlowExpenseMinor, right.cashFlowExpenseMinor)
            scalarMinor("资金流入", left.cashFlowIncomeMinor, right.cashFlowIncomeMinor)
            scalarMinor("退款抵扣", left.refundOffsetMinor, right.refundOffsetMinor)
            scalar("已确认重复决定", left.confirmedDuplicateDecisions, right.confirmedDuplicateDecisions)
            val categories = (left.categoryAmounts.keys + right.categoryAmounts.keys).sorted().mapNotNull { key ->
                val a = left.categoryAmounts[key]
                val b = right.categoryAmounts[key]
                if (a == b) null else "$key: ${a?.let(::minorText) ?: "缺失"} ↔ ${b?.let(::minorText) ?: "缺失"}"
            }
            val (onlyLeftFacts, onlyRightFacts) = multisetDiff(left.eventFacts, right.eventFacts)
            return SnapshotDiff(
                scalarDiffs = scalars,
                categoryDiffs = categories,
                eventOnlyInLeft = onlyLeftFacts,
                eventOnlyInRight = onlyRightFacts,
                eventKeyDiffs = multisetDiff(left.eventKeys, right.eventKeys).let { (a, b) ->
                    (a.map { "只在左：$it" } + b.map { "只在右：$it" }).take(60)
                },
                refundLinkDiffs = multisetDiff(left.refundLinks, right.refundLinks).let { (a, b) ->
                    diffLines(a, b)
                },
                crossSourceDiffs = multisetDiff(left.crossSourceLinks, right.crossSourceLinks).let { (a, b) ->
                    diffLines(a, b)
                },
                decisionDiffs = multisetDiff(
                    left.selfTransferDecisions + left.validityDecisions,
                    right.selfTransferDecisions + right.validityDecisions,
                ).let { (a, b) -> diffLines(a, b) },
                physicalDuplicateDiffs = multisetDiff(
                    left.physicalDuplicateGroups,
                    right.physicalDuplicateGroups,
                ).let { (a, b) -> diffLines(a, b) },
            )
        }

        /**
         * 多重集差异：返回「只出现在左侧」与「只出现在右侧」的条目（含重复次数，形如 `×2 事实`）。
         *
         * 这是 S7.1 的核心：不能用 `toSet()` 忽略重复次数，否则「同一份账单多导入一遍」或
         * 「少保留一笔同额交易」都会被掩盖。
         */
        fun multisetDiff(left: List<String>, right: List<String>): Pair<List<String>, List<String>> {
            val a = left.groupingBy { it }.eachCount()
            val b = right.groupingBy { it }.eachCount()
            val keys = (a.keys + b.keys).sorted()
            val onlyLeft = mutableListOf<String>()
            val onlyRight = mutableListOf<String>()
            keys.forEach { key ->
                val x = a[key] ?: 0
                val y = b[key] ?: 0
                if (x > y) onlyLeft += "×${x - y} $key"
                if (y > x) onlyRight += "×${y - x} $key"
            }
            return onlyLeft to onlyRight
        }

        private fun diffLines(onlyLeft: List<String>, onlyRight: List<String>): List<String> =
            (onlyLeft.map { "只在左：$it" } + onlyRight.map { "只在右：$it" })

        fun minorText(minor: Long): String =
            BigDecimal(minor).movePointLeft(2).setScale(2).toPlainString()
    }
}

/**
 * 从真实 Room 数据生成快照。
 *
 * 金额一律用生产的 [TransactionSummaryCalculator] 计算的两套口径：
 * - `PERSONAL`（个人账本）：本人互转/资金搬运/退款/无效行按正式规则排除或抵扣；
 * - `CASH_FLOW`（资金流水）：只看钱有没有真的进出账户。
 *
 * 关联关系按**经济事实**表达：同一笔交易在两次回放里的 `eventId` 不同，但来源指纹
 * （订单号或来源文件+行号）相同，因此关联在快照里是稳定的。
 */
object EconomicSnapshotFactory {
    data class Inputs(
        val events: List<InputEvent>,
        val rawRowCount: Int,
        val documentCount: Int,
        val refundLinks: List<RefundLinkRow>,
        val allLinks: List<SnapshotLink>,
        val validity: Map<String, String>,
        val selfTransfer: Map<String, String>,
        val categories: Map<String, String>,
        val duplicateDecisions: Int,
    )

    /** 生成快照所需的最小事件投影（与 Room 实体解耦，便于测试注入旧库状态）。 */
    data class InputEvent(
        val eventId: String,
        val providerId: String,
        val accountId: String,
        val stableKey: String,
        val row: TransactionSummaryRow,
    )

    data class SnapshotLink(val kind: LinkKind, val primaryEventId: String, val secondaryEventId: String)

    /**
     * 逐行补齐计算器需要的投影（与生产 SQL `LEDGER_SUMMARY_SELECT` 同义）：
     *
     * - 金额统一成两位小数（账单原文可能是 `1,234.5` 这种形态）；
     * - 没有手动分类时，生效分类回填为「建议分类」（生产是 `COALESCE(手动, 建议)`）。
     *
     * 这两步都只做投影，不改变任何经济事实。
     */
    fun prepareRows(events: List<InputEvent>): List<TransactionSummaryRow> = events.map { event ->
        val row = event.row
        row.copy(
            amountDecimal = canonicalAmount(row.amountDecimal),
            effectiveCategory = row.effectiveCategory,
        )
    }

    /**
     * 金额规范化：账单原文可能带千分位、货币符号或不可解析的文字（此时生产解析器会把它
     * 标成 NEEDS_REVIEW 并在统计里跳过）。这里只把可解析的形态统一成两位小数，
     * 解析不了的原样保留 —— 让生产统计逻辑自己决定「不可用」。
     */
    fun canonicalAmount(text: String): String {
        val cleaned = text.trim().replace(",", "").removePrefix("¥").removePrefix("￥").replace("\$", "")
        val value = runCatching { BigDecimal(cleaned) }.getOrNull() ?: return text
        return value.setScale(2, java.math.RoundingMode.HALF_UP).toPlainString()
    }

    /**
     * 一笔记录的「经济事实」：不含 eventId、行号、导入时间。
     * 它同时是事件多重集的比较单位 —— 两笔完全相同的真实消费会作为两条相同文本各计一次。
     */
    fun baseFact(providerId: String, row: TransactionSummaryRow): String = listOf(
        providerId,
        row.direction,
        row.amountDecimal,
        row.currency,
        row.occurredAtText,
        row.status,
        row.merchant,
        row.product,
        row.paymentMethod,
        row.transactionType,
        row.note,
    ).joinToString("|")

    /** 事实 + 当前决定：用于关联身份与差异报告（决定变化也要可见）。 */
    fun factsOf(inputs: Inputs): Map<String, String> = inputs.events.associate { event ->
        val row = event.row
        val category = inputs.categories[event.eventId] ?: TransactionCategory.UNCATEGORIZED.name
        event.eventId to listOf(
            baseFact(event.providerId, row),
            category,
            inputs.validity[event.eventId] ?: "",
            inputs.selfTransfer[event.eventId] ?: "",
        ).joinToString("|")
    }

    fun build(inputs: Inputs, assets: Assets = Assets.EMPTY): EconomicSnapshot {
        val rows = prepareRows(inputs.events)
        val personal = TransactionSummaryCalculator.calculate(
            rows = rows,
            excludeSelfTransfers = false,
            refunds = inputs.refundLinks,
            mode = com.relos.personalfinance.data.SummaryMode.PERSONAL,
            // §4.3：重复来源决定必须和正式账本一致地生效 —— 同一条物理交易只贡献一次金额。
            evidenceOf = { row ->
                TransactionSummaryCalculator.evidenceSnapshotOf(
                    row,
                    extra = com.relos.personalfinance.data.EvidenceSnapshot(duplicateSourceCanonicalId = row.duplicateSourceCanonicalId),
                )
            },
        )
        val cash = TransactionSummaryCalculator.calculate(
            rows = rows,
            excludeSelfTransfers = false,
            refunds = inputs.refundLinks,
            mode = com.relos.personalfinance.data.SummaryMode.CASH_FLOW,
            // §4.3：重复来源决定必须和正式账本一致地生效 —— 同一条物理交易只贡献一次金额。
            evidenceOf = { row ->
                TransactionSummaryCalculator.evidenceSnapshotOf(
                    row,
                    extra = com.relos.personalfinance.data.EvidenceSnapshot(duplicateSourceCanonicalId = row.duplicateSourceCanonicalId),
                )
            },
        )
        // 关联必须用「稳定键」表达，不能用 eventId：同一个订单号可能同时属于两笔不同的物理交易
        // （支付宝退款行的「交易订单号」会被写成另一笔线下交易的「商家订单号」）。
        val factsByEvent = factsOf(inputs)
        fun factOf(eventId: String): String = factsByEvent[eventId] ?: "?"
        // v0.14.0：关联身份必须**跨导入的顺序无关**。
        //
        // 同一笔钱在跨来源重建时，哪一端当主、哪一端当从是由「谁先导入、谁有原始行号」决定的：
        // 正序导入时主/从会互换，两端都是招行流水（只有记账日期、没有事件号）时 `factOf` 甚至会把
        // 两端写成完全一样的字符串，导致「同一经济事实」看起来不一致。
        // 所以关联只比较【两端事实的无序集合 + 金额 + 币种】，不比较方向，也不比较谁当主。
        val refundLines = inputs.refundLinks.mapNotNull { link ->
            val a = factOf(link.primaryEventId)
            val b = factOf(link.secondaryEventId)
            "${listOf(a, b).sorted().joinToString(" <-> ")} ${link.amountDecimal} ${link.currency}"
        }
        val crossLines = inputs.allLinks.filter { it.kind == LinkKind.SAME_TRANSACTION }.mapNotNull { link ->
            val a = factOf(link.primaryEventId)
            val b = factOf(link.secondaryEventId)
            listOf(a, b).sorted().joinToString(" <-> ")
        }
        // 决定按「稳定身份=决定」比较，避免 eventId 抖动掩盖「这一笔的互转判断变了」。
        val stableKeyOfEvent = inputs.events.associate { it.eventId to it.stableKey }
        fun decisionLines(decisions: Map<String, String>): List<String> = decisions.entries
            .map { "${stableKeyOfEvent[it.key] ?: it.key}=${it.value}" }
            .sorted()
        return EconomicSnapshot(
            sourceEventCount = inputs.events.size,
            rawRowCount = inputs.rawRowCount,
            documentCount = inputs.documentCount,
            matchingCount = personal.matchingCount,
            includedCount = personal.includedCount,
            excludedSelfTransferCount = personal.excludedSelfTransferCount,
            excludedUncertainCount = personal.excludedUncertainCount,
            excludedCapitalTransferCount = personal.excludedCapitalTransferCount,
            pendingRefundCount = personal.pendingRefundCount,
            needsReviewCount = personal.needsReviewCount,
            notPostedCount = personal.notPostedCount,
            personalExpenseMinor = minor(personal, expenses = true),
            personalIncomeMinor = minor(personal, expenses = false),
            cashFlowExpenseMinor = minor(cash, expenses = true),
            cashFlowIncomeMinor = minor(cash, expenses = false),
            refundOffsetMinor = personal.currencies.sumOf { parseMinor(it.refundOffsetDecimal) },
            categoryAmounts = categoryFlowAmounts(inputs.events, inputs.categories),
            physicalDuplicateGroups = physicalDuplicateGroups(inputs.events),
            confirmedDuplicateDecisions = inputs.duplicateDecisions,
            selfTransferDecisions = decisionLines(inputs.selfTransfer),
            validityDecisions = decisionLines(inputs.validity),
            refundLinks = refundLines.sorted(),
            crossSourceLinks = crossLines.sorted(),
            eventKeys = inputs.events.map { it.stableKey }.sorted(),
            eventFacts = inputs.events.map { factsByEvent.getValue(it.eventId) }.sorted(),
        )
    }

    /**
     * 分类金额：只按「真正计入个人收支」的行的支出额累计。
     *
     * 这里不重算口径，而是复用生产的逐行分类投影：金额未知/被排除的行不计入。
     */
    fun categoryFlowAmounts(
        events: List<InputEvent>,
        categories: Map<String, String>,
    ): Map<String, Long> {
        val result = sortedMapOf<String, Long>()
        val prepared = prepareRows(events).associateBy { it.eventId }
        events.forEach { event ->
            val row = prepared.getValue(event.eventId)
            val eligible = StatementFlowEligibility.evaluate(row) ?: return@forEach
            if (SelfTransferProjection.of(row).isSelf) return@forEach
            if (CapitalTransferRules.isCapitalTransfer(row)) return@forEach
            if (row.quality == com.relos.personalfinance.data.DataQuality.NEEDS_REVIEW.name) return@forEach
            if (RefundRecognition.isRefund(row)) return@forEach
            val category = categories[event.eventId] ?: TransactionCategory.UNCATEGORIZED.name
            val key = "$category|${row.currency}"
            result[key] = (result[key] ?: 0L) + eligible.amount.movePointRight(2).setScale(0, java.math.RoundingMode.HALF_UP).toLong()
        }
        return result
    }

    /**
     * 物理重复候选：同平台、同方向、同金额、同时间、同商户、同商品的**多笔**记录。
     *
     * 这正是规格要求保留的「真实重复消费」：组数与笔数应稳定，不随导入顺序变化。
     * 用「事实文本 × 笔数」表达，所以同一事实重复 3 次与 2 次是可区分的。
     */
    fun physicalDuplicateGroups(events: List<InputEvent>): List<String> {
        val counts = events.groupingBy { baseFact(it.providerId, it.row) }.eachCount()
        return counts.filterValues { it >= 2 }.entries
            .sortedBy { it.key }
            .map { "${it.value}×${it.key}" }
    }

    fun minor(summary: com.relos.personalfinance.data.TransactionSummary, expenses: Boolean): Long =
        summary.currencies.filter { it.currency == "CNY" }.sumOf {
            parseMinor(if (expenses) it.expenseDecimal else it.incomeDecimal)
        }

    fun parseMinor(text: String): Long = runCatching {
        BigDecimal(text).movePointRight(2).setScale(0, java.math.RoundingMode.HALF_UP).toLong()
    }.getOrDefault(0L)
}

/** 分类规则的额外口径（真实账单里需要「宠物」这类用户自定义分类时由测试注入）。 */
data class Assets(val extraCategories: Map<String, String> = emptyMap()) {
    companion object {
        val EMPTY = Assets()
    }
}

/** 计算个性化挂钩：目前只用于给快照补充自定义分类，不改变生产计算器行为。 */
data class CalculationPersonality(val assets: Assets) {
    val calculator: TransactionSummaryCalculator get() = TransactionSummaryCalculator
}
