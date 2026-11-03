package com.relos.personalfinance.data

/**
 * 本金/账户间资金划转的识别（纯函数、无数据库/Android 依赖）。
 *
 * 为什么需要它：把「朝朝宝转入/转出」这类本金滚动当成收入/支出，会让两边同时虚增
 * （真实反馈：收支都异常大）。这里按账单**结构化摘要**（交易类型/摘要 + 商品说明）识别
 * 资金划转，供 [TransactionSummaryCalculator] 在 [SummaryMode.PERSONAL] 口径下放进 `capital` 桶。
 *
 * 硬约束（保守优先）：
 * - **只看结构化摘要**：`transactionType`（银行摘要 / 微信交易类型 / 支付宝交易类型）与
 *   `product`（商品说明/商品名称）。`note`（备注/附言/用途）与 `merchant`（交易对方）
 *   **不参与判定**，否则「含手续费」「含收益」这类备注会把整笔本金反判成消费或收入；
 * - **单独列示的费用摘要不排除**：摘要里出现「手续费/申赎费/赎回费/申购费/佣金/服务费/
 *   管理费/托管费/交易费/费用」等明确费用措辞时，这笔是**真实支出**，即使同时含「基金赎回」
 *   「朝朝宝转出」「信用卡还款」等本金动作词，也一律不当作本金；
 * - **独立收益摘要不排除**：摘要里出现「收益/分红/利息/派息/结息/红利/股息」等收益措辞时，
 *   这笔是**真实收入**，即使同时含资本动作词也不当作本金；
 * - **括号/「含」「及」是补充说明，不是条目**：`余额宝转出（含手续费）`、
 *   `基金赎回（含收益）`、`理财赎回本金及收益` 都是**整体赎回**（本金与收益/费用未拆分），
 *   仍按本金单列，不能把整笔当收益或把整笔当费用；
 * - **整体赎回仍单列**：本金与收益未拆分的整体赎回（如摘要「朝朝宝赎回」、备注「含收益」）
 *   仍按本金划转单列，不能把整笔当收益；同理备注写「含手续费」也不改变本金性质；
 * - 只认明确动作措辞（转入/转出/申购/赎回/还款…），**不认**「转账」「基金」「理财」
 *   「投资」「提现」「充值」等通用词，所以普通转账给他人、支付方式写着招行、金额大、
 *   分类为 INVESTMENT 都不会被排除；
 * - 纯函数：不写库、不改原始字段，只在统计解释层使用。
 *
 * v0.8 补充：`朝朝宝转入/朝朝宝转出` 这类**账户间转账**在个人收支口径下由
 * [SelfTransferProjection] 归入「本人互转排除桶」（而不是资金划转桶），本对象继续负责
 * 「这是不是本金/资金划转」的判定，两者共用同一套费用/收益保护；资金流水口径不变。
 */
object CapitalTransferRules {
    /**
     * 返回「为什么按本金划转排除」的中文理由；不是本金划转时返回 null。
     */
    fun reason(event: EventWithProvenance): String? {
        if (isExplicitIncomeCredit(event) || isExplicitExpenseDebit(event)) return null
        return reasonForSummary(
        transactionType = event.transactionType,
        product = event.product,
        note = event.note,
        )
    }

    fun reason(row: TransactionSummaryRow): String? {
        if (isExplicitIncomeCredit(row) || isExplicitExpenseDebit(row)) return null
        return reasonForTransaction(
            merchant = row.merchant,
            transactionType = row.transactionType,
            product = row.product,
            note = row.note,
        )
    }

    fun isCapitalTransfer(event: EventWithProvenance): Boolean = reason(event) != null

    fun isCapitalTransfer(row: TransactionSummaryRow): Boolean = reason(row) != null

