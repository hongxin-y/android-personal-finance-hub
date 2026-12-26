package com.relos.personalfinance.sync

/**
 * 从剪贴板文本中保守提取微信/支付宝账单 6 位数字解压码（纯函数、不记录原文）。
 *
 * 规则：
 * 1. 整段剪贴板（去空白后）恰好是 6 位数字 → 直接返回；
 * 2. 短文本中在「解压码 / 解压密码 / 密码 / 提取码 / password / code」附近出现独立 6 位数字 → 返回该 6 位数字；
 * 3. 其它长文本、手机号、订单号等一律返回 null，避免误填无关数字。
 */
object ZipUnlockCodeExtractor {
    private val EXACT_SIX_DIGITS = Regex("^\\d{6}$")
    private val KEYWORD_SIX_DIGITS = Regex(
        "(?:解压密码|解压码|压缩包密码|提取码|密码|password|passcode|code)[\\s：:是为]*?(?<!\\d)(\\d{6})(?!\\d)",
        RegexOption.IGNORE_CASE,
    )

    fun extract(raw: CharSequence?): String? {
        val text = raw?.toString()?.trim().orEmpty()
        if (text.isEmpty() || text.length > 400) return null
        if (EXACT_SIX_DIGITS.matches(text)) return text
        return KEYWORD_SIX_DIGITS.find(text)?.groupValues?.getOrNull(1)
    }
}
