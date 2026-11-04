package com.relos.personalfinance.data

/**
 * 资金性质与统计规则的**可枚举元数据**（规格 §B3：引擎与界面共用同一份定义）。
 *
 * 为什么要有这一层：这些规则原先只以 `private val` 关键词数组的形式活在
 * [CapitalTransferRules] 里，用户只能读源码才能知道「信用/消费贷还款」到底匹配哪些词。
 * 现在把**定义**搬到本文件，[CapitalTransferRules] 只保留判定顺序（谁先谁后、何时短路），
 * 界面读同一份 [CapitalRuleCatalog]，因此**展示的关键词与执行的关键词不可能不一致**。
 *
 * 硬约束（与规格 §B3/§四一致）：
 * - 本文件只放**数据**，不放判定逻辑；判定顺序仍在 [CapitalTransferRules] 里，
 *   改动这里不会改变任何一笔交易的识别结果；
 * - [CapitalRuleCatalog.rules] 的**顺序即优先级**（1 = 最先匹配），引擎按同一顺序遍历；
 * - 含复合条件的规则用 [CapitalRuleSpec.conditions] 如实描述，不能简化成「关键词匹配」。
 */
enum class CapitalRuleField(val label: String) {
    TRANSACTION_TYPE("交易类型 / 银行摘要"),
    PRODUCT("商品说明 / 商品名称"),
    MERCHANT("交易对方 / 商户名"),
    STRUCTURED("交易类型 + 商品说明"),
    STRUCTURED_WITH_MERCHANT("交易类型 + 商品说明 + 交易对方"),
    COMBINATION("商品说明（本金产品）+ 交易类型（动作词）"),
}

/** 规则类别：决定「命中之后这笔钱被当成什么」。 */
enum class CapitalRuleCategory(val label: String) {
    CAPITAL("本金 / 账户间划转"),
    SELF_TRANSFER("本人账户互转（自动语义）"),
    GUARD("保护条件（费用 / 收益 / 补充说明）"),
}

enum class CapitalRuleSource(val label: String) {
    BUILT_IN("内置规则"),
    USER_CONFIG("用户配置"),
}

/**
 * 一条内置的资金性质规则。
 *
 * @param priority 匹配顺序（1 最先）；与 [CapitalRuleCatalog.rules] 的下标一致。
 * @param phrases 实际参与 `contains` 判断的关键词，**逐字**取自引擎使用的同一个列表。
 */
data class CapitalRuleSpec(
    val ruleId: String,
    val label: String,
    val category: CapitalRuleCategory,
    val phrases: List<String>,
    val fields: List<CapitalRuleField>,
    val conditions: String,
    val priority: Int,
    val source: CapitalRuleSource = CapitalRuleSource.BUILT_IN,
    val description: String,
    val personalExpenseEffect: String,
    val cashFlowEffect: String,
    val overrideable: Boolean = true,
    val overrideNote: String = "",
)

/** 保护条件：命中后**阻止**本金规则生效（这笔是真实费用/收入/未拆分说明）。 */
data class CapitalGuardSpec(
    val guardId: String,
    val label: String,
    val kind: CapitalGuardKind,
    val phrases: List<String>,
    val fields: List<CapitalRuleField>,
    val description: String,
    val effect: String,
)

enum class CapitalGuardKind { FEE, INCOME, UNSPLIT_WORDING, FUND_NAME }

/** 拆分字段规则：商品说明是本金产品、交易类型是动作词（如商品「余额宝」+ 摘要「转入」）。 */
data class CapitalSplitRuleSpec(
    val ruleId: String,
    val label: String,
    val products: List<String>,
    val actions: List<String>,
    val description: String,
    val personalExpenseEffect: String,
    val cashFlowEffect: String,
)

/** 一次诊断里命中的**规则**（不是保护条件）。 */
data class CapitalRuleHit(
    val ruleId: String,
    val label: String,
    val phrase: String,
    val field: CapitalRuleField,
    /** 实际命中的原始字段值（截断后用于界面展示）。 */
    val fieldValue: String,
    val priority: Int,
    val source: CapitalRuleSource,
)

