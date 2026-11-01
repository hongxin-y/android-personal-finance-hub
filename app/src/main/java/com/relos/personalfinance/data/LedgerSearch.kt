package com.relos.personalfinance.data

/**
 * 账本搜索词的归一化（账单页 / 汇总 / 笔数共用同一份实现）。
 *
 * v0.13.18：SQL 侧的搜索条件本来就是 `instr(lower(拼接字段), lower(:search))` 的子串匹配，
 * 拼接字段里**已经包含** `amountDecimal`、`status`、`eventType`、`nativeId`（见
 * `LedgerSql.LEDGER_EVENT_FILTER`），所以「按金额搜」在数据层一直可用。真正让用户搜不到的
 * 是**输入形态**：手机输入法敲出来的 `¥6.22`、`￥6.22`、`6.22元`、`6,22` 与列里存的
 * `6.22` 不是子串关系，`instr` 自然匹配不上。
 *
 * 这里只做「让金额输入落回列里的写法」这一件事，不做模糊/四舍五入：
 *
 * - 去掉货币符号 `¥ ￥ $ ＄` 和「元」；
 * - 全角数字、全角小数点、全角负号归一成半角；
 * - 千分位逗号去掉（`1,896.68` → `1896.68`）；
 * - 结尾多余的小数零去掉（`6.220` → `6.22`）、`.00` 后缀去掉（`996.00` → `996`）。
 *
 * 非金额输入（商户名、备注、订单号）**原样返回**，只做 trim —— 否则会把商户名里的
 * 数字或符号改坏。
 */
object LedgerSearch {
    private val CURRENCY_CHARS = charArrayOf('¥', '￥', '$', '＄')

    /** 是否像「一个金额」（用于界面上选择更贴切的空结果文案）。 */
    fun looksLikeAmount(search: String): Boolean {
        val text = normalize(search)
        if (text.isEmpty()) return false
        return AMOUNT_LIKE.matches(text)
    }

    fun normalize(search: String): String {
        val raw = search.trim()
        if (raw.isEmpty()) return ""
        // 全角 → 半角：数字、小数点、负号、逗号。
        val wide = raw.map { ch ->
            when (ch) {
                in '０'..'９' -> '0' + (ch - '０')
                '．' -> '.'
                '，' -> ','
                '－', '−', '—' -> '-'
                else -> ch
            }
        }.joinToString("")
        val stripped = buildString {
            wide.forEach { ch -> if (ch !in CURRENCY_CHARS) append(ch) }
        }.removeSuffix("元").trim()
        // 只有整体像金额时才做千分位与小数尾零处理，避免破坏订单号一类的纯数字串。
        if (!AMOUNT_WITH_SEPARATORS.matches(stripped)) return stripped.ifEmpty { raw }
        var amount = stripped.replace(",", "")
        if (amount.contains('.')) {
            amount = amount.trimEnd('0').trimEnd('.')
        }
        // `996.00` 归一成 `996` 后，用户也可能是想搜 `996.00`；
        // SQL 里 `amountDecimal` 存的是 `996.00`，两个方向都要能命中，
        // 因此这里再补一层：只保留整数部分时也能匹配（子串匹配天然成立）。
        return amount.ifEmpty { stripped }
    }

    private val AMOUNT_LIKE = Regex("^[+-]?\\d+(\\.\\d+)?$")

    private val AMOUNT_WITH_SEPARATORS = Regex("^[+-]?\\d{1,3}(,\\d{3})*(\\.\\d+)?$|^[+-]?\\d+(\\.\\d+)?$")
}
