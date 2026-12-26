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
    /**
     * v0.13.19：默认口径统一由 [DefaultLedgerRules] 定义（还款 = 本人互转、账户搬钱 = 本人互转、
     * 收益 = 收入）。这里只做转发，避免两份默认表互相漂移。
     */
    val rules: List<AutoRule> = DefaultLedgerRules.all
}

/** 进程内规则快照；由 ViewModel 从 SharedPreferences 加载并在编辑后更新。 */
object AutoRuleRegistry {
    /**
     * 精确按默认正则原文映射的必要字面量预筛（用户改动哪怕一个字符即自动退回完整正则）：
     * 任何能被对应正则匹配的文本在数学上必包含列表中的至少一个字面量，
     * 从而在 98% 以上的普通消费行上直接跳过 JVM Regex Matcher 分配与回溯。
     *
     * 必须声明在 [compiledSnapshot] 之前，确保对象初始化时立即可用。
     */
    private val KNOWN_REGEX_REQUIRED_ANY: Map<String, List<String>> = mapOf(
        "花呗.{0,16}还款|还款.{0,16}花呗|hb.{0,8}repay" to listOf("花呗", "hb"),
        "信用卡.{0,16}还款|还款.{0,16}信用卡|还信用卡|信用卡还款" to listOf("信用卡"),
        "白条.{0,16}还款|还款.{0,16}白条|京东.{0,8}白条" to listOf("白条"),
        "抖音.{0,8}(月付|放心借).{0,8}还款|(月付|放心借).{0,8}还款.{0,8}抖音|放心借.{0,8}还款" to listOf("还款"),
        "借呗.{0,16}还款|还款.{0,16}借呗" to listOf("借呗"),
        "(朝朝宝.*(转入|转出)|(转入|转出).*朝朝宝)(?!.*(手续费|收益|利息))" to listOf("朝朝宝"),
        "(余额宝.{0,8}(转入|转出|充值|提现)|(转入|转出|充值|提现).{0,8}余额宝)(?!.*(收益|利息|分红))" to listOf("余额宝"),
        "余额宝.{0,32}(收益发放|收益到账|收益入账|收益派发|收益|利息)" to listOf("余额宝"),
        "(分红|派息|收益发放|收益到账|收益入账|理财收益|利息发放|利息到账)" to listOf("分红", "派息", "收益", "利息"),
    )

    @Volatile private var compiledSnapshot: CompiledRuleSet = CompiledRuleSet.from(AutoRuleDefaults.rules)
    @Volatile var useBuiltInFallback: Boolean = true

    var rules: List<AutoRule>
        get() = compiledSnapshot.rules
        set(value) {
            compiledSnapshot = CompiledRuleSet.from(value)
        }

    fun replace(value: List<AutoRule>, useFallback: Boolean = true) {
        compiledSnapshot = CompiledRuleSet.from(value)
        useBuiltInFallback = useFallback
    }

    fun match(action: AutoRuleAction, fields: RuleFields, direction: String? = null): AutoRule? {
        val entries = compiledSnapshot.enabledByAction[action] ?: return null
        for (index in entries.indices) {
            val entry = entries[index]
            if (entry.matches(fields, direction)) return entry.rule
        }
        return null
    }

    private class CompiledRule(
        val rule: AutoRule,
        val compiledRegex: Regex?,
        val invalidRegex: Boolean,
        val requiredAnyLiteral: List<String>?,
    ) {
        fun matches(fields: RuleFields, eventDirection: String?): Boolean {
            if (eventDirection != null && rule.direction != AutoRuleDirection.ANY && rule.direction.name != eventDirection) {
                return false
            }
            if (rule.pattern.isBlank()) return false
            val text = fields.value(rule.field)
            if (text.isBlank()) return false
            return when (rule.matchType) {
                AutoRuleMatchType.CONTAINS -> text.contains(rule.pattern, ignoreCase = true)
                AutoRuleMatchType.PREFIX -> text.startsWith(rule.pattern, ignoreCase = true)
                AutoRuleMatchType.EXACT -> text.equals(rule.pattern, ignoreCase = true)
                AutoRuleMatchType.REGEX -> {
                    if (invalidRegex) return false
                    if (requiredAnyLiteral != null) {
                        var hit = false
                        for (i in requiredAnyLiteral.indices) {
                            if (text.contains(requiredAnyLiteral[i], ignoreCase = true)) {
                                hit = true
                                break
                            }
                        }
                        if (!hit) return false
                    }
                    compiledRegex?.containsMatchIn(text) == true
                }
            }
        }
    }