    /**
     * v0.8：**朝朝宝转入/转出 = 本人账户互转**（自动语义，不落库）。
     *
     * 与 [reasonForSummary] 共用同一套「独立费用 / 独立收益」保护：
     * - `朝朝宝转入`、`朝朝宝转出`、`转入朝朝宝`、`转出朝朝宝` 命中 → 返回中文理由；
     * - `朝朝宝转出手续费`、`朝朝宝收益` 等明确费用/收益摘要 → 返回 null（是真实收支）；
     * - `朝朝宝转出（含手续费）` 这类「含…」补充说明不改变性质 → 仍是本人互转；
     * - 普通「转账」、商户名、金额大小**都不参与**判定。
     *
     * 只返回理由，不写库、不改原始字段：是否需要排除由
     * [SelfTransferProjection.excludedFromSummary] 按口径决定。
     */
    fun chaoChaoBaoSelfTransferReason(transactionType: String, product: String): String? {
        if (!AutoRuleRegistry.useBuiltInFallback) return null
        val structured = "${transactionType.trim()} ${product.trim()}".trim()
        if (structured.isEmpty()) return null
        val independent = structured.replace(UNSPLIT_AMOUNT_WORDING, "")
        if (FEE_WORDS.any { independent.contains(it) }) return null
        if (INCOME_WORDS.any { independent.contains(it) }) return null
        SELF_TRANSFER_PHRASES.firstOrNull { structured.contains(it) }?.let { phrase ->
            return "朝朝宝转入/转出视为本人账户互转（账单摘要「$phrase」）"
        }
        // 拆分字段：商品说明「朝朝宝」+ 交易类型/摘要「转入」「转出」。
        if (!product.contains("朝朝宝")) return null
        val action = SELF_TRANSFER_ACTIONS.firstOrNull { transactionType.contains(it) } ?: return null
        return "朝朝宝转入/转出视为本人账户互转（商品「朝朝宝」+ 摘要「$action」）"
    }

    fun isChaoChaoBaoSelfTransfer(event: EventWithProvenance): Boolean =
        chaoChaoBaoSelfTransferReason(event.transactionType, event.product) != null

    fun isChaoChaoBaoSelfTransfer(row: TransactionSummaryRow): Boolean =
        chaoChaoBaoSelfTransferReason(row.transactionType, row.product) != null

    /**
     * 蚂蚁财富/蚂蚁基金的基金申购是现金转入投资账户：默认按本人互转处理，
     * 但只在商户或结构化字段明确写出蚂蚁财富/蚂蚁基金时命中，避免把普通基金消费误判。
     */
    fun investmentPurchaseSelfTransferReason(
        merchant: String,
        product: String,
        transactionType: String,
        note: String = "",
        sourceCategory: String = "",
        paymentMethod: String = "",
        direction: String? = null,
    ): String? {
        if (!AutoRuleRegistry.useBuiltInFallback) return null
        val text = listOf(merchant, product, transactionType, note, sourceCategory, paymentMethod)
            .joinToString(" ") { it.trim() }
        if (text.isBlank()) return null
        if (isExplicitIncomeCredit(merchant, product, transactionType, note, sourceCategory, paymentMethod, direction = direction)) return null
        if (isExplicitExpenseDebit(merchant, product, transactionType, note, sourceCategory, paymentMethod, direction = direction)) return null
        val fundPurchase = PURCHASE_PHRASES.any { text.contains(it) } ||
            (text.contains("基金") && PURCHASE_ACTIONS.any { text.contains(it) })
        // 明确的银证/黄金账户本金动作与余额宝转银行卡，是本金在账户或投资账户之间移动。
        // 基金申赎/买卖由上面的基金动作规则覆盖。收益、分红、利息已在上方收入保护中排除。
        val investmentTransfer = INVESTMENT_TRANSFER_PHRASES.any { text.contains(it) }
        if (!fundPurchase && !investmentTransfer) return null
        val antWealth = text.contains("蚂蚁财富") || text.contains("蚂蚁基金")
        return if (antWealth) {
            "蚂蚁财富投资本金动作视为本人账户互转（现金在账户之间移动）"
        } else {
            "投资/理财本金动作视为本人账户互转（现金在账户之间移动）"
        }
    }

    /** 明确的收益发放/入账语义，允许修正账单导出的错误 OUT/UNKNOWN 方向。 */
    fun isExplicitIncomeCredit(
        merchant: String,
        product: String,
        transactionType: String,
        note: String = "",
        sourceCategory: String = "",
        paymentMethod: String = "",
        direction: String? = null,
    ): Boolean {
        val text = listOf(merchant, product, transactionType, note, sourceCategory, paymentMethod)
            .joinToString(" ") { it.trim() }
        if (text.isBlank()) return false
        // 明确手续费优先保持支出语义，即使旧配置里有宽泛的收入规则。
        if (FEE_WORDS.any { text.contains(it) }) return false
        if (AutoRuleRegistry.match(
                AutoRuleAction.INCOME,
                RuleFields(merchant, product, note, transactionType, sourceCategory, paymentMethod),
                direction,
            ) != null
        ) return true
        // 这些是账单本身的金融语义。即使用户手机里保存的是旧版自定义规则，
        // 也必须能识别“余额宝-收益发放”这类确定收入，否则历史记录会继续漏算。
        if (isCanonicalIncomeText(text)) return true
        if (!AutoRuleRegistry.useBuiltInFallback) return false
        return INCOME_CREDIT_PHRASES.any { text.contains(it) }
    }

