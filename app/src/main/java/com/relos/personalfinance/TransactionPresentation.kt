package com.relos.personalfinance

import com.relos.personalfinance.data.AmountSplitRules
import com.relos.personalfinance.data.EventAmountSplitEntity
import com.relos.personalfinance.data.EventWithProvenance
import com.relos.personalfinance.data.ProviderKey
import com.relos.personalfinance.data.RefundRecognition
import com.relos.personalfinance.data.CapitalTransferRules
import com.relos.personalfinance.data.SummaryMode
import com.relos.personalfinance.data.TransactionCategory
import java.math.BigDecimal
import java.time.LocalDate
import java.time.format.DateTimeFormatter
import java.util.Locale

/** 只使用账单明确给出的描述，不从金额猜测用途。 */
internal object TransactionPresentation {
    /** 对明确“收益发放/到账”的账单文本，覆盖导出时错误的 OUT/UNKNOWN 展示方向。 */
    fun effectiveDirection(event: EventWithProvenance): String =
        if (CapitalTransferRules.isExplicitIncomeCredit(event)) "IN" else event.direction

    fun title(event: EventWithProvenance): String {
        val merchant = meaningful(event.merchant)
        val type = meaningful(event.transactionType)
        if (RefundRecognition.isRefund(event) && event.direction != "OUT") {
            val shop = refundMerchant(event)
            if (shop.isNotBlank()) return "退款 · $shop"
        }
        if (type.contains("转账") && merchant.isNotEmpty()) {
            return when (event.direction) {
                "OUT" -> "转账给 $merchant"
                "IN" -> "来自 $merchant 的转账"
                else -> "转账 · $merchant"
            }
        }
        return merchant.ifBlank { meaningful(event.product) }
            .ifBlank { type }.ifBlank { "未提供交易说明" }
    }

    fun refundMerchant(event: EventWithProvenance): String = listOf(event.merchant, event.product, event.note)
        .map { RefundRecognition.stripRefundLabel(meaningful(it)) }.firstOrNull { it.isNotBlank() }.orEmpty()

    fun subtitle(event: EventWithProvenance): String {
        val title = title(event)
        return listOf(event.product, event.note, event.paymentMethod)
            .map(::meaningful).firstOrNull { it.isNotEmpty() && it != title && it != event.merchant }
            ?: providerText(event.providerId)
    }

    /** 次行说明：当右侧已显示来源平台名时，不重复回退为相同平台名。 */
    fun rowSubtitle(event: EventWithProvenance, endLabel: String): String {
        val title = title(event)
        val detail = listOf(event.product, event.note, event.paymentMethod, event.transactionType)
            .map(::meaningful)
            .firstOrNull { it.isNotEmpty() && it != title && it != event.merchant && it != endLabel }
        if (detail != null) return detail
        val provider = providerText(event.providerId)
        return if (provider == endLabel) "" else provider
    }

    fun formatCount(count: Int): String = java.text.NumberFormat.getIntegerInstance(Locale.US).format(count)

    fun amount(event: EventWithProvenance): String {
        val sign = when (effectiveDirection(event)) { "OUT" -> "−"; "IN" -> "+"; else -> "" }
        return sign + currencyAmount(event.amountDecimal, event.currency)
    }

    fun displayAmount(event: EventWithProvenance): String {
        val net = event.netExpenseDecimal ?: return amount(event)
        val sign = if (runCatching { BigDecimal(net).signum() > 0 }.getOrDefault(false)) "−" else ""
        return sign + currencyAmount(net, event.currency)
    }

    /**
     * 组合来源标签里的**渠道简称**：微信支付 -> 微信，支付宝 -> 支付宝，招商银行 -> 招商银行。
     *
     * 只用于已确认跨来源同笔的组合标签，单来源仍显示完整平台名（[providerText]）。
     */
    private fun brandLabel(providerId: String): String = when (providerId) {
        ProviderKey.WECHAT.name -> "微信"
        else -> providerText(providerId)
    }

    /**
     * 来源标签：单来源显示平台名；已确认跨来源同笔时显示组合标签
     * （「支付宝*招商银行」/「微信*招商银行」）。`*` 表示两份原始记录合并为同一笔，
     * 常规列表只计一次。
     */
    fun sourceLabel(event: EventWithProvenance): String {
        val own = providerText(event.providerId)
        val funding = event.fundingProviderId?.let(::providerText)
        if (funding == null || funding == own) return own
        return "${brandLabel(event.providerId)}*$funding"
    }