/** 一次诊断里命中的**保护条件**（费用/收益/补充说明），它让本金规则不生效。 */
data class CapitalGuardHit(
    val guardId: String,
    val label: String,
    val phrase: String,
    val field: CapitalRuleField,
    val fieldValue: String,
)

/**
 * 资金性质识别的诊断结果。
 *
 * [reason] 与 [CapitalTransferRules.reasonForTransaction] 的返回值**逐字相同**
 * （两者由同一段判定产生），[hit] / [guard] 只是把「为什么」结构化出来供界面展示。
 */
data class CapitalDiagnosis(
    val hit: CapitalRuleHit? = null,
    val guard: CapitalGuardHit? = null,
    val reason: String? = null,
) {
    val isCapitalTransfer: Boolean get() = reason != null
}

/**
 * 内置规则目录：引擎与界面**唯一**的数据来源。
 *
 * 引擎侧由 [CapitalTransferRules] 引用；界面侧由 `CapitalRuleCatalogScreen` 只读展示。
 */
object CapitalRuleCatalog {

    /**
     * 「含收益 / 含手续费」这类**补充说明**：出现在结构化摘要里不代表独立的费用或收益条目。
     * 整体申赎（本金与收益/费用未拆分）仍按本金处理。
     */
    val UNSPLIT_AMOUNT_WORDING: Regex =
        Regex("(?:包含|含有|含)(?:收益|利息|手续费|费用)|本金(?:及|与|和|、)(?:收益|利息|费用)|本息(?:合计|总额)")

    /**
     * 基金/理财**产品名**里也会出现「红利」（如 `红利低波动ETF`），那不是收益条目；
     * 但「赎回本金及收益」「和手续费」这类**说明性**措辞是本金动作的注解。
     */
    val FUND_NAME_GUARD_WORDING: List<Regex> = listOf(
        Regex("(?:包含|含有|含|以及|及|和|与)(?:收益|利息|手续费|费用|红利|分红)"),
    )

    /** 明确费用措辞：出现在结构化摘要里就是真实支出。 */
    val FEE_WORDS: List<String> = listOf(
        "手续费", "申赎费", "申购费", "赎回费", "认购费", "销售服务费",
        "佣金", "服务费", "管理费", "托管费", "交易费", "转账费", "取现费",
        "费用", "工本费", "违约金",
    )

    /** 独立明确收益措辞：出现在结构化摘要里就是真实收入。 */
    val INCOME_WORDS: List<String> = listOf(
        "收益", "分红", "利息", "派息", "结息", "红利", "股息", "利得",
    )

    /** 产品名里的「红利」不算收益条目，因此收益保护用的是这份去掉「红利」的清单。 */
    val FUND_NAME_INCOME_WORDS: List<String> = INCOME_WORDS.filter { it != "红利" }

    /** 朝朝宝本人互转动作词（只认转入/转出；申赎仍按本金划转）。 */
    val SELF_TRANSFER_PHRASES: List<String> = listOf(
        "朝朝宝转入", "转入朝朝宝", "朝朝宝转出", "转出朝朝宝",
    )

    /** 拆分字段判定用的朝朝宝动作词。 */
    val SELF_TRANSFER_ACTIONS: List<String> = listOf("转入", "转出")

    /** 基金申购动作的连续写法。 */
    val PURCHASE_PHRASES: List<String> = listOf(
        "购买基金", "基金申购", "申购基金", "基金认购", "认购基金", "买入基金",
        "基金买入", "买入基金", "基金卖出", "卖出基金", "基金赎回", "赎回基金", "基金定投",
        "蚂蚁财富-买入", "蚂蚁财富-卖出", "蚂蚁财富-卖", "蚂蚁财富-买", "蚂蚁财富-赎回",
        "蚂蚁基金-买入", "蚂蚁基金-卖出", "蚂蚁基金-赎回",
    )

