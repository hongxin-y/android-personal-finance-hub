package com.relos.personalfinance.data

import java.math.BigDecimal
import java.math.RoundingMode

/** 一条已保存的有效拆分项在统计中的精确金额。 */
data class AmountSplitPart(
    val categoryId: String,
    val amount: BigDecimal,
    val note: String = "",
)

/** 订单金额拆分的纯校验与投影规则。 */
object AmountSplitRules {
    /**
     * 按原拆分比例把实际入账金额（例如部分退款后的净额）分配到各分类。
     * 结果固定保留两位小数，舍入残差按 position 顺序归到最后一项，保证确定性且金额守恒。
     */
    fun allocate(total: BigDecimal, parts: List<AmountSplitPart>): List<AmountSplitPart> {
        if (parts.isEmpty()) return emptyList()
        val target = total.setScale(2, RoundingMode.HALF_UP)
        val source = parts.fold(BigDecimal.ZERO) { acc, part -> acc.add(part.amount) }
        if (source.signum() <= 0) return parts
        val allocated = parts.map { part ->
            part.copy(amount = part.amount.multiply(target).divide(source, 2, RoundingMode.HALF_UP))
        }.toMutableList()
        val residual = target.subtract(allocated.fold(BigDecimal.ZERO) { acc, part -> acc.add(part.amount) })
        if (residual.signum() != 0) {
            val last = allocated.lastIndex
            allocated[last] = allocated[last].copy(amount = allocated[last].amount.add(residual))
        }
        return allocated
    }
    /**
     * 返回 null 表示有效；空列表表示恢复整笔，也视为有效。
     * 金额比较使用 BigDecimal，不能用 Double/Float 或 SQLite REAL。
     */
    fun validate(totalDecimal: String, splits: List<EventAmountSplitEntity>): String? {
        if (splits.isEmpty()) return null
        val total = parse(totalDecimal) ?: return "原订单金额无法解析"
        if (total.signum() <= 0) return "原订单金额必须大于 0"
        var sum = BigDecimal.ZERO
        val categoryIds = HashSet<String>()
        splits.forEachIndexed { index, split ->
            if (split.categoryId.isBlank()) return "第 ${index + 1} 项未选择分类"
            if (!categoryIds.add(split.categoryId.trim())) return "第 ${index + 1} 项分类重复"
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

    /** 币种精度：日元/韩元无小数，其余按两位（审计 D-10「币种精度规则」）。 */
    fun minorUnits(currency: String): Int = when (currency.trim().uppercase()) {
        "JPY", "KRW", "VND", "CLP" -> 0
        else -> 2
    }

    /**
     * 就地校验用户正在输入的拆分金额（审计 D-10）：不再用字符过滤假装合法，
     * 而是保留用户输入并给出明确原因，让 caller 在行内展示。
     * 返回 null 表示当前输入可用。
     */
    fun inputError(text: String, currency: String = "CNY"): String? {
        val trimmed = text.trim()
        if (trimmed.isEmpty()) return null
        if (trimmed.count { it == '.' } > 1) return "只能有一个小数点"
        if (trimmed.any { !it.isDigit() && it != '.' }) return "只能输入数字与小数点"
        if (trimmed == ".") return "请输入完整金额"
        val value = parse(trimmed) ?: return "金额格式无法识别"
        if (value.signum() <= 0) return "金额需大于 0"
        if (value.scale() > minorUnits(currency)) return "该币种最多 ${minorUnits(currency)} 位小数"
        return null
    }

    /**
     * 输入整形：只做「不改变语义」的规范化（去掉多余前导 0、限制整数位长度），
     * 合法性交给 [inputError] 判断。
     */
    fun normalizeInput(text: String, currency: String = "CNY", maxIntegerDigits: Int = 12): String {
        val allowed = text.filter { it.isDigit() || it == '.' }
        if (allowed.isEmpty()) return ""
        val firstDot = allowed.indexOf('.')
        if (firstDot < 0) return allowed.take(maxIntegerDigits)
        val integer = allowed.substring(0, firstDot).take(maxIntegerDigits)
        val fraction = allowed.substring(firstDot + 1).filter { it.isDigit() }.take(minorUnits(currency))
        return "$integer.$fraction"
    }

    fun format(value: BigDecimal): String =
        if (value.scale() < 2) value.setScale(2).toPlainString() else value.toPlainString()

}
