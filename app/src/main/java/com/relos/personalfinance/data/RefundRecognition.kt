package com.relos.personalfinance.data

import java.util.Locale

/**
 * 明确退款线索的**唯一**识别实现，以及退款店名归一化（纯函数、无数据库/Android 依赖）。
 *
 * 为什么需要它：支付宝/微信常把退款写成「退款-店名」「退款－店名」「退款：店名」，
 * 原记录的 `merchant` 就带着退款标签；而 v0.5 的候选证据比较的是**原文**，
 * 于是「退款-示例便利店」与之前的付款「示例便利店」永远配不上。这里把标签与
 * 空白/常见连字符去掉，得到可比较的**标准店名**，用于候选证据与全局退款建议。
 *
 * 硬约束：
 * - 只识别**明确**的退款线索：文本字段（商户/商品/备注）的**前缀**标签、整词的交易类型、
 *   整词的已完成退款状态、或解析器已写入的 `eventType = REFUND`；
 *   普通商品名中间出现「退款」两个字（例如「退款险服务费」）**不**算退款；
 * - 纯函数、不改任何原始字段：调用方仍然只能通过用户确认的关联表达退款语义；
 * - 归一化只用于**比较与展示**，绝不写回数据库，因此旧数据无需重导即生效。
 */
object RefundRecognition {
    /** 明确的退款前缀标签（账单把退款写成「退款-店名」等）。 */
    private val REFUND_PREFIXES = listOf(
        "退款-", "退款－", "退款—", "退款–", "退款：", "退款:", "退款 ", "退款\t",
    )

    /** 只有标签、没有店名的写法。 */
    private const val REFUND_LABEL = "退款"

    /** 交易类型/账单分类里表示退款的**整词**（不做包含判断）。 */
    private val REFUND_TYPES = setOf(
        "退款",
        "退款入账",
        "退款成功",
        "部分退款",
        "全额退款",
        "已退款",
    )

    /** 状态里表示「退款已完成」的**整词**（逐字匹配；「退款处理中」不在此列）。 */
    private val REFUND_COMPLETED_STATUS = setOf(
        "退款成功",
        "已退款",
        "已全额退款",
        "已部分退款",
        "全额退款",
        "部分退款",
        "退款完成",
        "退款已到账",
    )

    private val SPACES = Regex("[\\s\\u3000]+")
    private val HYPHENS = Regex("[-－—–_]")


    // ---------------------------------------------------------------- 识别

    fun isRefund(event: EventWithProvenance): Boolean = isRefund(
        merchant = event.merchant,
        product = event.product,
        note = event.note,
        transactionType = event.transactionType,
        sourceCategory = event.sourceCategory,
        eventType = event.eventType,
        status = event.status,
        direction = event.direction,
    )

    /** 汇总紧凑投影重载（[TransactionSummaryRow] 已带展示元数据）。 */
    fun isRefund(row: TransactionSummaryRow): Boolean = isRefund(
        merchant = row.merchant,
        product = row.product,
        note = row.note,
        transactionType = row.transactionType,
        sourceCategory = row.sourceCategory,
        eventType = row.eventType,
        status = row.status,
        direction = row.direction,
    )

    /** 候选紧凑投影重载（[LinkCandidateRow] 已带展示元数据）。 */
    fun isRefund(row: LinkCandidateRow): Boolean = isRefund(
        merchant = row.merchant,
        product = row.product,
        note = row.note,
        transactionType = row.transactionType,
        sourceCategory = row.sourceCategory,
        eventType = row.eventType,
        status = row.status,
        direction = row.direction,
    )

