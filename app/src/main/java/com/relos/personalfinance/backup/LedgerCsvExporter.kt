package com.relos.personalfinance.backup

import com.relos.personalfinance.data.AmountSplitRules
import com.relos.personalfinance.data.CustomCategory
import com.relos.personalfinance.data.EventAmountSplitEntity
import com.relos.personalfinance.data.EventTimeParser
import com.relos.personalfinance.data.ProviderKey
import com.relos.personalfinance.data.RefundLinkRow
import com.relos.personalfinance.data.SummaryMode
import com.relos.personalfinance.data.TransactionSummaryCalculator
import com.relos.personalfinance.data.TransactionSummaryRow
import com.relos.personalfinance.data.categoryLabelOf
import java.math.BigDecimal

/**
 * 清洗去重后的标准化 CSV 导出器（纯函数，UTF-8 with BOM，Excel/Numbers 打开不乱码）。
 *
 * 输入使用去影子后的规范账本行，结合同一套 [TransactionSummaryCalculator] 口径标明
 * 每笔在个人收支中的实际计入净额、规范商户（合并别名）、分类（含拆分明细）与归类状态。
 */
object LedgerCsvExporter {
    private val PROVIDER_LABELS: Map<String, String> = ProviderKey.entries.associate { it.name to it.label }

    private const val HEADER =
        "日期,原始时间,收支方向,原始金额,个人收支净额,币种,统计状态,分类,规范商户,原始商户,商品说明,平台,支付方式,交易类型,账单状态,备注,原始订单号"

    fun exportCsv(
        rows: List<TransactionSummaryRow>,
        refunds: List<RefundLinkRow> = emptyList(),
        splitsByEvent: Map<String, List<EventAmountSplitEntity>> = emptyMap(),
        merchantAliases: Map<String, String> = emptyMap(),
        customCategories: List<CustomCategory> = emptyList(),
        excludeSelfTransfers: Boolean = true,
    ): String {
        val includedNetByEvent = HashMap<String, Pair<BigDecimal, BigDecimal>>(rows.size)
        val selfExcludedIds = HashSet<String>()

        TransactionSummaryCalculator.calculateInternal(
            rows = rows,
            excludeSelfTransfers = excludeSelfTransfers,
            refunds = refunds,
            mode = SummaryMode.PERSONAL,
            onExcludedSelfTransfer = { row, _ -> selfExcludedIds.add(row.eventId) },
            onIncluded = { row, _, income, expense ->
                includedNetByEvent[row.eventId] = income to expense
            },
        )

        val refundSecondaryIds = refunds.map { it.secondaryEventId }.toSet()
        val hasAliases = merchantAliases.isNotEmpty()
        val sortedRows = rows.sortedWith(
            compareByDescending<TransactionSummaryRow> {
                EventTimeParser.parse(it.occurredAtText)?.date?.toString().orEmpty()
            }.thenByDescending { it.occurredAtText }.thenBy { it.eventId },
        )

        val sb = StringBuilder(rows.size * 120 + 256)
        // UTF-8 BOM：让 Windows Excel 双击打开直接识别中文编码。
        sb.append('\uFEFF').append(HEADER).append("\r\n")

        for (row in sortedRows) {
            val isoDate = EventTimeParser.parse(row.occurredAtText)?.date?.toString().orEmpty()
            val netPair = includedNetByEvent[row.eventId]
            val statusLabel = when {
                netPair != null -> "计入个人收支"
                row.eventId in selfExcludedIds -> "本人互转（已排除）"
                row.eventId in refundSecondaryIds -> "已抵扣退款"
                row.validityDecision == "INVALID" -> "无效交易"
                row.duplicateSourceCanonicalId != null -> "重复来源"
                else -> "本金划转或待核对"
            }
            val netAmountText = if (netPair != null) {
                val (inc, exp) = netPair
                when {
                    inc.signum() > 0 -> TransactionSummaryCalculator.formatDecimal(inc)
                    exp.signum() > 0 -> "-" + TransactionSummaryCalculator.formatDecimal(exp)
                    else -> "0.00"
                }
            } else {
                "0.00"
            }
            val directionLabel = when (row.direction) {
                "IN" -> "收入"
                "OUT" -> "支出"
                else -> "未知"
            }
            val splitParts = splitsByEvent[row.eventId]?.let { AmountSplitRules.validParts(row.amountDecimal, it) }
            val categoryText = if (!splitParts.isNullOrEmpty()) {
                splitParts.joinToString(" / ") { part ->
                    "${categoryLabelOf(part.categoryId, customCategories)}:${TransactionSummaryCalculator.formatDecimal(part.amount)}"
                }
            } else {
                categoryLabelOf(row.effectiveCategory, customCategories)
            }
            val rawMerchant = row.merchant.trim()
            val canonicalMerchant = if (hasAliases) merchantAliases[rawMerchant.lowercase()] ?: rawMerchant else rawMerchant
            val providerLabel = PROVIDER_LABELS[row.providerId] ?: row.providerId

            val columns = listOf(
                isoDate,
                row.occurredAtText,
                directionLabel,
                row.amountDecimal,
                netAmountText,
                row.currency.trim(),
                statusLabel,
                categoryText,
                canonicalMerchant,
                rawMerchant,
                row.product,
                providerLabel,
                row.paymentMethod,
                row.transactionType,
                row.status,
                row.note,
                row.nativeId.orEmpty(),
            )
            for (i in columns.indices) {
                if (i > 0) sb.append(',')
                sb.append(csvEscape(columns[i]))
            }
            sb.append("\r\n")
        }
        return sb.toString()
    }

    private fun csvEscape(raw: String): String {
        val cleaned = raw.replace('\r', ' ').replace('\n', ' ')
        // 防止表格软件把 `=`, `+`, `-`, `@` 开头的备注/商户名误解析为公式（保留纯负号数字除外）。
        val formulaSafe = if (cleaned.isNotEmpty() && cleaned[0] in charArrayOf('=', '+', '@', '\t')) {
            "'$cleaned"
        } else {
            cleaned
        }
        return if (formulaSafe.any { it == ',' || it == '"' }) {
            "\"${formulaSafe.replace("\"", "\"\"")}\""
        } else {
            formulaSafe
        }
    }
}