    /** 「基金」+ 动作词 的拆分写法。 */
    val PURCHASE_ACTIONS: List<String> = listOf(
        "购买", "申购", "认购", "买入", "定投", "赎回", "卖出", "卖", "买", "转换", "转入", "转出", "充值", "提现",
    )

    /** 明确的收益发放/入账措辞。 */
    val INCOME_CREDIT_PHRASES: List<String> = listOf(
        "收益发放", "收益到账", "收益入账", "收益派发", "利息发放", "利息到账",
        "余额宝收益", "余额宝利息", "基金分红", "基金派息", "理财收益",
    )

    /** 银证/黄金账户流水的摘要没有统一产品列，单独列出明确的本金动作。 */
    val INVESTMENT_TRANSFER_PHRASES: List<String> = listOf(
        "银证转账", "第三方存管", "黄金账户份额购买", "黄金账户份额卖出",
        "黄金账户购买", "黄金账户卖出", "余额宝转出到银行卡", "余额宝转入银行卡", "转出到银行卡",
    )

    /** 本金产品名（只在「商品说明」里出现时才参与拆分字段判定）。 */
    val PRODUCT_NAMES: List<String> = listOf(
        "朝朝宝", "余额宝", "零钱通", "基金", "理财", "证券", "存管", "黄金",
    )

    /** 本金动作词（单出现不构成本金）。 */
    val ACTION_WORDS: List<String> = listOf(
        "转入", "转出", "购买", "申购", "赎回", "认购", "买入", "卖出", "取出", "存入", "转存",
        "充值", "提现",
    )

