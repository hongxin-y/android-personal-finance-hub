package com.relos.personalfinance

import com.relos.personalfinance.data.EventWithProvenance
import java.math.BigDecimal
import java.time.LocalDate
import java.time.format.DateTimeFormatter
import java.util.Locale

/** 只使用账单明确给出的描述，不从金额猜测用途。 */
internal object TransactionPresentation {
    fun title(event: EventWithProvenance): String {
        val merchant = meaningful(event.merchant)
        val type = meaningful(event.transactionType)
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

    fun subtitle(event: EventWithProvenance): String {
        val title = title(event)
        return listOf(event.product, event.note, event.paymentMethod)
            .map(::meaningful).firstOrNull { it.isNotEmpty() && it != title && it != event.merchant }
            ?: providerText(event.providerId)
    }

    fun amount(event: EventWithProvenance): String {
        val sign = when (event.direction) { "OUT" -> "−"; "IN" -> "+"; else -> "" }
        return sign + currencyAmount(event.amountDecimal, event.currency)
    }

    fun displayAmount(event: EventWithProvenance): String {
        val net = event.netExpenseDecimal ?: return amount(event)
        val sign = if (runCatching { BigDecimal(net).signum() > 0 }.getOrDefault(false)) "−" else ""
        return sign + currencyAmount(net, event.currency)
    }

    fun sourceLabel(event: EventWithProvenance): String = listOfNotNull(
        providerText(event.providerId), event.fundingProviderId?.let(::providerText),
    ).distinct().joinToString(" · ")

    fun refundLabel(event: EventWithProvenance): String? = when {
        event.refundParentEventId != null -> "已抵扣原消费 · 不计收入"
        event.netExpenseDecimal != null && runCatching { BigDecimal(event.netExpenseDecimal).signum() == 0 }.getOrDefault(false) -> "全额退款"
        event.netExpenseDecimal != null -> "已退 ${currencyAmount(event.refundTotalDecimal, event.currency)} · 显示净支出"
        event.direction == "IN" && (event.eventType == "REFUND" || event.transactionType.contains("退款") || event.status.contains("退款")) -> "退款待匹配"
        else -> null
    }

    fun currencyAmount(amountDecimal: String, currencyCode: String): String {
        val value = runCatching { BigDecimal(amountDecimal).abs().stripTrailingZeros() }.getOrNull()
        val number = value?.let { if (it.scale() < 2) it.setScale(2).toPlainString() else it.toPlainString() }
            ?: amountDecimal
        val currency = when (currencyCode) { "CNY" -> "¥"; "USD" -> "US$"; "HKD" -> "HK$"; else -> "$currencyCode " }
        return "$currency$number"
    }

    fun shortTime(text: String): String {
        val normal = text.replace('/', '-')
        return if (normal.length >= 16 && normal[4] == '-' && normal[7] == '-') {
            "${normal.substring(5, 7)}/${normal.substring(8, 10)} ${normal.substring(11, 16)}"
        } else if (normal.length == 10 && normal[4] == '-') normal.substring(5).replace('-', '/')
        else text
    }

    fun dayKey(text: String): String = text.replace('/', '-').take(10)
    fun dayLabel(text: String): String = runCatching {
        LocalDate.parse(dayKey(text)).format(DateTimeFormatter.ofPattern("M月d日  EEEE", Locale.SIMPLIFIED_CHINESE))
    }.getOrDefault(dayKey(text))

    fun meaningful(text: String): String = text.trim().takeUnless { it in setOf("", "/", "-", "--", "无", "未知", "N/A") }.orEmpty()
}