    private fun isCanonicalIncomeText(text: String): Boolean {
        val compact = text.replace(Regex("[\\p{P}\\p{Z}\\s]"), "")
        val payout = listOf("收益发放", "收益到账", "收益入账", "收益派发", "利息发放", "利息到账")
        if (payout.any { compact.contains(it) } &&
            listOf("余额宝", "基金", "理财", "蚂蚁财富", "建信").any { compact.contains(it) }
        ) return true
        if ((compact.contains("分红") || compact.contains("派息")) &&
            listOf("基金", "理财", "蚂蚁财富", "建信").any { compact.contains(it) }
        ) return true
        return compact.contains("余额宝收益") || compact.contains("余额宝利息")
    }

    fun isExplicitIncomeCredit(event: EventWithProvenance): Boolean = isExplicitIncomeCredit(
        merchant = event.merchant,
        product = event.product,
        transactionType = event.transactionType,
        note = event.note,
        sourceCategory = event.sourceCategory,
        paymentMethod = event.paymentMethod,
        direction = event.direction,
    )

    fun isExplicitIncomeCredit(row: TransactionSummaryRow): Boolean = isExplicitIncomeCredit(
        merchant = row.merchant,
        product = row.product,
        transactionType = row.transactionType,
        note = row.note,
        sourceCategory = row.sourceCategory,
        paymentMethod = row.paymentMethod,
        direction = row.direction,
    )

    /** 用户规则明确把一笔记录标成支出时，阻止本金/本人互转规则把它收进划转桶。 */
    fun isExplicitExpenseDebit(
        merchant: String,
        product: String,
        transactionType: String,
        note: String = "",
        sourceCategory: String = "",
        paymentMethod: String = "",
        direction: String? = null,
    ): Boolean = AutoRuleRegistry.match(
        AutoRuleAction.EXPENSE,
        RuleFields(merchant, product, note, transactionType, sourceCategory, paymentMethod),
        direction,
    ) != null

    fun isExplicitExpenseDebit(event: EventWithProvenance): Boolean = isExplicitExpenseDebit(
        merchant = event.merchant,
        product = event.product,
        transactionType = event.transactionType,
        note = event.note,
        sourceCategory = event.sourceCategory,
        paymentMethod = event.paymentMethod,
        direction = event.direction,
    )

    fun isExplicitExpenseDebit(row: TransactionSummaryRow): Boolean = isExplicitExpenseDebit(
        merchant = row.merchant,
        product = row.product,
        transactionType = row.transactionType,
        note = row.note,
        sourceCategory = row.sourceCategory,
        paymentMethod = row.paymentMethod,
        direction = row.direction,
    )

    /**
     * 结构化摘要入口（**唯一**判定实现）。
     *
     * @param transactionType 交易类型 / 银行摘要（结构化字段，参与判定）
     * @param product 商品说明 / 商品名称（结构化字段，参与判定）
     * @param note 备注 / 附言 / 用途：**不参与判定**，只为理由文本保留上下文
     *   （「含手续费」「含收益」不能改变本金性质）。
     */
    /**
     * v0.14.0：商户名也在本金动作里出现过。
     *
     * 真实账单里「（特约）平安口袋银行（信用卡还款）」只写在**商户/交易对方**列，
     * 交易类型是「银联无卡自助消费」、商品说明为空；只在摘要里找动作词永远命中不了。
     * 商户名只参与「完整动作措辞」这一步，不参与产品 + 动作的拆分判定。
     */
    fun reasonForTransaction(
        merchant: String,
        transactionType: String,
        product: String,
        note: String = "",
    ): String? {
        // 整体申赎「含收益 / 含手续费」是补充说明，不改变本金性质，先去词再判保护。
        val structured = "${transactionType.trim()} ${product.trim()}  ${merchant.trim()}".trim()
        val independent = structured.replace(UNSPLIT_AMOUNT_WORDING, "")
        // 收益保护：先去掉「含收益/含手续费」这种补充说明，再只看**独立**收益措辞。
        // 「红利低波动ETF」这类只出现在产品名里的词不算独立收益——否则整笔赎回会被
        // 当成收入（真实账单 `蚂蚁财富-华夏中证红利低波动ETF联接A-卖出至余额宝`）；
        // 但「红利入账」「派息」「利息」等独立收益措辞仍然保护成收入。
        val incomeGuardText = FUND_NAME_GUARD_WORDING.fold(independent) { acc, regex -> regex.replace(acc, "") }
        val independentIncome = FUND_NAME_INCOME_WORDS.any { incomeGuardText.contains(it) } ||
            independent.contains("派息") || independent.contains("利息") || independent.contains("结息") ||
            independent.contains("股息") || independent.contains("分红")
        if (FEE_WORDS.none { independent.contains(it) } && !independentIncome) {
            reasonForSummary(transactionType, product, note)?.let { return it }
        }
        if (FEE_WORDS.any { independent.contains(it) }) return null
        if (independentIncome) return null
        val merchantText = merchant.trim()
        if (merchantText.isEmpty()) return null
        for (rule in RULES) {
            val phrase = rule.phrases.firstOrNull { merchantText.contains(it) } ?: continue
            return reasonText(rule.label, phrase, note)
        }
        return null
    }