    /**
     * 本金/账户间划转规则，**顺序即优先级**（引擎按同一顺序遍历，先命中先返回）。
     *
     * 每条都必须带**动作**词（转入/转出/申购/赎回/还款…），避免把产品名本身
     * （「朝朝宝」「余额宝」「基金」）当成本金：产品收益/分红/费用是真实收支，不能排除。
     */
    val rules: List<CapitalRuleSpec> = listOf(
        CapitalRuleSpec(
            ruleId = "capital-chaochaobao",
            label = "本金划转",
            category = CapitalRuleCategory.CAPITAL,
            phrases = listOf(
                "朝朝宝转入", "转入朝朝宝", "朝朝宝转出", "转出朝朝宝",
                "朝朝宝申购", "申购朝朝宝", "朝朝宝赎回", "赎回朝朝宝",
                "朝朝宝购买", "购买朝朝宝",
            ),
            fields = listOf(CapitalRuleField.STRUCTURED, CapitalRuleField.STRUCTURED_WITH_MERCHANT),
            conditions = "交易类型或商品说明里出现完整的「朝朝宝 + 动作」措辞；" +
                "不含独立费用/收益措辞（「含手续费」这类补充说明不改变性质）。",
            priority = 1,
            description = "朝朝宝是招商银行的活期理财账户，转入/转出只是钱在自己的两个账户之间移动。",
            personalExpenseEffect = "不计入个人消费（本金划转桶）",
            cashFlowEffect = "按原始方向计入资金流出/流入",
        ),
        CapitalRuleSpec(
            ruleId = "capital-yuebao-lingqiantong",
            label = "资金划转",
            category = CapitalRuleCategory.CAPITAL,
            phrases = listOf(
                "余额宝转入", "转入余额宝", "余额宝转出", "转出余额宝",
                "零钱通转入", "转入零钱通", "零钱通转出", "转出零钱通",
            ),
            fields = listOf(CapitalRuleField.STRUCTURED, CapitalRuleField.STRUCTURED_WITH_MERCHANT),
            conditions = "交易类型或商品说明里出现「余额宝/零钱通 + 转入/转出」；" +
                "不含独立费用/收益措辞。",
            priority = 2,
            description = "余额宝、零钱通都是同一个人的货币基金账户，转入/转出不是消费也不是收入。",
            personalExpenseEffect = "不计入个人消费（本金划转桶）",
            cashFlowEffect = "按原始方向计入资金流出/流入",
        ),
        CapitalRuleSpec(
            ruleId = "capital-wallet-topup",
            label = "零钱/余额充值提现",
            category = CapitalRuleCategory.CAPITAL,
            phrases = listOf("零钱提现", "零钱充值", "余额提现", "余额充值"),
            fields = listOf(CapitalRuleField.STRUCTURED, CapitalRuleField.STRUCTURED_WITH_MERCHANT),
            conditions = "交易类型或商品说明里出现「零钱/余额 + 提现/充值」。",
            priority = 3,
            description = "钱包余额与银行卡之间的充值/提现，是同一笔钱换了存放位置。",
            personalExpenseEffect = "不计入个人消费（本金划转桶）",
            cashFlowEffect = "按原始方向计入资金流出/流入",
        ),
        CapitalRuleSpec(
            ruleId = "capital-fund-purchase",
            label = "基金/理财本金申赎",
            category = CapitalRuleCategory.CAPITAL,
            phrases = listOf(
                "基金申购", "申购基金", "基金赎回", "赎回基金",
                "理财申购", "申购理财", "理财赎回", "赎回理财",
                "买入基金", "卖出基金", "基金认购", "认购基金",
                "蚂蚁财富-", "蚂蚁基金-",
                "蚂蚁财富-买入", "蚂蚁财富-卖出", "蚂蚁财富-赎回", "蚂蚁财富-申购",
                "蚂蚁财富-卖", "蚂蚁财富-买",
                "蚂蚁基金-买入", "蚂蚁基金-卖出", "蚂蚁基金-赎回", "蚂蚁基金-申购",
            ),
            fields = listOf(CapitalRuleField.STRUCTURED, CapitalRuleField.STRUCTURED_WITH_MERCHANT),
            conditions = "交易类型或商品说明里出现「基金/理财 + 申赎买卖」措辞，或销售平台摘要以" +
                "「蚂蚁财富- / 蚂蚁基金-」开头（如 `蚂蚁财富-华夏中证2000ETF联接C-买入`）；" +
                "产品名里的「红利」不算收益（`红利低波动ETF` 仍是本金）。",
            priority = 4,
            description = "申购/赎回只是把现金换成基金份额或换回来，本金没有变成消费。",
            personalExpenseEffect = "不计入个人消费（本金划转桶）",
            cashFlowEffect = "按原始方向计入资金流出/流入",
        ),
        CapitalRuleSpec(
            ruleId = "capital-securities-transfer",
            label = "银证转账",
            category = CapitalRuleCategory.CAPITAL,
            phrases = listOf("银证转账", "银期转账", "证券转银行", "银行转证券", "三方存管转账"),
            fields = listOf(CapitalRuleField.STRUCTURED, CapitalRuleField.STRUCTURED_WITH_MERCHANT),
            conditions = "交易类型或商品说明里出现银证/银期/三方存管转账措辞。",
            priority = 5,
            description = "银行结算账户与证券资金账户之间的划转，钱还是自己的。",
            personalExpenseEffect = "不计入个人消费（本金划转桶）",
            cashFlowEffect = "按原始方向计入资金流出/流入",
        ),
        CapitalRuleSpec(
            ruleId = "capital-gold-account",
            label = "黄金账户本金动作",
            category = CapitalRuleCategory.CAPITAL,
            phrases = listOf("黄金账户份额购买", "黄金账户份额卖出", "黄金账户购买", "黄金账户卖出"),
            fields = listOf(CapitalRuleField.STRUCTURED, CapitalRuleField.STRUCTURED_WITH_MERCHANT),
            conditions = "交易类型或商品说明里出现「黄金账户 + 购买/卖出」。",
            priority = 6,
            description = "黄金账户份额买卖是投资本金的进出，不是日常消费。",
            personalExpenseEffect = "不计入个人消费（本金划转桶）",
            cashFlowEffect = "按原始方向计入资金流出/流入",
        ),
        CapitalRuleSpec(
            ruleId = "capital-credit-repayment",
            label = "信用/消费贷还款",
            category = CapitalRuleCategory.CAPITAL,
            phrases = listOf(
                "信贷业务待还款", "待还款账户",
                "花呗自动还款", "花呗还款", "借呗还款", "白条还款",
                "预约还款",
                "信用还款", "（信用卡还款）", "(信用卡还款)",
            ),
            fields = listOf(
                CapitalRuleField.STRUCTURED,
                CapitalRuleField.STRUCTURED_WITH_MERCHANT,
                CapitalRuleField.MERCHANT,
            ),
            conditions = "交易类型/商品说明里出现还款措辞；或**交易对方**列写着「（特约）XX银行（信用卡还款）」" +
                "（此时交易类型是「银联无卡自助消费」，只能从商户列认出）。" +
                "刻意**不认**裸「月付」：美团月付的消费明细不进账单，还款是唯一记账点，必须算普通支出。",
            priority = 7,
            description = "信用卡/花呗/借呗/白条还款是把已经花掉的钱还上；消费在各自账单里已经记过，" +
                "再算一次支出会重复。利息与手续费不在此列（费用措辞优先保护）。",
            personalExpenseEffect = "不计入个人消费（本金划转桶）",
            cashFlowEffect = "按原始方向计入资金流出/流入",
            overrideNote = "原始消费没有被账本覆盖时，这笔还款仍不会被当成消费；" +
                "需要计入时请在自动分类规则里把该笔标为支出。",
        ),
    )