    private class CompiledRuleSet(
        val rules: List<AutoRule>,
        val enabledByAction: Map<AutoRuleAction, List<CompiledRule>>,
    ) {
        companion object {
            fun from(source: List<AutoRule>): CompiledRuleSet {
                val grouped = HashMap<AutoRuleAction, ArrayList<CompiledRule>>(4)
                for (rule in source) {
                    if (!rule.enabled || rule.pattern.isBlank()) continue
                    var regex: Regex? = null
                    var invalid = false
                    var requiredAny: List<String>? = null
                    if (rule.matchType == AutoRuleMatchType.REGEX) {
                        try {
                            regex = Regex(rule.pattern, RegexOption.IGNORE_CASE)
                            requiredAny = KNOWN_REGEX_REQUIRED_ANY[rule.pattern]
                        } catch (_: java.util.regex.PatternSyntaxException) {
                            invalid = true
                        }
                    }
                    grouped.getOrPut(rule.action) { ArrayList() }
                        .add(CompiledRule(rule, regex, invalid, requiredAny))
                }
                return CompiledRuleSet(source, grouped)
            }
        }
    }
}

data class RuleFields(
    val merchant: String = "",
    val product: String = "",
    val note: String = "",
    val transactionType: String = "",
    val sourceCategory: String = "",
    val paymentMethod: String = "",
) {
    private var cachedAny: String? = null
    private var cachedJoinedTrimmed: String? = null

    fun value(field: AutoRuleField): String = when (field) {
        AutoRuleField.ANY -> cachedAny ?: buildAny().also { cachedAny = it }
        AutoRuleField.MERCHANT -> merchant.trim()
        AutoRuleField.PRODUCT -> product.trim()
        AutoRuleField.TRANSACTION_TYPE -> transactionType.trim()
        AutoRuleField.NOTE -> note.trim()
        AutoRuleField.SOURCE_CATEGORY -> sourceCategory.trim()
        AutoRuleField.PAYMENT_METHOD -> paymentMethod.trim()
    }

    /** 与 `listOf(merchant, product, transactionType, note, sourceCategory, paymentMethod).joinToString(" ") { it.trim() }` 等价的缓存文本。 */
    internal fun joinedTrimmedForCapital(): String =
        cachedJoinedTrimmed ?: buildJoinedTrimmed().also { cachedJoinedTrimmed = it }

    private fun buildAny(): String {
        val sb = StringBuilder(
            merchant.length + product.length + note.length +
                transactionType.length + sourceCategory.length + paymentMethod.length + 5,
        )
        sb.append(merchant).append(' ')
            .append(product).append(' ')
            .append(note).append(' ')
            .append(transactionType).append(' ')
            .append(sourceCategory).append(' ')
            .append(paymentMethod)
        return sb.toString().trim()
    }

    private fun buildJoinedTrimmed(): String {
        val m = merchant.trim()
        val p = product.trim()
        val t = transactionType.trim()
        val n = note.trim()
        val s = sourceCategory.trim()
        val pm = paymentMethod.trim()
        val sb = StringBuilder(m.length + p.length + t.length + n.length + s.length + pm.length + 5)
        sb.append(m).append(' ')
            .append(p).append(' ')
            .append(t).append(' ')
            .append(n).append(' ')
            .append(s).append(' ')
            .append(pm)
        return sb.toString()
    }
}