    fun reasonForSummary(
        transactionType: String,
        product: String,
        note: String = "",
    ): String? {
        val structured = "${transactionType.trim()} ${product.trim()}".trim()
        if (structured.isEmpty()) return null
        // 整体申赎里“含收益/含手续费”并非独立费用或收益；不能把全额本金计入收支。
        // v0.14.0：`X-卖出至余额宝` 里的「余额宝」是**资金去向**，不是独立收益；
        // 收益保护只认完整的收益措辞（`收益/分红/利息/派息/结息/红利/股息/利得`），
        // 不能因为摘要里出现产品名就把整笔赎回放行成收入。
        val independent = UNSPLIT_AMOUNT_WORDING.replace(structured, "")
        val incomeGuardText = FUND_NAME_GUARD_WORDING.fold(structured) { acc, regex -> regex.replace(acc, "") }
        // 1) 明确费用摘要：真实支出，绝不因为含本金动作词而被排除。
        FEE_WORDS.firstOrNull { independent.contains(it) }?.let { return null }
        // 2) 独立明确收益摘要：真实收入，绝不因为含资本动作词而被排除。
        FUND_NAME_INCOME_WORDS.firstOrNull { incomeGuardText.contains(it) }?.let { return null }
        // 3) 完整动作措辞（如「朝朝宝转入」「基金赎回」「信用卡还款」）。
        for (rule in RULES) {
            val phrase = rule.phrases.firstOrNull { structured.contains(it) } ?: continue
            return reasonText(rule.label, phrase, note)
        }
        // 4) 拆分字段：商品是本金产品 + 交易类型/摘要是动作词（如商品「余额宝」+ 摘要「转入」）。
        val productName = PRODUCT_NAMES.firstOrNull { product.contains(it) } ?: return null
        val action = ACTION_WORDS.firstOrNull { structured.contains(it) } ?: return null
        return reasonText("资金划转", "$productName$action", note)
    }

    /**
     * 兼容旧调用的纯文本入口：参数一律按**结构化摘要**处理
     * （不要把备注/交易对方当摘要传进来，否则会重现「含手续费被误排本金」的问题）。
     */
    fun reasonForText(vararg texts: String): String? =
        reasonForSummary(transactionType = texts.joinToString(" "), product = "")

    private fun reasonText(label: String, phrase: String, note: String = ""): String {
        val base = "$label（账单摘要「$phrase」），个人口径不计入日常收入/支出"
        val noteText = note.trim()
        if (noteText.isEmpty()) return base
        // 备注只用于**解释**：整体赎回的本金与收益/费用未拆分时，界面需要说清为什么仍按本金单列。
        val mentionsUnsplit = FEE_WORDS.any { noteText.contains(it) } || INCOME_WORDS.any { noteText.contains(it) }
        if (!mentionsUnsplit) return base
        val shown = if (noteText.length > 24) noteText.take(24) + "…" else noteText
        return "$base；备注「$shown」未拆分收益/费用，仍按本金单列"
    }

    private class Rule(val label: String, val phrases: List<String>)