    /** 第 8 步：商品说明是本金产品、交易类型是动作词。 */
    val splitRule: CapitalSplitRuleSpec = CapitalSplitRuleSpec(
        ruleId = "capital-split-product-action",
        label = "资金划转",
        products = PRODUCT_NAMES,
        actions = ACTION_WORDS,
        description = "账单把产品名写在「商品说明」、把动作写在「交易类型」时（如商品「余额宝」+" +
            "摘要「转入」），按「产品 + 动作」组合识别。",
        personalExpenseEffect = "不计入个人消费（本金划转桶）",
        cashFlowEffect = "按原始方向计入资金流出/流入",
    )

    /** 保护条件：命中即**阻止**上面的本金规则。 */
    val guards: List<CapitalGuardSpec> = listOf(
        CapitalGuardSpec(
            guardId = "guard-fee",
            label = "费用措辞保护",
            kind = CapitalGuardKind.FEE,
            phrases = FEE_WORDS,
            fields = listOf(CapitalRuleField.STRUCTURED),
            description = "摘要里出现手续费/佣金/管理费等明确费用措辞时，这笔是真实支出。",
            effect = "本金规则失效，按普通支出计入个人消费与资金流出",
        ),
        CapitalGuardSpec(
            guardId = "guard-income",
            label = "收益措辞保护",
            kind = CapitalGuardKind.INCOME,
            phrases = FUND_NAME_INCOME_WORDS,
            fields = listOf(CapitalRuleField.STRUCTURED),
            description = "摘要里出现收益/分红/利息/派息等独立收益措辞时，这笔是真实收入。",
            effect = "本金规则失效，按普通收入计入",
        ),
        CapitalGuardSpec(
            guardId = "guard-unsplit-wording",
            label = "未拆分补充说明",
            kind = CapitalGuardKind.UNSPLIT_WORDING,
            phrases = listOf("含收益", "含手续费", "本金及收益", "本息合计"),
            fields = listOf(CapitalRuleField.STRUCTURED),
            description = "「含收益/含手续费/本金及收益」是整体申赎的补充说明，本金与收益未拆分，" +
                "不改变本金性质，也不让整笔变成收入或费用。",
            effect = "仅从判定文本中移除这些措辞，不单独触发保护",
        ),
        CapitalGuardSpec(
            guardId = "guard-fund-name",
            label = "产品名收益词",
            kind = CapitalGuardKind.FUND_NAME,
            phrases = listOf("含收益", "及收益", "和手续费", "与分红"),
            fields = listOf(CapitalRuleField.PRODUCT),
            description = "产品名里的「红利」（如 `红利低波动ETF`）不算收益条目，只有紧跟在" +
                "「含/及/和/与」后面的收益词才是说明性措辞。",
            effect = "避免把整笔赎回误判成收入",
        ),
    )