    /**
     * 纯文本入口：参数就是账单里的展示文本列。
     *
     * 判定顺序（任一命中即退款线索）：
     * 1. 商户/商品/备注以退款标签**开头**；
     * 2. 交易类型/账单分类是整词「退款」等；
     * 3. 状态是整词的已完成退款措辞；
     * 4. 解析器已把 `eventType` 写成 `REFUND`（v0.5 既有口径，保持身份不变）。
     */
    fun isRefund(
        merchant: String = "",
        product: String = "",
        note: String = "",
        transactionType: String = "",
        sourceCategory: String = "",
        eventType: String = "",
        status: String = "",
        direction: String = "",
    ): Boolean {
        if (hasRefundLabel(merchant) || hasRefundLabel(product) || hasRefundLabel(note)) return true
        if (transactionType.trim() in REFUND_TYPES) return true
        if (sourceCategory.trim() in REFUND_TYPES) return true
        // v0.14.0：OUT 方向的「已退款」「已全额退款」「已退款(¥0.54)」是**支出进度**，不是退款入账。
        // 把它当退款会同时压掉真实支出、让退款父单找不到，并让跨源关联少一端。
        // 「退款成功」不算进度措辞：支付宝/微信把退款行本身导出成「支出 + 退款成功」。
        val progressOnly = direction == "OUT" && status.contains("退款") && !status.contains("成功")
        if (progressOnly) return false
        if (status.trim() in REFUND_COMPLETED_STATUS) return true
        return eventType.trim() == REFUND_TYPE
    }

    /** 文本是否以退款标签开头（或整段就是「退款」）。 */
    fun hasRefundLabel(text: String): Boolean {
        val trimmed = text.trim()
        if (trimmed.isEmpty()) return false
        if (trimmed == REFUND_LABEL) return true
        return REFUND_PREFIXES.any { trimmed.startsWith(it) }
    }

    /**
     * 交易类型/账单分类是否是退款**整词**（v0.13.4 无效交易判定复用，避免第二套词表）。
     *
     * 与 [isRefund] 的第 2 条判定完全同源：只做整词匹配，不看包含关系。
     */
    fun isRefundTypeWording(text: String): Boolean = text.trim() in REFUND_TYPES

    /**
     * 状态是否是「退款已完成」的明确措辞。
     *
     * 先逐字匹配退款完成白名单（这样「已部分退款」不会被通用矛盾词「部分」误拦），
     * 再退回 [StatementFlowEligibility] 的完成白名单（例如「退款成功」「支付成功」）。
     * 「退款处理中」「退款失败」「部分退款处理中」等一律 false。
     */
    fun isCompletedRefundStatus(status: String): Boolean {
        val text = status.trim()
        if (text.isEmpty()) return false
        if (text in REFUND_COMPLETED_STATUS) return true
        return StatementFlowEligibility.isExplicitlyCompleted(text)
    }

    /** 去掉退款标签后的原始文本（保留其余有效字，不做其它改写）。 */
    fun stripRefundLabel(text: String): String {
        var current = text.trim()
        while (true) {
            if (current == REFUND_LABEL) return ""
            val prefix = REFUND_PREFIXES.firstOrNull { current.startsWith(it) } ?: return current.trim()
            current = current.removePrefix(prefix).trim()
        }
    }


    // ------------------------------------------------------------ 店名归一化

    /**
     * 标准店名：优先商户，商户为空（或只有退款标签）时退到商品/备注。
     *
     * 归一化 = 去退款标签 + 去空白 + 去常见连字符 + 小写；
     * 只用于**比较与展示**，不写库。取不到有效店名时返回空串（调用方不得据此强匹配）。
     */
    fun normalizedMerchant(event: EventWithProvenance): String =
        normalizedMerchant(event.merchant, event.product, event.note)

    fun normalizedMerchant(row: TransactionSummaryRow): String =
        normalizedMerchant(row.merchant, row.product, row.note)

    fun normalizedMerchant(row: LinkCandidateRow): String =
        normalizedMerchant(row.merchant, row.product, row.note)

    fun normalizedMerchant(merchant: String, product: String = "", note: String = ""): String {
        for (candidate in listOf(merchant, product, note)) {
            val normalized = normalizeStoreName(candidate)
            if (normalized.isNotEmpty()) return normalized
        }
        return ""
    }

    private fun normalizeStoreName(text: String): String {
        if (text.isBlank()) return ""
        val stripped = stripRefundLabel(text)
        if (stripped.isBlank()) return ""
        return stripped
            .replace(SPACES, "")
            .replace(HYPHENS, "")
            .lowercase(Locale.ROOT)
    }

    /** 解析器写入的退款事件类型（v0.5 既有口径，**不修改**，以免改变事件指纹）。 */
    const val REFUND_TYPE = "REFUND"
}
