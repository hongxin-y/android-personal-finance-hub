package com.relos.personalfinance.data

/** 用户可编辑的本地自动识别规则。 */
enum class AutoRuleField(val label: String) {
    ANY("全部字段"),
    MERCHANT("交易对方"),
    PRODUCT("商品说明"),
    TRANSACTION_TYPE("交易类型/摘要"),
    NOTE("备注/用途"),
    SOURCE_CATEGORY("账单分类"),
    PAYMENT_METHOD("支付方式"),
}

enum class AutoRuleMatchType(val label: String) {
    CONTAINS("包含"),
    PREFIX("开头匹配"),
    EXACT("完全匹配"),
    REGEX("正则表达式"),
}

enum class AutoRuleAction(val label: String) {
    SELF_TRANSFER("本人互转"),
    INCOME("收入"),
    EXPENSE("支出"),
}

/** 规则只在指定收支方向生效；全部方向适合本人互转语义。 */
enum class AutoRuleDirection(val label: String) {
    ANY("全部收支"),
    IN("收入方向"),
    OUT("支出方向"),
}

data class AutoRule(
    val id: String,
    val enabled: Boolean = true,
    val field: AutoRuleField = AutoRuleField.ANY,
    val matchType: AutoRuleMatchType = AutoRuleMatchType.CONTAINS,
    val pattern: String,
    val action: AutoRuleAction,
    val direction: AutoRuleDirection = AutoRuleDirection.ANY,
    val description: String = "",
)

/** 默认规则模板；用户保存后可在规则页修改或恢复。 */
object AutoRuleDefaults {
    val rules: List<AutoRule> = listOf(
        AutoRule("income-yuebao", pattern = "余额宝收益发放|余额宝收益到账|余额宝收益入账|余额宝收益|余额宝利息", matchType = AutoRuleMatchType.REGEX, action = AutoRuleAction.INCOME, direction = AutoRuleDirection.IN, description = "收入方向：余额宝收益只能进入收入，不能标记本人互转"),
        AutoRule("income-fund", pattern = "基金分红|基金派息|理财收益", matchType = AutoRuleMatchType.REGEX, action = AutoRuleAction.INCOME, direction = AutoRuleDirection.IN, description = "收入方向：基金/理财收益与本金划转分开"),
        AutoRule("self-chaochao", pattern = "(朝朝宝.*(转入|转出)|(转入|转出).*朝朝宝)(?!.*(手续费|收益|利息))", matchType = AutoRuleMatchType.REGEX, action = AutoRuleAction.SELF_TRANSFER, description = "朝朝宝转入/转出"),
        AutoRule("self-fund-action", pattern = "基金", matchType = AutoRuleMatchType.CONTAINS, field = AutoRuleField.ANY, action = AutoRuleAction.SELF_TRANSFER, description = "基金本金动作由本地识别器进一步判断"),
    )
}

/** 进程内规则快照；由 ViewModel 从 SharedPreferences 加载并在编辑后更新。 */
object AutoRuleRegistry {
    @Volatile var rules: List<AutoRule> = AutoRuleDefaults.rules
    @Volatile var useBuiltInFallback: Boolean = true

    fun replace(value: List<AutoRule>, useFallback: Boolean = true) {
        rules = value
        useBuiltInFallback = useFallback
    }

    fun match(action: AutoRuleAction, fields: RuleFields, direction: String? = null): AutoRule? =
        rules.firstOrNull { it.enabled && it.action == action && it.matches(fields, direction) }
}

data class RuleFields(
    val merchant: String = "",
    val product: String = "",
    val note: String = "",
    val transactionType: String = "",
    val sourceCategory: String = "",
    val paymentMethod: String = "",
) {
    fun value(field: AutoRuleField): String = when (field) {
        AutoRuleField.ANY -> listOf(merchant, product, note, transactionType, sourceCategory, paymentMethod).joinToString(" ")
        AutoRuleField.MERCHANT -> merchant
        AutoRuleField.PRODUCT -> product
        AutoRuleField.TRANSACTION_TYPE -> transactionType
        AutoRuleField.NOTE -> note
        AutoRuleField.SOURCE_CATEGORY -> sourceCategory
        AutoRuleField.PAYMENT_METHOD -> paymentMethod
    }.trim()
}

private fun AutoRule.matches(fields: RuleFields, eventDirection: String? = null): Boolean {
    if (eventDirection != null && direction != AutoRuleDirection.ANY && direction.name != eventDirection) return false
    val text = fields.value(field)
    if (pattern.isBlank() || text.isBlank()) return false
    return when (matchType) {
        AutoRuleMatchType.CONTAINS -> text.contains(pattern, ignoreCase = true)
        AutoRuleMatchType.PREFIX -> text.startsWith(pattern, ignoreCase = true)
        AutoRuleMatchType.EXACT -> text.equals(pattern, ignoreCase = true)
        AutoRuleMatchType.REGEX -> runCatching { Regex(pattern, RegexOption.IGNORE_CASE).containsMatchIn(text) }.getOrDefault(false)
    }
}
