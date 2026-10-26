package com.relos.personalfinance.data

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * 一条记录的**待复核/口径说明**（只读诊断）。
 *
 * - [title]：界面标题，只会是 [ReviewExplainer.TITLE_REFUND_PENDING]（退款待匹配）、
 *   [ReviewExplainer.TITLE_CAPITAL_DIRECTION_UNKNOWN]（资金划转方向未注明）、
 *   [ReviewExplainer.TITLE_NEEDS_REVIEW]（交易需核对）或 [ReviewExplainer.TITLE_INFO]（记录说明）；
 * - [reasons]：逐条中文原因，**全部来自本机数据库里真实存在的字段**（方向/状态/金额/币种/
 *   时间/订单号/质量/关联/摘要原文），不推测、不给概率、不编造账单里没有的值。
 */
data class ReviewExplanation(
    val title: String,
    val reasons: List<String>,
)

/**
 * 待复核原因解释器（v0.6，**只读**）。
 *
 * 设计约束：
 * - 只读：不写任何表，不改 `quality`/`eventId`/指纹/金额/方向/状态，也不清除旧的 `NEEDS_REVIEW`；
 * - 原因必须可定位：同订单号的多个语义版本用 `existingNativeEvents` 复述；没有订单号的记录用
 *   `unnumberedEventKeys` 找「跨文件同方向、同金额、同日期」的相似候选；
 * - 方向未注明时只说「账单未提供收支方向，部分支付宝行可能标不计收支」，
 *   **不**声称这条原始行一定写了「不计收支」，也不把方向猜成收入或支出；
 * - 找不到可定位原因但旧标记仍在时，坦言「历史复核标记」，请用户核对原件。
 */
object ReviewExplainer {
    /** 有明确退款线索但还没匹配到原消费。 */
    const val TITLE_REFUND_PENDING = "退款待匹配"

    /** 摘要明确是本金/账户间资金划转，但账单没有给出收支方向。 */
    const val TITLE_CAPITAL_DIRECTION_UNKNOWN = "资金划转方向未注明"

    /** 记录带待复核标记（跨文件/状态变体/方向不明等）。 */
    const val TITLE_NEEDS_REVIEW = "交易需核对"

    /** 没有待复核标记、也没有退款/本金歧义，只做记录说明。 */
    const val TITLE_INFO = "记录说明"

