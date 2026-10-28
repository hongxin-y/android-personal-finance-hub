package com.relos.personalfinance.importer

import com.relos.personalfinance.data.ProviderKey
import java.math.BigDecimal

/**
 * 事件身份的唯一定义处。
 *
 * 两条硬约束：
 * 1. 有原生订单号时，身份必须包含 provider/account/订单号/类型/方向/金额/币种/时间/状态，
 *    否则「同一订单号的退款/状态变体」会被错误合并。
 * 2. 没有原生订单号时，v2 用 R2 + 真实物理行号。旧 R 指纹保持不动，
 *    通过同文档语义多重集兼容；两种行号不能共享身份空间。
 */
internal object EventIdentity {
    /** 金额比较必须忽略尾随零：`12.50` 与 `12.5` 是同一笔金额。 */
    fun canonicalAmount(amountDecimal: String): String = runCatching {
        BigDecimal(amountDecimal).stripTrailingZeros().toPlainString()
    }.getOrDefault(amountDecimal)

    fun nativeFingerprint(
        provider: ProviderKey,
        accountId: String,
        nativeId: String,
        eventType: String,
        direction: String,
        amountDecimal: String,
        currency: String,
        occurredAtText: String,
        status: String,
    ): String = listOf(
        "N2",
        provider.name,
        accountId,
        nativeId,
        eventType,
        direction,
        canonicalAmount(amountDecimal),
        currency,
        occurredAtText,
        status,
    ).joinToString("|", transform = ::escape)

    /** v2 物理行号指纹，与旧版逻辑行号隔离。 */
    fun rawFingerprint(
        provider: ProviderKey,
        accountId: String,
        sha256: String,
        sourceRowNumber: Int,
    ): String = "R2|${provider.name}|$accountId|$sha256|$sourceRowNumber"

    /** 不含订单号本身的语义元组，用于跨 v1/v2 指纹的兼容比较。 */
    fun semanticKey(
        eventType: String,
        direction: String,
        amountDecimal: String,
        currency: String,
        occurredAtText: String,
        status: String,
    ): String = listOf(
        eventType,
        direction,
        canonicalAmount(amountDecimal),
        currency,
        occurredAtText,
        status,
    ).joinToString("|", transform = ::escape)

    /** 无订单号事件的跨文件候选键（金额/方向/时间相同）。 */
    fun unnumberedCandidateKey(direction: String, amountDecimal: String, occurredAtText: String): String =
        listOf(direction, canonicalAmount(amountDecimal), occurredAtText).joinToString("|", transform = ::escape)

    /** 无订单号事件的顺序上下文键；用于重叠账单的相邻行对齐。 */
    fun sequenceKey(
        eventType: String,
        direction: String,
        amountDecimal: String,
        currency: String,
        occurredAtText: String,
        status: String,
    ): String = semanticKey(eventType, direction, amountDecimal, currency, occurredAtText, status)

    /** 转义分隔符，保证拼接后的键无歧义。 */
    private fun escape(value: String): String = buildString(value.length) {
        value.forEach { ch ->
            when (ch) {
                '\\' -> append("\\\\")
                '|' -> append("\\p")
                '\u001F' -> append("\\u")
                else -> append(ch)
            }
        }
    }
}