    /** 本人互转的自动语义（不是本金划转，但同样不计个人消费）。 */
    val selfTransferRules: List<CapitalRuleSpec> = listOf(
        CapitalRuleSpec(
            ruleId = "self-chaochaobao-transfer",
            label = "朝朝宝转入/转出",
            category = CapitalRuleCategory.SELF_TRANSFER,
            phrases = SELF_TRANSFER_PHRASES,
            fields = listOf(CapitalRuleField.STRUCTURED, CapitalRuleField.COMBINATION),
            conditions = "交易类型/商品说明出现「朝朝宝 + 转入/转出」，或商品说明是「朝朝宝」而" +
                "交易类型是「转入/转出」；不含独立费用/收益措辞。",
            priority = 1,
            description = "钱在自己的活期账户与朝朝宝之间移动，个人收支口径排除。",
            personalExpenseEffect = "勾选「排除本人互转」时不计入个人消费",
            cashFlowEffect = "资金流水口径按原始方向计入",
            overrideNote = "标记为「不是本人互转」后恢复普通收支。",
        ),
        CapitalRuleSpec(
            ruleId = "self-investment-purchase",
            label = "投资/理财本金动作（本人互转语义）",
            category = CapitalRuleCategory.SELF_TRANSFER,
            phrases = PURCHASE_PHRASES + INVESTMENT_TRANSFER_PHRASES,
            fields = listOf(
                CapitalRuleField.STRUCTURED_WITH_MERCHANT,
                CapitalRuleField.STRUCTURED,
            ),
            conditions = "商户/商品/交易类型/备注/账单分类/支付方式任一字段出现基金申赎买卖措辞，" +
                "或银证转账、黄金账户份额买卖、余额宝转出到银行卡等本金动作；" +
                "商户或商品里明确写出「蚂蚁财富/蚂蚁基金」时单独标注。",
            priority = 2,
            description = "现金在银行卡与投资账户之间移动，个人收支口径按本人互转处理。",
            personalExpenseEffect = "勾选「排除本人互转」时不计入个人消费",
            cashFlowEffect = "资金流水口径按原始方向计入",
            overrideNote = "标记为「不是本人互转」后恢复普通收支；" +
                "但本金性质（第 4/6 条）不因该标记消失。",
        ),
    )

    /** 按 ruleId 查一条规则（界面从交易详情跳到规则详情用）。 */
    fun find(ruleId: String): CapitalRuleSpec? =
        rules.firstOrNull { it.ruleId == ruleId } ?: selfTransferRules.firstOrNull { it.ruleId == ruleId }

    /**
     * ruleId 是否属于本目录的任意条目（本金规则 / 本人互转语义 / 拆分字段组合规则 / 保护条件）。
     *
     * v0.16：交易详情的「命中规则」可以点进规则页，所以每种 id 都必须可判定，
     * 组合规则与保护条件不在 [rules] 里，不能用 [find] 判断。
     */
    fun containsRuleId(ruleId: String): Boolean =
        rules.any { it.ruleId == ruleId } ||
            selfTransferRules.any { it.ruleId == ruleId } ||
            guards.any { it.guardId == ruleId } ||
            splitRule.ruleId == ruleId

    /** 全部可展示条目（本金规则 + 本人互转语义 + 拆分字段组合规则 + 保护条件）。 */
    val allRuleIds: List<String>
        get() = rules.map { it.ruleId } + selfTransferRules.map { it.ruleId } +
            splitRule.ruleId + guards.map { it.guardId }
}
