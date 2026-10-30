package com.relos.personalfinance.data

import java.math.BigDecimal

/** 一条已保存的有效拆分项在统计中的精确金额。 */
data class AmountSplitPart(
    val categoryId: String,
    val amount: BigDecimal,
    val note: String = "",
)

/** 订单金额拆分的纯校验与投影规则。 */
object AmountSplitRules {
    /**
     * 返回 null 表示有效；空列表表示恢复整笔，也视为有效。
     * 金额比较使用 BigDecimal，不能用 Double/Float 或 SQLite REAL。
     */
    fun validate(totalDecimal: String, splits: List<EventAmountSplitEntity>): String? {
        if (splits.isEmpty()) return null
        val total = parse(totalDecimal) ?: return "原订单金额无法解析"
        if (total.signum() <= 0) return "原订单金额必须大于 0"
        var sum = BigDecimal.ZERO
        splits.forEachIndexed { index, split ->
            if (split.categoryId.isBlank()) return "第 ${index + 1} 项未选择分类"
            val amount = parse(split.amountDecimal) ?: return "第 ${index + 1} 项金额无效"
            if (amount.signum() <= 0) return "第 ${index + 1} 项金额必须大于 0"
            if (split.position < 0) return "拆分顺序无效"
            sum = sum.add(amount)
        }
        return if (sum.compareTo(total) == 0) null else "拆分合计 ${format(sum)}，应为 ${format(total)}"
    }

    /** 只有完整且有效的拆分才返回项；否则返回 null，调用方应按原整笔处理。 */
    fun validParts(totalDecimal: String, splits: List<EventAmountSplitEntity>): List<AmountSplitPart>? {
        if (splits.isEmpty()) return null
        if (validate(totalDecimal, splits) != null) return null
        return splits.sortedBy { it.position }.map { split ->
            AmountSplitPart(split.categoryId, parse(split.amountDecimal)!!, split.note)
        }
    }

    fun parse(text: String): BigDecimal? = runCatching { BigDecimal(text.trim()) }.getOrNull()

    fun format(value: BigDecimal): String =
        if (value.scale() < 2) value.setScale(2).toPlainString() else value.toPlainString()
}