    /**
     * 「含收益/含手续费」这类**补充说明**：出现在结构化摘要里不代表独立的费用或收益条目。
     * 整体申赎（本金与收益/费用未拆分）仍按本金/本人互转处理。
     */
    private val UNSPLIT_AMOUNT_WORDING =
        Regex("(?:包含|含有|含)(?:收益|利息|手续费|费用)|本金(?:及|与|和|、)(?:收益|利息|费用)|本息(?:合计|总额)")

    /**
     * v0.8 朝朝宝本人互转动作词（与 [SelfTransferFilterSql.PHRASES] 保持一致）。
     *
     * 只收「转入/转出」的完整措辞：`朝朝宝申购`/`朝朝宝赎回` 仍按本金划转处理
     * （产品申赎不是账户间转账），避免把理财申赎语义混进本人互转。
     */
    private val SELF_TRANSFER_PHRASES = listOf(
        "朝朝宝转入", "转入朝朝宝", "朝朝宝转出", "转出朝朝宝",
    )

    /** 拆分字段判定用的朝朝宝动作词（只认转入/转出）。 */
    private val SELF_TRANSFER_ACTIONS = listOf("转入", "转出")

    private val PURCHASE_PHRASES = listOf(
        "购买基金", "基金申购", "申购基金", "基金认购", "认购基金", "买入基金",
        // v0.14.0：销售平台的同一笔动作还有「买入」「卖出」「赎回」「定投」等简短写法，
        // 与「基金/理财」分开列在不同字段（商户「蚂蚁财富-…基金销售有限公司」+ 商品「…-卖出至余额宝」）。
        "基金买入", "买入基金", "基金卖出", "卖出基金", "基金赎回", "赎回基金", "基金定投",
        "蚂蚁财富-买入", "蚂蚁财富-卖出", "蚂蚁财富-卖", "蚂蚁财富-买", "蚂蚁财富-赎回",
        "蚂蚁基金-买入", "蚂蚁基金-卖出", "蚂蚁基金-赎回",
    )

    private val PURCHASE_ACTIONS = listOf("购买", "申购", "认购", "买入", "定投", "赎回", "卖出", "卖", "买", "转换", "转入", "转出", "充值", "提现")

    private val INCOME_CREDIT_PHRASES = listOf(
        "收益发放", "收益到账", "收益入账", "收益派发", "利息发放", "利息到账",
        "余额宝收益", "余额宝利息", "基金分红", "基金派息", "理财收益",
    )

    /**
     * 明确费用措辞：出现在结构化摘要里就是真实支出（手续费、申赎费、佣金…）。
     *
     * 之所以放在判定最前面：`基金赎回手续费`、`朝朝宝转出手续费`、`信用卡还款手续费`
     * 都包含本金动作词，但它们**是费用**，排除会让支出凭空变小。
     */
    private val FEE_WORDS = listOf(
        "手续费", "申赎费", "申购费", "赎回费", "认购费", "销售服务费",
        "佣金", "服务费", "管理费", "托管费", "交易费", "转账费", "取现费",
        "费用", "工本费", "违约金",
    )

    /** 独立明确收益措辞：出现在结构化摘要里就是真实收入（收益、分红、利息…）。 */
    private val INCOME_WORDS = listOf(
        "收益", "分红", "利息", "派息", "结息", "红利", "股息", "利得",
    )

    /**
     * 基金/理财**产品名**里也会出现「红利」（如 `红利低波动ETF`），那不是收益条目；
     * 但在本金申赎摘要里，只有紧跟在「含」后面的红利才是补充说明，其余一律按收益保护。
     */
    // 「含收益」「及收益」「和手续费」这类**说明性**措辞是本金动作的注解，不是独立收益行；
    // 真正的收益/利息收入不会被写成「赎回本金及收益」这种结构。
    private val FUND_NAME_GUARD_WORDING = listOf(
        Regex("(?:包含|含有|含|以及|及|和|与)(?:收益|利息|手续费|费用|红利|分红)"),
    )
    private val FUND_NAME_INCOME_WORDS = INCOME_WORDS.filter { it != "红利" }

    /** 本金产品名（只在「商品说明」里出现时才参与第 4 条拆分字段判定）。 */
    private val PRODUCT_NAMES = listOf(
        "朝朝宝", "余额宝", "零钱通", "基金", "理财", "证券", "存管", "黄金",
    )

    /** 本金动作词（第 4 条拆分字段判定用；单出现不构成本金）。 */
    private val ACTION_WORDS = listOf(
        "转入", "转出", "购买", "申购", "赎回", "认购", "买入", "卖出", "取出", "存入", "转存",
        "充值", "提现",
    )

