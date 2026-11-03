package com.relos.personalfinance.data

/**
 * 默认账本口径（v0.13.20）。
 *
 * 用户给的标准只有一句：
 *
 * > **理论上所有的外部系统都是要算支出的；花呗的记录会在支付宝里出现，所以不算。**
 *
 * 这句话的判据不是「叫不叫还款」，而是**这笔消费有没有在别的账单里出现过**：
 *
 * - 花呗的消费明细就在支付宝账单里 —— 下单时已经算过一次支出，
 *   之后的「花呗还款」只是把钱还进支付宝，**再算一次就是重复**，所以不记支出。
 * - 京东白条、抖音月付同理：消费明细都在各自 App 里、导不进来，
 *   但如果你把这些 App 的账单也导进来，还款就会被重复计算。
 * - **美团月付不一样：它的消费明细不在支付宝账单里**（支付宝里只有那笔还款），
 *   所以这笔记账里出现的第一条相关记录就是还款 —— 它必须是支出，
 *   否则这笔消费在账本里彻底消失。用户明确纠正过这一点：
 *   「美团月付还款就是支出啊，美团又不在我们系统里。」
 *
 * 于是四条可以写进代码、可以用测试钉死的规则：
 *
 * 1. **外部系统的消费 = 支出。** 只要钱是从你的账户付给外部（商户/平台/服务商），
 *    就计入支出，不因为账单状态写成「交易关闭」「未知」而消失。
 *    —— 状态未知（银行账单没有状态列）不是「没成交」，见 [StatementFlowEligibility]。
 *
 * 2. **同一笔钱只算一次。** 消费明细已经导进来的额度类账户（花呗 / 白条 / 抖音月付），
 *    还款是重复记录，默认按 [AutoRuleAction.SELF_TRANSFER] 排除；
 *    明细导不进来的（美团月付），还款就是这笔消费唯一的出口，**按支出保留**。
 *
 * 3. **账户之间搬钱不算收支。** 朝朝宝转入/转出、基金申购赎回、余额宝转入/转出、
 *    信用卡还款、还自己的另一张卡 —— 都是本金在账户之间移动。
 *
 * 4. **收益是收入。** 余额宝/基金/理财的收益、分红、利息 —— 这是真的多出来的钱。
 *
 * 这张表是**默认值**，不是硬编码：所有规则都能在「设置 → 自动分类规则」里改、删、加，
 * 也可以一键恢复成这份默认。
 */
object DefaultLedgerRules {
    /**
     * 第 1 条：外部系统的消费算支出。
     *
     * 这条不靠规则实现 —— 默认所有 `OUT` 方向的真实消费都是支出。
     * 这里列出的只是**平台名**，用于识别「这笔钱是付给外部系统的」，
     * 以及给消费记录一个可读的分类建议。
     */
    val externalSystemKeywords: List<String> = listOf(
        "支付宝", "微信", "美团", "京东", "拼多多", "淘宝", "天猫", "抖音", "快手",
        "携程", "饿了么", "滴滴", "12306", "中国移动", "中国联通", "中国电信",
    )

    /**
     * 界面上直接展示的口径列表（设置 → 账本口径）。
     *
     * 保留在代码里是为了让「界面说的」和「代码做的」出自同一处，
     * 不会出现文档说一套、程序做另一套。
     */
    val summaryLines: List<String> = listOf(
        "1. 付给外部系统的钱（外卖、打车、网购、话费…）都算支出。",
        "2. 花呗 / 京东白条 / 抖音月付的还款不算支出 —— 它们的消费明细也在账单里，已经算过一次。",
        "3. 美团月付的还款算支出 —— 美团的消费明细不在这些账单里，还款就是这笔钱唯一的出口。",
        "4. 自己账户之间搬钱（信用卡还款、余额宝转入转出、基金申购赎回、朝朝宝）不算收支。",
        "5. 收益、分红、利息算收入。",
        "6. 状态是「交易关闭」但确实付过款的记录仍然保留，只有匹配到全额退款才折成净额。",
    )

