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
        val independent = stripUnsplitAmountWording(structured)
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
        val fields = RuleFields(merchant, product, note, transactionType, sourceCategory, paymentMethod)
        return investmentPurchaseSelfTransferReason(
            fields = fields,
            direction = direction,
            explicitIncome = isExplicitIncomeCredit(fields, direction),
            explicitExpense = isExplicitExpenseDebit(fields, direction),
        )
    }

    internal fun investmentPurchaseSelfTransferReason(
        fields: RuleFields,
        direction: String?,
        explicitIncome: Boolean,
        explicitExpense: Boolean,
    ): String? {
        if (!AutoRuleRegistry.useBuiltInFallback) return null
        val text = fields.joinedTrimmedForCapital()
        if (text.isBlank()) return null
        if (explicitIncome) return null
        if (explicitExpense) return null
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
        val fields = RuleFields(merchant, product, note, transactionType, sourceCategory, paymentMethod)
        return isExplicitIncomeCredit(fields, direction)
    }

    internal fun isExplicitIncomeCredit(
        fields: RuleFields,
        direction: String?,
        matchIncomeRule: () -> AutoRule? = { AutoRuleRegistry.match(AutoRuleAction.INCOME, fields, direction) },
    ): Boolean {
        val text = fields.joinedTrimmedForCapital()
        if (text.isBlank()) return false
        // 明确手续费优先保持支出语义，即使旧配置里有宽泛的收入规则。
        if (FEE_WORDS.any { text.contains(it) }) return false
        if (matchIncomeRule() != null) return true
        // 这些是账单本身的金融语义。即使用户手机里保存的是旧版自定义规则，
        // 也必须能识别“余额宝-收益发放”这类确定收入，否则历史记录会继续漏算。
        if (isCanonicalIncomeText(text)) return true
        if (!AutoRuleRegistry.useBuiltInFallback) return false
        return INCOME_CREDIT_PHRASES.any { text.contains(it) }
    }

    private fun isCanonicalIncomeText(text: String): Boolean {
        // 去除标点空白不会凭空生成触发字；绝大多数普通消费行不包含任何收益/利息/分红/派息关键字。
        if (!hasCanonicalIncomeTriggerChar(text)) return false
        val compact = PUNCT_AND_SPACE.replace(text, "")
        if (CANONICAL_PAYOUT_WORDS.any { compact.contains(it) } &&
            CANONICAL_INVESTMENT_SOURCES.any { compact.contains(it) }
        ) return true
        if ((compact.contains("分红") || compact.contains("派息")) &&
            CANONICAL_DIVIDEND_SOURCES.any { compact.contains(it) }
        ) return true
        return compact.contains("余额宝收益") || compact.contains("余额宝利息")
    }

    private fun hasCanonicalIncomeTriggerChar(text: String): Boolean {
        for (i in 0 until text.length) {
            when (text[i]) {
                '收', '利', '分', '派' -> return true
            }
        }
        return false
    }

    internal fun isExplicitExpenseDebit(fields: RuleFields, direction: String?): Boolean =
        AutoRuleRegistry.match(AutoRuleAction.EXPENSE, fields, direction) != null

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
    ): String? = diagnose(merchant, transactionType, product, note).reason

    /**
     * v0.16：结构化诊断（规格 §B3/§B4）。
     *
     * 与 [reasonForTransaction] **共用同一段判定**——[reason] 逐字相同，[CapitalDiagnosis.hit] /
     * [CapitalDiagnosis.guard] 只是把「命中了哪条规则、哪个词、哪个字段」结构化出来，
     * 供交易详情的「规则命中诊断」直接展示，不允许界面另写一套关键词。
     */
    fun diagnose(
        merchant: String,
        transactionType: String,
        product: String,
        note: String = "",
    ): CapitalDiagnosis {
        // 整体申赎「含收益 / 含手续费」是补充说明，不改变本金性质，先去词再判保护。
        val structured = "${transactionType.trim()} ${product.trim()}  ${merchant.trim()}".trim()
        val independent = stripUnsplitAmountWording(structured)
        // 收益保护：先去掉「含收益/含手续费」这种补充说明，再只看**独立**收益措辞。
        // 「红利低波动ETF」这类只出现在产品名里的词不算独立收益——否则整笔赎回会被
        // 当成收入（真实账单 `蚂蚁财富-华夏中证红利低波动ETF联接A-卖出至余额宝`）；
        // 但「红利入账」「派息」「利息」等独立收益措辞仍然保护成收入。
        val incomeGuardText = stripFundNameGuardWording(independent)
        val independentIncome = FUND_NAME_INCOME_WORDS.firstOrNull { incomeGuardText.contains(it) }
            ?: EXTRA_INCOME_WORDS.firstOrNull { independent.contains(it) }
        val feeWord = FEE_WORDS.firstOrNull { independent.contains(it) }
        if (feeWord == null && independentIncome == null) {
            diagnoseSummary(transactionType, product, note)?.let { return it }
        }
        if (feeWord != null) {
            return CapitalDiagnosis(
                guard = CapitalGuardHit(
                    guardId = "guard-fee",
                    label = "费用措辞保护",
                    phrase = feeWord,
                    field = CapitalRuleField.STRUCTURED,
                    fieldValue = independent,
                ),
            )
        }
        if (independentIncome != null) {
            return CapitalDiagnosis(
                guard = CapitalGuardHit(
                    guardId = "guard-income",
                    label = "收益措辞保护",
                    phrase = independentIncome,
                    field = CapitalRuleField.STRUCTURED,
                    fieldValue = independent,
                ),
            )
        }
        val merchantText = merchant.trim()
        if (merchantText.isEmpty()) return CapitalDiagnosis()
        for (spec in CapitalRuleCatalog.rules) {
            val phrase = spec.phrases.firstOrNull { merchantText.contains(it) } ?: continue
            return CapitalDiagnosis(
                hit = CapitalRuleHit(
                    ruleId = spec.ruleId,
                    label = spec.label,
                    phrase = phrase,
                    field = CapitalRuleField.MERCHANT,
                    fieldValue = merchantText,
                    priority = spec.priority,
                    source = spec.source,
                ),
                reason = reasonText(spec.label, phrase, note),
            )
        }
        return CapitalDiagnosis()
    }

    fun reasonForSummary(
        transactionType: String,
        product: String,
        note: String = "",
    ): String? = diagnoseSummary(transactionType, product, note)?.reason

    /**
     * 只看「交易类型 + 商品说明」的诊断（不含交易对方列）。
     *
     * 返回 null = 没有任何规则或保护命中；返回 [CapitalDiagnosis.guard] 非空 = 被费用/收益保护拦住；
     * 返回 [CapitalDiagnosis.hit] 非空 = 命中本金规则。
     */
    fun diagnoseSummary(
        transactionType: String,
        product: String,
        note: String = "",
    ): CapitalDiagnosis? {
        val structured = "${transactionType.trim()} ${product.trim()}".trim()
        if (structured.isEmpty()) return null
        // 整体申赎里“含收益/含手续费”并非独立费用或收益；不能把全额本金计入收支。
        // v0.14.0：`X-卖出至余额宝` 里的「余额宝」是**资金去向**，不是独立收益；
        // 收益保护只认完整的收益措辞（`收益/分红/利息/派息/结息/红利/股息/利得`），
        // 不能因为摘要里出现产品名就把整笔赎回放行成收入。
        val independent = stripUnsplitAmountWording(structured)
        val incomeGuardText = stripFundNameGuardWording(structured)
        // 1) 明确费用摘要：真实支出，绝不因为含本金动作词而被排除。
        FEE_WORDS.firstOrNull { independent.contains(it) }?.let { phrase ->
            return CapitalDiagnosis(
                guard = CapitalGuardHit(
                    guardId = "guard-fee",
                    label = "费用措辞保护",
                    phrase = phrase,
                    field = CapitalRuleField.STRUCTURED,
                    fieldValue = independent,
                ),
            )
        }
        // 2) 独立明确收益摘要：真实收入，绝不因为含资本动作词而被排除。
        FUND_NAME_INCOME_WORDS.firstOrNull { incomeGuardText.contains(it) }?.let { phrase ->
            return CapitalDiagnosis(
                guard = CapitalGuardHit(
                    guardId = "guard-income",
                    label = "收益措辞保护",
                    phrase = phrase,
                    field = CapitalRuleField.STRUCTURED,
                    fieldValue = independent,
                ),
            )
        }
        // 3) 完整动作措辞（如「朝朝宝转入」「基金赎回」「信用卡还款」）。
        for (spec in CapitalRuleCatalog.rules) {
            val phrase = spec.phrases.firstOrNull { structured.contains(it) } ?: continue
            return CapitalDiagnosis(
                hit = CapitalRuleHit(
                    ruleId = spec.ruleId,
                    label = spec.label,
                    phrase = phrase,
                    field = CapitalRuleField.STRUCTURED,
                    fieldValue = structured,
                    priority = spec.priority,
                    source = spec.source,
                ),
                reason = reasonText(spec.label, phrase, note),
            )
        }
        // 4) 拆分字段：商品是本金产品 + 交易类型/摘要是动作词（如商品「余额宝」+ 摘要「转入」）。
        val split = CapitalRuleCatalog.splitRule
        val productName = split.products.firstOrNull { product.contains(it) } ?: return null
        val action = split.actions.firstOrNull { structured.contains(it) } ?: return null
        return CapitalDiagnosis(
            hit = CapitalRuleHit(
                ruleId = split.ruleId,
                label = split.label,
                phrase = "$productName$action",
                field = CapitalRuleField.COMBINATION,
                fieldValue = "$productName$action",
                priority = CapitalRuleCatalog.rules.size + 1,
                source = CapitalRuleSource.BUILT_IN,
            ),
            reason = reasonText(split.label, "$productName$action", note),
        )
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

        // ---------------------------------------------------------------------
    // v0.16（规格 §B3）：下面这些词表**不再单独定义**，全部引用
    // [CapitalRuleCatalog]（界面「资金性质与统计规则」页读的是同一份数据）。
    // 判定顺序仍在本文件里，改词表只会同时改变引擎与界面展示，不会出现两份不一致。
    // ---------------------------------------------------------------------

    private fun stripUnsplitAmountWording(text: String): String {
        if (!text.contains('含') && !text.contains("本金") && !text.contains("本息")) return text
        return UNSPLIT_AMOUNT_WORDING.replace(text, "")
    }

    private fun stripFundNameGuardWording(text: String): String {
        var hasGuardTrigger = false
        for (i in 0 until text.length) {
            when (text[i]) {
                '含', '及', '和', '与' -> {
                    hasGuardTrigger = true
                    break
                }
            }
        }
        if (!hasGuardTrigger) return text
        return FUND_NAME_GUARD_WORDING.fold(text) { acc, regex -> regex.replace(acc, "") }
    }

    private val PUNCT_AND_SPACE: Regex = Regex("[\\p{P}\\p{Z}\\s]")
    private val CANONICAL_PAYOUT_WORDS: List<String> = listOf("收益发放", "收益到账", "收益入账", "收益派发", "利息发放", "利息到账")
    private val CANONICAL_INVESTMENT_SOURCES: List<String> = listOf("余额宝", "基金", "理财", "蚂蚁财富", "建信")
    private val CANONICAL_DIVIDEND_SOURCES: List<String> = listOf("基金", "理财", "蚂蚁财富", "建信")

    /**
     * 「含收益/含手续费」这类**补充说明**：出现在结构化摘要里不代表独立的费用或收益条目。
     * 整体申赎（本金与收益/费用未拆分）仍按本金/本人互转处理。
     */
    private val UNSPLIT_AMOUNT_WORDING: Regex = CapitalRuleCatalog.UNSPLIT_AMOUNT_WORDING

    /**
     * 基金/理财**产品名**里也会出现「红利」（如 `红利低波动ETF`），那不是收益条目；
     * 但「赎回本金及收益」「和手续费」这类**说明性**措辞是本金动作的注解。
     */
    private val FUND_NAME_GUARD_WORDING: List<Regex> = CapitalRuleCatalog.FUND_NAME_GUARD_WORDING

    /**
     * 明确费用措辞：出现在结构化摘要里就是真实支出（手续费、申赎费、佣金…）。
     *
     * 之所以放在判定最前面：`基金赎回手续费`、`朝朝宝转出手续费`、`信用卡还款手续费`
     * 都包含本金动作词，但它们**是费用**，排除会让支出凭空变小。
     */
    private val FEE_WORDS: List<String> = CapitalRuleCatalog.FEE_WORDS

    /** 独立明确收益措辞：出现在结构化摘要里就是真实收入（收益、分红、利息…）。 */
    private val INCOME_WORDS: List<String> = CapitalRuleCatalog.INCOME_WORDS

    /** 产品名里的「红利」不算收益条目，因此收益保护用的是这份去掉「红利」的清单。 */
    private val FUND_NAME_INCOME_WORDS: List<String> = CapitalRuleCatalog.FUND_NAME_INCOME_WORDS

    /**
     * 本金判定之后仍然认作「独立收益」的措辞（不含在产品名里的收益词）。
     *
     * 与 [FUND_NAME_INCOME_WORDS] 的区别：这里的词**不参与**产品名豁免，
     * 出现即说明是收益入账，不能把整笔当本金。
     */
    private val EXTRA_INCOME_WORDS = listOf("派息", "利息", "结息", "股息", "分红")

    /**
     * v0.8 朝朝宝本人互转动作词（与 [SelfTransferFilterSql.PHRASES] 保持一致）。
     *
     * 只收「转入/转出」的完整措辞：`朝朝宝申购`/`朝朝宝赎回` 仍按本金划转处理
     * （产品申赎不是账户间转账），避免把理财申赎语义混进本人互转。
     */
    private val SELF_TRANSFER_PHRASES: List<String> = CapitalRuleCatalog.SELF_TRANSFER_PHRASES

    /** 拆分字段判定用的朝朝宝动作词（只认转入/转出）。 */
    private val SELF_TRANSFER_ACTIONS: List<String> = CapitalRuleCatalog.SELF_TRANSFER_ACTIONS

    private val PURCHASE_PHRASES: List<String> = CapitalRuleCatalog.PURCHASE_PHRASES

    private val PURCHASE_ACTIONS: List<String> = CapitalRuleCatalog.PURCHASE_ACTIONS

    private val INCOME_CREDIT_PHRASES: List<String> = CapitalRuleCatalog.INCOME_CREDIT_PHRASES

    /** 银证/黄金账户流水的摘要没有统一产品列，单独列出明确的本金动作。 */
    private val INVESTMENT_TRANSFER_PHRASES: List<String> = CapitalRuleCatalog.INVESTMENT_TRANSFER_PHRASES

    /** 本金产品名（只在「商品说明」里出现时才参与第 4 条拆分字段判定）。 */
    private val PRODUCT_NAMES: List<String> = CapitalRuleCatalog.PRODUCT_NAMES

    /** 本金动作词（第 4 条拆分字段判定用；单出现不构成本金）。 */
    private val ACTION_WORDS: List<String> = CapitalRuleCatalog.ACTION_WORDS
}