    suspend fun explain(database: FinanceDatabase, eventId: String): ReviewExplanation =
        withContext(Dispatchers.IO) {
            if (eventId.isBlank()) {
                return@withContext ReviewExplanation(TITLE_INFO, listOf("没有选择要说明的记录"))
            }
            val dao = database.dao()
            val event = dao.eventById(eventId)
                ?: return@withContext ReviewExplanation(
                    TITLE_INFO,
                    listOf("找不到这笔记录，可能已被删除；请刷新列表后重试"),
                )
            val decision = dao.eventTransfer(eventId)?.decision
            val row = ReconciliationRules.rowOf(event, decision)
            val refundLike = RefundRecognition.isRefund(row)
            val capitalReason = CapitalTransferRules.reason(row)
            val isReview = event.quality == DataQuality.NEEDS_REVIEW.name
            val links = dao.allEventLinks()
                .filter { it.primaryEventId == eventId || it.secondaryEventId == eventId }
            val refundLinks = links.filter { it.kind == LinkKind.REFUND.name }
            val sameLinks = links.filter { it.kind == LinkKind.SAME_TRANSACTION.name }

            val reasons = ArrayList<String>()

            // 1) 先复述账单原文（真实字段）。
            reasons += "账单原文：${providerLabel(event.providerId)}，" +
                "时间 ${event.occurredAtText.ifBlank { "（空）" }}，" +
                "方向 ${directionLabel(event.direction)}，" +
                "金额 ${event.amountDecimal} ${event.currency.ifBlank { "（币种为空）" }}，" +
                "状态「${event.status.ifBlank { "空" }}」" +
                "，记录质量 ${qualityLabel(event.quality)}"
            reasons += if (event.nativeId.isNullOrBlank()) {
                "这笔记录没有可用的订单号（空或占位符），无法按订单号与其他文件对齐"
            } else {
                "订单号：${event.nativeId}"
            }

            // 2) 方向未注明（不猜、不编造原始「不计收支」值）。
            if (event.direction == "UNKNOWN") {
                reasons += "账单未提供收支方向，部分支付宝行可能标不计收支；" +
                    "本应用不改写原始方向，也不会把它猜成收入或支出"
            }

            // 3) 本金/资金划转线索。
            if (capitalReason != null) {
                reasons += capitalReason
                if (event.direction == "UNKNOWN") {
                    reasons += "摘要明确是本金/账户间资金划转，但账单没有注明方向：" +
                        "个人口径把它单列为本金（金额见该币种的「方向未注明的本金」），不计日常收入/支出，也不推测方向"
                }
                if (isReview) {
                    reasons += "资金划转单列只说明它不是个人消费，不代表已排查重复记录；原待复核标记与原因继续保留"
                }
            }

            // 4) 退款线索与已确认关联。
            if (refundLike) {
                reasons += "账单含明确退款线索（${refundClueText(event)}）"
            }
            if (refundLinks.isEmpty()) {
                if (refundLike && (event.direction == "IN" || event.direction == "UNKNOWN")) {
                    reasons += "尚未匹配原消费：确认退款关系前不抵扣，也不当普通收入"
                }
            } else {
                refundLinks.forEach { link ->
                    val otherId = if (link.secondaryEventId == eventId) link.primaryEventId else link.secondaryEventId
                    val role = if (link.secondaryEventId == eventId) "这笔是退款，原消费" else "这笔是原消费，退款"
                    val other = dao.eventById(otherId)
                    reasons += if (other == null) {
                        "已确认退款关联，但对方记录已不存在；请刷新列表"
                    } else {
                        "已确认退款关联：$role ${other.occurredAtText} ${other.amountDecimal} ${other.currency}" +
                            "（状态「${other.status.ifBlank { "空" }}」）"
                    }
                }
            }
            sameLinks.forEach { link ->
                val otherId = if (link.secondaryEventId == eventId) link.primaryEventId else link.secondaryEventId
                val other = dao.eventById(otherId)
                if (other != null) {
                    reasons += "已确认「同一笔交易」：另一侧是 ${providerLabel(other.providerId)} " +
                        "${other.occurredAtText} ${other.amountDecimal} ${other.currency}，只计一次"
                }
            }

            // 5) 待复核原因（可定位的优先）。
            if (isReview) {
                val qualityCauses = qualityCauses(dao, event)
                reasons += qualityCauses
                if (qualityCauses.isEmpty() && event.direction != "UNKNOWN") {
                    reasons += "历史复核标记：当前库内字段无法定位具体原因（可能来自旧版本的跨文件/状态变体判定），请核对原始账单文件"
                }
            }

            // 6) 用户自己的决定（本人互转）。
            when (SelfTransferDecision.fromIdOrNull(decision)) {
                SelfTransferDecision.SELF ->
                    reasons += "已标记本人账户互转：勾选「排除本人账户互转」时不计入收支，列表仍然保留"
                SelfTransferDecision.NOT_SELF ->
                    reasons += "已明确否认本人账户互转，本应用不再提示"
                null -> Unit
            }

            // 7) 结论：只读、不自动处理。
            reasons += "以上原因全部来自本机账单字段；本应用不自动确认、不自动合并、不改写原始记录"

            val title = when {
                refundLike && refundLinks.isEmpty() &&
                    (event.direction == "IN" || event.direction == "UNKNOWN") -> TITLE_REFUND_PENDING
                capitalReason != null && event.direction == "UNKNOWN" -> TITLE_CAPITAL_DIRECTION_UNKNOWN
                isReview || event.direction == "UNKNOWN" -> TITLE_NEEDS_REVIEW
                else -> TITLE_INFO
            }
            ReviewExplanation(title, reasons)
        }