    fun refundLabel(event: EventWithProvenance, mode: SummaryMode = SummaryMode.PERSONAL): String? = when {
        mode == SummaryMode.CASH_FLOW && (event.refundParentEventId != null || event.netExpenseDecimal != null) -> "退款已关联 · 按原额显示"
        event.refundParentEventId != null -> "已抵扣原消费 · 不计收入"
        event.netExpenseDecimal != null && runCatching { BigDecimal(event.netExpenseDecimal).signum() == 0 }.getOrDefault(false) -> "全额退款"
        event.netExpenseDecimal != null -> "已退 ${currencyAmount(event.refundTotalDecimal, event.currency)} · 显示净支出"
        event.direction != "OUT" && RefundRecognition.isRefund(event) && listOf("失败", "关闭", "取消", "处理中").any { event.status.contains(it) } -> "退款未完成或失败"
        event.direction != "OUT" && RefundRecognition.isRefund(event) -> "退款待匹配"
        event.direction == "OUT" && event.status.contains("退款") -> "原单有退款状态 · 待核对"
        else -> null
    }

    fun currencyAmount(amountDecimal: String, currencyCode: String): String {
        val value = runCatching { BigDecimal(amountDecimal).abs().stripTrailingZeros() }.getOrNull()
        val number = value?.let { if (it.scale() < 2) it.setScale(2).toPlainString() else it.toPlainString() }
            ?: amountDecimal
        val currency = when (currencyCode) { "CNY" -> "¥"; "USD" -> "US$"; "HKD" -> "HK$"; else -> "$currencyCode " }
        return "$currency$number"
    }

    /** 规范化日期（yyyy-MM-dd）的年份；无法解析返回 null。 */
    private fun yearOrNull(text: String): Int? = runCatching {
        LocalDate.parse(text.replace('/', '-').take(10)).year
    }.getOrNull()

    /** 日期分组行内时间：已有日期头时只显示 HH:mm，避免与日期条重复挤占窄屏宽度。 */
    fun timeOfDay(text: String): String {
        val normal = text.replace('/', '-')
        return if (normal.length >= 16 && normal[4] == '-' && normal[7] == '-') {
            normal.substring(11, 16)
        } else {
            shortTime(text)
        }
    }

    /** 列表行时间：默认 MM/dd HH:mm；与今年不同年份时带上前缀年份（如 2024/12/31 18:00）。 */
    fun shortTime(text: String): String {
        val normal = text.replace('/', '-')
        return when {
            normal.length >= 16 && normal[4] == '-' && normal[7] == '-' -> {
                val compact = "${normal.substring(5, 7)}/${normal.substring(8, 10)} ${normal.substring(11, 16)}"
                val year = yearOrNull(normal.substring(0, 10))
                val thisYear = LocalDate.now().year
                if (year != null && year != thisYear) "${normal.substring(0, 4)}/$compact" else compact
            }
            normal.length == 10 && normal[4] == '-' -> normal.substring(5).replace('-', '/')
            else -> text
        }
    }

    fun dayKey(text: String): String = text.replace('/', '-').take(10)

    /** 列表日期分组标题：始终带年份（如「2024年12月31日 周二」），跨年变化一目了然。 */
    fun dayLabel(text: String): String = runCatching {
        LocalDate.parse(dayKey(text)).format(DateTimeFormatter.ofPattern("yyyy年M月d日  EEEE", Locale.SIMPLIFIED_CHINESE))
    }.getOrDefault(dayKey(text))

    fun meaningful(text: String): String = text.trim().takeUnless { it in setOf("", "/", "-", "--", "无", "未知", "N/A") }.orEmpty()

    /**
     * v0.13.3：详情页是否显示「来源分类」这一行。
     *
     * 金额守恒的拆分是分类维度的事实来源：完整拆分之后，原始分类既不参与筛选也不参与统计，
     * 所以当原始分类本身就是「待分类」时，这一行没有任何信息量，只会让人误以为
     * 这笔交易还挂在「待分类」下，直接不显示。
     */
    fun showsSourceCategoryRow(event: EventWithProvenance, splits: List<EventAmountSplitEntity>): Boolean {
        if (!isFullySplit(event, splits)) return true
        val source = meaningful(event.effectiveCategory)
        return source.isNotEmpty() && TransactionCategory.fromId(source) != TransactionCategory.UNCATEGORIZED
    }

    /** 详情页「来源分类」行的标题；完整拆分时注明统计以拆分为准。 */
    fun sourceCategoryRowTitle(event: EventWithProvenance, splits: List<EventAmountSplitEntity>): String = when {
        isFullySplit(event, splits) -> "来源默认分类（统计按拆分）"
        splits.isNotEmpty() -> "来源默认分类"
        else -> "分类"
    }

    /** 拆分金额守恒且至少两项，才认为这笔交易已经被完整拆到其它分类。 */
    fun isFullySplit(event: EventWithProvenance, splits: List<EventAmountSplitEntity>): Boolean =
        (AmountSplitRules.validParts(event.amountDecimal, splits)?.size ?: 0) >= 2
}