    /** 银证/黄金账户流水的摘要没有统一产品列，单独列出明确的本金动作。 */
    private val INVESTMENT_TRANSFER_PHRASES = listOf(
        "银证转账", "第三方存管", "黄金账户份额购买", "黄金账户份额卖出",
        "黄金账户购买", "黄金账户卖出", "余额宝转出到银行卡", "余额宝转入银行卡", "转出到银行卡",
    )

    /**
     * 明确措辞清单（保守）。
     *
     * 每条都必须带**动作**词（转入/转出/申购/赎回/还款…），避免把产品名本身
     * （「朝朝宝」「余额宝」「基金」）当成本金：产品收益/分红/费用是真实收支，不能排除。
     */
    private val RULES = listOf(
        Rule(
            label = "本金划转",
            phrases = listOf(
                "朝朝宝转入", "转入朝朝宝", "朝朝宝转出", "转出朝朝宝",
                "朝朝宝申购", "申购朝朝宝", "朝朝宝赎回", "赎回朝朝宝",
                "朝朝宝购买", "购买朝朝宝",
            ),
        ),
        Rule(
            label = "资金划转",
            phrases = listOf(
                "余额宝转入", "转入余额宝", "余额宝转出", "转出余额宝",
                "零钱通转入", "转入零钱通", "零钱通转出", "转出零钱通",
            ),
        ),
        Rule(
            label = "零钱/余额充值提现",
            phrases = listOf("零钱提现", "零钱充值", "余额提现", "余额充值"),
        ),
        Rule(
            label = "基金/理财本金申赎",
            phrases = listOf(
                "基金申购", "申购基金", "基金赎回", "赎回基金",
                "理财申购", "申购理财", "理财赎回", "赎回理财",
                "买入基金", "卖出基金", "基金认购", "认购基金",
                // v0.14.0：蚂蚁财富等销售平台的摘要形如「蚂蚁财富-华夏中证2000ETF联接C-买入」
                // 「蚂蚁财富-XX基金-赎回」，动作词在最后一段，没有「基金买入」这种连续写法。
                "蚂蚁财富-", "蚂蚁基金-",
                // v0.14.0：销售平台的摘要以「-买入」「-卖出」「-赎回」「-申购」结尾
                // （`蚂蚁财富-华夏中证2000ETF联接C-买入`、`蚂蚁财富-…-赎回`），
                // 连续写法「基金买入」永远匹配不上，所以再认一次平台尾缀 + 动作词组合。
                // 真实摘要还会写成「…-卖出至余额宝」「…-买入（余额宝）」，动作词后面跟着资金去向，
                // 所以只认「平台-动作」，不要求动作在结尾。
                "蚂蚁财富-买入", "蚂蚁财富-卖出", "蚂蚁财富-赎回", "蚂蚁财富-申购",
                "蚂蚁财富-卖", "蚂蚁财富-买",
                "蚂蚁基金-买入", "蚂蚁基金-卖出", "蚂蚁基金-赎回", "蚂蚁基金-申购",
            ),
        ),
        Rule(
            label = "银证转账",
            phrases = listOf("银证转账", "银期转账", "证券转银行", "银行转证券", "三方存管转账"),
        ),
        Rule(
            label = "黄金账户本金动作",
            phrases = listOf("黄金账户份额购买", "黄金账户份额卖出", "黄金账户购买", "黄金账户卖出"),
        ),
        Rule(
            label = "信用/消费贷还款",
            phrases = listOf(
                // 真实招行流水：「支付宝信贷业务待还款账户-快捷支付」「支付宝信贷业务待还」。
                "信贷业务待还款", "待还款账户",
                // 花呗/借呗/白条：消费已经在各自账单里记过，还款只是把欠款还掉。
                // 注意**不要**写裸「月付」——美团月付是用户明确要求的例外：
                // 美团消费明细不进账单，还款是唯一能记账的地方，所以它必须算普通支出。
                "花呗自动还款", "花呗还款", "借呗还款", "白条还款",
                // 招行流水把「预约还款」直接写在交易类型列（商品说明与交易类型同名，
                // 只有备注 `-4,088.30` 和付款卡号，没有其它线索）。
                "预约还款",
                // 部分银行/收单机构把信用卡还款写成「（特约）XX银行（信用卡还款）」，商户名列。
                "信用还款", "（信用卡还款）", "(信用卡还款)",
            ),
        ),
    )
}