    /** 可定位的待复核原因：同订单号多版本 / 无订单号的跨文件相似候选。 */
    private suspend fun qualityCauses(
        dao: FinanceDao,
        event: NormalizedEventEntity,
    ): List<String> {
        val reasons = ArrayList<String>()
        val nativeId = event.nativeId?.trim().orEmpty()
        if (nativeId.isNotEmpty()) {
            val versions = dao.existingNativeEvents(event.providerId, event.accountId, nativeId)
                .map { semanticTuple(it) }
                .distinct()
            if (versions.size > 1) {
                reasons += "同订单号「$nativeId」在本平台账户下有 ${versions.size} 条状态、金额或时间不同的记录" +
                    "（状态/金额/日期/类型不一致），因此按待复核保留，不自动合并"
            }
        } else {
            val similar = dao.unnumberedEventKeys(
                event.providerId,
                event.accountId,
                event.documentId.orEmpty(),
            ).filter { key ->
                key.eventId != event.eventId &&
                    key.direction == event.direction &&
                    key.occurredAtText == event.occurredAtText &&
                    sameAmount(key.amountDecimal, event.amountDecimal)
            }
            if (similar.isNotEmpty()) {
                reasons += "无订单号：本平台账户内有 ${similar.size} 条同方向、同金额、同日期的记录" +
                    "（跨文件相似候选），因此按待复核保留，不自动合并"
            }
        }
        return reasons
    }

    private fun semanticTuple(event: ExistingNativeEvent): String = listOf(
        event.eventType,
        event.direction,
        canonicalAmount(event.amountDecimal),
        event.currency,
        event.occurredAtText,
        event.status,
    ).joinToString("|")

    private fun canonicalAmount(text: String): String =
        StatementFlowEligibility.parseAmount(text)?.stripTrailingZeros()?.toPlainString() ?: text.trim()

    /** 金额比较：能解析成十进制就按数值比较（`12.5` 与 `12.50` 视为相同），否则退回字面比较。 */
    private fun sameAmount(candidate: String, target: String): Boolean {
        val left = StatementFlowEligibility.parseAmount(candidate)
        val right = StatementFlowEligibility.parseAmount(target)
        return if (left != null && right != null) left.compareTo(right) == 0 else candidate.trim() == target.trim()
    }

    /** 只复述命中的退款线索原文（不推断）。 */
    private fun refundClueText(event: NormalizedEventEntity): String {
        val texts = listOf(
            event.merchant,
            event.product,
            event.note,
            event.transactionType,
            event.sourceCategory,
            event.status,
            event.eventType,
        ).map { it.trim() }.filter { it.isNotEmpty() }
        return if (texts.isEmpty()) "事件类型 ${event.eventType}" else texts.joinToString(" / ")
    }

    private fun providerLabel(providerId: String): String =
        ProviderKey.entries.firstOrNull { it.name == providerId }?.label ?: providerId

    private fun directionLabel(direction: String): String = when (direction) {
        "IN" -> "入账（IN）"
        "OUT" -> "支出（OUT）"
        else -> "未知（UNKNOWN，账单未注明）"
    }

    private fun qualityLabel(quality: String): String = when (quality) {
        DataQuality.NEEDS_REVIEW.name -> "待复核（NEEDS_REVIEW）"
        DataQuality.AUTHORITATIVE_UNRECONCILED.name -> "可信未对账（AUTHORITATIVE_UNRECONCILED）"
        DataQuality.SNAPSHOT_ONLY.name -> "仅快照（SNAPSHOT_ONLY）"
        DataQuality.ESTIMATED.name -> "估算（ESTIMATED）"
        DataQuality.NEEDS_AUTH.name -> "待授权（NEEDS_AUTH）"
        else -> quality.ifBlank { "（空）" }
    }
}