    /**
     * 第 2、3 条：还款 / 账户之间搬钱 —— 默认按本人互转，不计收支。
     *
     * 注意这张表里**没有美团月付还款**：美团的消费明细不在支付宝账单里，
     * 还款就是那笔消费唯一能被记账的机会，必须按支出保留（见文件头第 2 条）。
     *
     * 每条都能在规则页单独关掉。关掉之后这些记录会按原始方向计入：
     * 「还款」变回支出，「转入」变回收入 —— 也就是「花呗还款也算一笔支出」那种口径。
     */
    val selfTransferRules: List<AutoRule> = listOf(
        // —— 信用账还款：消费时已经记过支出，还款只是还债 ——
        AutoRule(
            id = "self-huabei-repay",
            pattern = "花呗.{0,16}还款|还款.{0,16}花呗|hb.{0,8}repay",
            matchType = AutoRuleMatchType.REGEX,
            action = AutoRuleAction.SELF_TRANSFER,
            description = "花呗还款：额度消费时已记支出，还款不再算支出",
        ),
        AutoRule(
            id = "self-credit-card-repay",
            pattern = "信用卡.{0,16}还款|还款.{0,16}信用卡|还信用卡|信用卡还款",
            matchType = AutoRuleMatchType.REGEX,
            action = AutoRuleAction.SELF_TRANSFER,
            description = "信用卡还款：账户之间搬钱，不是新支出",
        ),
        AutoRule(
            id = "self-jd-baitiao-repay",
            pattern = "白条.{0,16}还款|还款.{0,16}白条|京东.{0,8}白条",
            matchType = AutoRuleMatchType.REGEX,
            action = AutoRuleAction.SELF_TRANSFER,
            description = "京东白条还款：白条消费已记支出，还款不再算支出",
        ),
        AutoRule(
            id = "self-douyin-monthly-repay",
            // v0.14.0：只认抖音自己的月付/放心借。**美团月付还款是支出**（用户口径：
            // 美团消费明细不在账单里，还款是唯一能记账的地方），不能被这条规则吃掉，
            // 所以这里刻意不写裸「月付」。
            pattern = "抖音.{0,8}(月付|放心借).{0,8}还款|(月付|放心借).{0,8}还款.{0,8}抖音|放心借.{0,8}还款",
            matchType = AutoRuleMatchType.REGEX,
            action = AutoRuleAction.SELF_TRANSFER,
            description = "抖音月付/放心借还款：消费已记支出，还款不再算支出",
        ),
        AutoRule(
            id = "self-jiebei-repay",
            pattern = "借呗.{0,16}还款|还款.{0,16}借呗",
            matchType = AutoRuleMatchType.REGEX,
            action = AutoRuleAction.SELF_TRANSFER,
            description = "借呗还款：借来的钱不是收入，还回去也不是支出",
        ),

        // —— 账户之间搬钱 ——
        AutoRule(
            id = "self-chaochao",
            pattern = "(朝朝宝.*(转入|转出)|(转入|转出).*朝朝宝)(?!.*(手续费|收益|利息))",
            matchType = AutoRuleMatchType.REGEX,
            action = AutoRuleAction.SELF_TRANSFER,
            description = "朝朝宝转入/转出：自己的钱在自己账户之间移动",
        ),
        AutoRule(
            id = "self-yuebao-transfer",
            pattern = "(余额宝.{0,8}(转入|转出|充值|提现)|(转入|转出|充值|提现).{0,8}余额宝)(?!.*(收益|利息|分红))",
            matchType = AutoRuleMatchType.REGEX,
            action = AutoRuleAction.SELF_TRANSFER,
            description = "余额宝转入/转出：自己的钱在自己账户之间移动",
        ),
        AutoRule(
            id = "self-fund-action",
            pattern = "基金",
            matchType = AutoRuleMatchType.CONTAINS,
            field = AutoRuleField.ANY,
            action = AutoRuleAction.SELF_TRANSFER,
            description = "基金本金动作由本地识别器进一步判断（申购/赎回是搬钱，收益是收入）",
        ),
    )

    /**
     * 第 4 条：收益 / 分红 / 利息是收入。
     *
     * 方向设为「全部收支」：平台经常把收益导出成 OUT 或 UNKNOWN，
     * 收益语义本身足够明确，可以纠正方向。
     */
    val incomeRules: List<AutoRule> = listOf(
        AutoRule(
            id = "income-yuebao",
            pattern = "余额宝.{0,32}(收益发放|收益到账|收益入账|收益派发|收益|利息)",
            matchType = AutoRuleMatchType.REGEX,
            action = AutoRuleAction.INCOME,
            direction = AutoRuleDirection.ANY,
            description = "余额宝收益发放/到账：始终记为收入，可纠正账单错误方向",
        ),
        AutoRule(
            id = "income-fund",
            pattern = "(分红|派息|收益发放|收益到账|收益入账|理财收益|利息发放|利息到账)",
            matchType = AutoRuleMatchType.REGEX,
            action = AutoRuleAction.INCOME,
            direction = AutoRuleDirection.ANY,
            description = "基金/理财收益与本金划转分开：收益是收入，本金是搬钱",
        ),
    )

    /**
     * 完整默认规则表（顺序即匹配优先级）。
     *
     * 先判收入（收益必须能纠正方向），再判本人互转，最后才是普通支出。
     */
    val all: List<AutoRule> = incomeRules + selfTransferRules

    /**
     * 已经被 [all] 取代、但老版本存进手机里的规则 id。
     *
     * - `expense-meituan-repay`：旧版把「美团月付还款」**强制记成支出**。按现在的口径它
     *   本来就该是支出，所以这条规则没有存在必要（支出是默认结果，不需要规则指定）；
     *   留着它反而会让用户没法把它改成别的口径。丢掉。
     * - `self-meituan-repay`：v0.13.19 曾把美团还款错记成本人互转，v0.13.20 已纠正
     *   （美团的消费明细不在支付宝账单里，还款就是这笔消费唯一的出口）。丢掉。
     */
    val retiredRuleIds: Set<String> = setOf("expense-meituan-repay", "self-meituan-repay")

    /** 当前默认规则表的版本号；每次改动 [all] 的语义都要 +1，并写进 [versionHistory]。 */
    const val CURRENT_RULE_VERSION: Int = 2

    /**
     * 历史默认模板（v0.14 / 规格 §3.2「必须引入规则版本迁移」）。
     *
     * 为什么要它：`AutoRuleRegistry` 会把规则整表持久化到 SharedPreferences，**光改 Kotlin
     * 默认表不会更新手机里已存的同 ID 旧正则**。只靠「当前默认值比较」又分不清
     * 「用户没动过」和「用户动过但这版默认值恰好也长这样」—— 所以把**每一版**默认形态
     * 都记下来：只有当存储的规则**逐字等于某个历史默认模板**时，才认定它是自动生成、
     * 可以安全升级；只要不相等就视为用户编辑过，原样保留并在界面上提示可能冲突。
     */
    val versionHistory: Map<String, List<AutoRule>> = mapOf(
        "self-credit-card-repay" to listOf(
            // v1（≤0.13.x）：孤立「信用借还」也在正则里 —— 它是支付宝的**大类名称**，
            // 不是「这笔钱是信用卡还款」的证据。真实的美团 ¥2,596.52 取消单就因此被误判成本人互转。
            AutoRule(
                id = "self-credit-card-repay",
                pattern = "信用卡.{0,16}还款|还款.{0,16}信用卡|还信用卡|信用卡还款|信用借还",
                matchType = AutoRuleMatchType.REGEX,
                action = AutoRuleAction.SELF_TRANSFER,
                description = "信用卡还款：账户之间搬钱，不是新支出",
            ),
        ),
    )

    /**
     * 把老版本存下来的规则表与当前默认表合并（v0.13.19；v0.14 起带版本迁移）。
     *
     * 用户手机上已经存着一份旧规则（老版本只有 6 条），如果不合并，新加的
     * 「花呗还款 / 借呗还款」这些默认规则对老用户**永远不会生效**。
     *
     * 合并规则：
     * - 与默认表同 id 的 → 默认保留用户那份（他可能改过模式或表达式）；
     *   **但**如果它逐字等于某个历史默认模板（[versionHistory]），说明没人动过，
     *   直接升级成当前默认值（这就是「规则版本迁移」）；
     * - 默认表里有、用户表里没有的 → 追加（这就是本次口径升级要补进来的规则）；
     * - 用户自己新建的（id 不在默认表里）→ 原样保留，追加在后面；
     * - [retiredRuleIds] 里的旧默认规则 → 丢弃（用户自己改过表达式的不丢，见下）。
     *
     * @return 合并后的规则表；需要提示用户的冲突见 [migrateVersioned] 的 `conflicts`。
     */
    fun merge(stored: List<AutoRule>): List<AutoRule> = migrateVersioned(stored).rules

    /**
     * [merge] 的完整结果：合并后的表 + 被安全升级的旧默认规则 + 因为「被用户改过」
     * 而没有升级的规则（界面上要提示「可能仍按旧口径」）。
     */
    fun migrateVersioned(stored: List<AutoRule>): RuleMigration {
        val defaults = all.associateBy { it.id }
        val kept = mutableListOf<AutoRule>()
        val upgraded = mutableListOf<AutoRule>()
        val conflicts = mutableListOf<AutoRule>()
        stored.forEach { rule ->
            val default = defaults[rule.id]
            when {
                // 用户改过的退休规则：仍尊重用户，原样保留。
                default == null && rule.id in retiredRuleIds && rule != retiredTemplate(rule.id) -> kept += rule
                // 没改过的退休规则：属于旧口径，丢掉。
                default == null && rule.id in retiredRuleIds -> Unit
                // 系统生成的旧默认模板：安全升级到当前默认值（沿用用户的开关与字段选择）。
                default != null && isHistoricalTemplate(rule.id, rule) && rule != default -> {
                    kept += default.copy(enabled = rule.enabled, field = rule.field)
                    upgraded += rule
                }
                // 与当前默认同 id 但内容不同：用户编辑过，保留并提示可能冲突（禁止静默重写）。
                default != null && rule != default -> {
                    kept += rule
                    conflicts += rule
                }
                else -> kept += rule
            }
        }
        val keptIds = kept.map { it.id }.toSet()
        val missingDefaults = all.filter { it.id !in keptIds }
        return RuleMigration(kept + missingDefaults, upgraded, conflicts)
    }

    /** 某个 id 的规则是否**逐字等于**某个历史默认模板（= 系统生成、用户没动过）。 */
    private fun isHistoricalTemplate(id: String, rule: AutoRule): Boolean =
        versionHistory[id]?.any { it == rule } == true

    /** 当前默认表里的 id。 */
    private val currentDefaultIds: Set<String> get() = all.map { it.id }.toSet()

    /** [migrateVersioned] 的结果：合并后的表、被安全升级的旧默认、保留但可能冲突的用户编辑。 */
    data class RuleMigration(
        val rules: List<AutoRule>,
        val upgraded: List<AutoRule> = emptyList(),
        val conflicts: List<AutoRule> = emptyList(),
    )

    /** 退休规则在旧版本里的默认形态；存的就是这个说明它没被用户改过。 */
    private fun retiredTemplate(id: String): AutoRule? = when (id) {
        "expense-meituan-repay" -> AutoRule(
            id = "expense-meituan-repay",
            pattern = "美团.{0,8}(还款|月付)",
            matchType = AutoRuleMatchType.REGEX,
            action = AutoRuleAction.EXPENSE,
            description = "美团月付还款按支出计入",
        )
        "self-meituan-repay" -> AutoRule(
            id = "self-meituan-repay",
            pattern = "美团.{0,16}(还款|月付)|(还款|月付).{0,16}美团|美团月付",
            matchType = AutoRuleMatchType.REGEX,
            action = AutoRuleAction.SELF_TRANSFER,
            description = "美团月付还款：月付消费已记支出，还款不再算支出",
        )
        else -> null
    }
}
