package com.relos.personalfinance.data

/**
 * v0.8：本人账户互转的**统一语义投影**（纯函数，无数据库/Android 依赖）。
 *
 * 为什么需要投影层：朝朝宝转入/转出在用户口径里就是「自己的钱在自己的账户之间移动」，
 * 但 v0.7 把它们只当成本金划转（[CapitalTransferRules]）。v0.8 要求：
 * - **个人收支**里朝朝宝转入/转出落进「本人互转排除桶」，而不是资金划转桶；
 * - **资金流水**里仍按原始方向计入，一笔都不丢；
 * - **原始事件与 `event_transfers` 一律不物理改写**：自动语义只在读取时投影出来，
 *   用户可以随时用 `NOT_SELF` 手动否认、也可以撤销（清除决定）回到自动语义；
 * - 列表筛选、统计分桶、界面标签**共用同一个**判定，避免三处各写一套规则。
 *
 * 判定优先级（保守）：
 * 1. 用户手动决定优先：`SELF` = 本人互转；`NOT_SELF` = 不是本人互转（**覆盖**自动语义，同时取消自动的「已排除」状态）；
 * 2. 没有手动决定时，才看自动语义：结构化摘要命中「朝朝宝转入/朝朝宝转出」→ 本人互转；
 *    摘要里是独立费用（手续费…）或独立收益（收益/利息…）时**不是**本人互转（真实收支）；
 * 3. 其余一律不是本人互转：普通「转账」、同名商户、金额/时间相同都不是证据。
 *
 * 排除规则（[excludedFromSummary]）：
 * - 勾选「排除本人互转」且用户手动 `SELF` → 两种口径都排除（v0.4/v0.6 既有契约不变）；
 * - 勾选「排除本人互转」且只有自动语义 → **只在个人收支口径排除**；资金流水口径仍按
 *   原始方向计入（用户要看的正是「钱实际怎么流动」）；
 * - 未勾选 → 不排除：个人收支口径下朝朝宝退回 v0.7 的资金划转桶（绝不虚增收支）。
 */
enum class SelfTransferSource {
    /** 用户手动写入 `event_transfers` 的决定。 */
    MANUAL,

    /** v0.8 自动语义：朝朝宝转入/转出视为本人账户互转（不落库）。 */
    AUTO_CHAOCHAOBAO,

    /** 没有本人互转语义。 */
    NONE,
}

/**
 * 一条记录当前的本人互转语义。
 *
 * @param manual 用户手动决定（`SELF` / `NOT_SELF` / null = 未决定）
 * @param autoReason 自动语义的中文理由（null = 没有自动语义）
 */
data class SelfTransferStatus(
    val manual: SelfTransferDecision? = null,
    val autoReason: String? = null,
    /** v0.13.33：手动决定的写入来源（[DeterminationOrigin]）；null = 没有手动决定。 */
    val origin: DeterminationOrigin? = null,
) {
    /** 手动决定来自升级前的旧数据（无法证明是用户亲手决定）：历史重算默认保护。 */
    val historical: Boolean get() = manual != null && origin == DeterminationOrigin.LEGACY_UNKNOWN

    /** 语义来源：手动决定优先于自动语义。 */
    val source: SelfTransferSource
        get() = when {
            manual != null -> SelfTransferSource.MANUAL
            autoReason != null -> SelfTransferSource.AUTO_CHAOCHAOBAO
            else -> SelfTransferSource.NONE
        }

    /** 是否按本人账户互转处理（`NOT_SELF` 可以否认自动语义）。 */
    val isSelf: Boolean
        get() = when (manual) {
            SelfTransferDecision.SELF -> true
            SelfTransferDecision.NOT_SELF -> false
            null -> autoReason != null
        }

    /** 只有自动语义（没有手动决定）时才为 true：这些记录的 `event_transfers` 仍是空的。 */
    val isAutomaticOnly: Boolean get() = manual == null && autoReason != null

    /**
     * v0.14.0（黄金用例 S02）：用户**亲手**否认过本人互转（`NOT_SELF` 且来源是 `MANUAL`）。
     *
     * 旧版本的自动规则也会写 `NOT_SELF`，与用户手写的无法区分；只有 `MANUAL` 才能证明
     * 「用户说了不是本人互转」，本金/理财语义据此让位
     * （见 [com.relos.personalfinance.data.AccountingContributionResolver.resolve] 第 6 步）。
     */
    val userRejectedSelfTransfer: Boolean
        get() = manual == SelfTransferDecision.NOT_SELF && origin == DeterminationOrigin.MANUAL

    /** 界面标签：说清来源，避免用户以为数据库被改写。 */
    val label: String?
        get() = when {
            manual == SelfTransferDecision.SELF -> "本人互转（你已确认）"
            manual == SelfTransferDecision.NOT_SELF -> null
            // Keep the machine-readable reason for compatibility with callers that
            // explain why the automatic projection was created.  User-facing
            // surfaces intentionally render this as the ordinary "本人互转" label.
            autoReason != null -> "本人互转（朝朝宝自动识别）"
            else -> null
        }

    /** 供解释面板使用的完整说明（null = 没有本人互转语义）。 */
    val explanation: String?
        get() = when {
            manual == SelfTransferDecision.SELF ->
                "你已确认这是本人账户互转：勾选排除时不计入日常收支，原始金额/方向未改动。"
            manual == SelfTransferDecision.NOT_SELF -> null
            autoReason != null -> "已按规则识别为本人互转，可在详情中取消；勾选排除时个人收支不计入，资金流水仍按原方向计入。"
            else -> null
        }
}

object SelfTransferProjection {
    /** 结构化摘要入口（唯一判定实现）。 */
    fun of(
        transactionType: String,
        product: String,
        manualDecision: String?,
        direction: String? = null,
        merchant: String = "",
        note: String = "",
        sourceCategory: String = "",
        paymentMethod: String = "",
    ): SelfTransferStatus = SelfTransferStatus(
        manual = SelfTransferDecision.fromIdOrNull(manualDecision),
        autoReason = run {
            val fields = RuleFields(
                merchant = merchant,
                product = product,
                note = note,
                transactionType = transactionType,
                sourceCategory = sourceCategory,
                paymentMethod = paymentMethod,
            )
            val incomeRule = AutoRuleRegistry.match(AutoRuleAction.INCOME, fields, direction)
            val expenseRule = AutoRuleRegistry.match(AutoRuleAction.EXPENSE, fields, direction)
            val selfRuleAllowed = incomeRule == null && expenseRule == null
            val customSelf = if (selfRuleAllowed) AutoRuleRegistry.match(AutoRuleAction.SELF_TRANSFER, fields, direction) else null
            customSelf?.let { "自动规则「${it.id}」：${it.description.ifBlank { it.action.label }}" }
                ?: (if (selfRuleAllowed) CapitalTransferRules.chaoChaoBaoSelfTransferReason(transactionType, product) else null)
                ?: (if (selfRuleAllowed) CapitalTransferRules.investmentPurchaseSelfTransferReason(
                    merchant = merchant,
                    product = product,
                    transactionType = transactionType,
                    note = note,
                    sourceCategory = sourceCategory,
                    paymentMethod = paymentMethod,
                    direction = direction,
                ) else null)
        },
    )

    fun of(event: EventWithProvenance): SelfTransferStatus = of(
        transactionType = event.transactionType,
        product = event.product,
        direction = event.direction,
        manualDecision = event.selfTransferDecision,
        merchant = event.merchant,
        note = event.note,
        sourceCategory = event.sourceCategory,
        paymentMethod = event.paymentMethod,
    ).withDecisionOrigin(event.selfTransferOrigin)

    fun of(row: TransactionSummaryRow): SelfTransferStatus = of(
        transactionType = row.transactionType,
        product = row.product,
        direction = row.direction,
        manualDecision = row.selfTransferDecision,
        merchant = row.merchant,
        note = row.note,
        sourceCategory = row.sourceCategory,
        paymentMethod = row.paymentMethod,
    ).withDecisionOrigin(row.selfTransferOrigin)

    /**
     * 统计/汇总热路径复用 [RowRuleContext] 的等价入口：
     * - 已有手动决定时无需再跑自动规则（手动决定完全覆盖 isSelf/source/excludedFromSummary）；
     * - 无手动决定时复用同一行已经算好的 income/expense 规则与 RuleFields，避免重复匹配。
     */
    internal fun ofInternal(ctx: RowRuleContext): SelfTransferStatus {
        val row = ctx.row
        val manual = SelfTransferDecision.fromIdOrNull(row.selfTransferDecision)
        if (manual != null) {
            return SelfTransferStatus(manual = manual, autoReason = null)
                .withDecisionOrigin(row.selfTransferOrigin)
        }
        val selfRuleAllowed = ctx.incomeRule == null && ctx.expenseRule == null
        val autoReason = if (!selfRuleAllowed) {
            null
        } else {
            val customSelf = AutoRuleRegistry.match(AutoRuleAction.SELF_TRANSFER, ctx.fields, row.direction)
            customSelf?.let { "自动规则「${it.id}」：${it.description.ifBlank { it.action.label }}" }
                ?: CapitalTransferRules.chaoChaoBaoSelfTransferReason(row.transactionType, row.product)
                ?: CapitalTransferRules.investmentPurchaseSelfTransferReason(
                    fields = ctx.fields,
                    direction = row.direction,
                    explicitIncome = ctx.explicitIncome,
                    explicitExpense = ctx.explicitExpense,
                )
        }
        return SelfTransferStatus(manual = null, autoReason = autoReason)
    }

    /**
     * v0.13.33：把「决定的写入来源」带进语义投影。
     *
     * - 没有手动决定 → 原样返回；
     * - 历史遗留（来源缺失或 `LEGACY_UNKNOWN`）→ 原样返回，但 [SelfTransferStatus.historical] 为 true，
     *   历史重算只能把它列为待确认，**不得**自动改写成其它值；
     * - 只有新代码明确写入 `AUTO` 的决定才允许被规则重算替换（见历史重算的 SELF_TRANSFER_RULE 模块）。
     */
    fun SelfTransferStatus.withDecisionOrigin(origin: String?): SelfTransferStatus {
        val manual = manual ?: return this
        val resolved = DeterminationOrigin.fromIdOrLegacy(origin)
        return copy(origin = resolved)
    }

    /**
     * 这条记录在当前口径下是否被「排除本人互转」排除（只有勾选时可能为 true）。
     *
     * 手动 `SELF`：两种口径都排除（既有契约）；
     * 自动朝朝宝：**只在个人收支口径**排除，资金流水仍按原方向计入。
     */
    fun excludedFromSummary(
        status: SelfTransferStatus,
        excludeSelfTransfers: Boolean,
        mode: SummaryMode,
    ): Boolean {
        if (!excludeSelfTransfers || !status.isSelf) return false
        // v0.14.0：用户手动说「不是本人互转」时，自动规则（朝朝宝/基金申赎）的
        // 「已排除」状态必须一起作废，否则用户的选择只是在标签上生效、金额照旧不计。
        if (status.source == SelfTransferSource.MANUAL && status.manual == SelfTransferDecision.NOT_SELF) return false
        return when (status.source) {
            SelfTransferSource.MANUAL -> true
            SelfTransferSource.AUTO_CHAOCHAOBAO -> mode == SummaryMode.PERSONAL
            SelfTransferSource.NONE -> false
        }
    }

    /** 「只看本人互转」筛选的纯谓词（列表 SQL 用同一套粗粒度条件，见 [SelfTransferFilterSql]）。 */
    fun matchesSelfOnly(status: SelfTransferStatus, selfOnly: Boolean): Boolean =
        !selfOnly || status.isSelf

    /** 解释文本：为什么这笔被排除 / 为什么没有被排除。 */
    fun exclusionReason(
        status: SelfTransferStatus,
        excludeSelfTransfers: Boolean,
        mode: SummaryMode,
    ): String? = when {
        excludedFromSummary(status, excludeSelfTransfers, mode) && status.source == SelfTransferSource.MANUAL ->
            "已按你的确认排除本人互转，不计入${if (mode == SummaryMode.PERSONAL) "收支" else "流水"}"
        excludedFromSummary(status, excludeSelfTransfers, mode) ->
            "朝朝宝转入/转出按本人互转排除，不计入个人收支；资金流水仍按原方向计入"
        status.isAutomaticOnly && mode == SummaryMode.CASH_FLOW ->
            "资金流水口径保留原始方向，不因本人互转语义被删除"
        status.isAutomaticOnly && !excludeSelfTransfers ->
            "未勾选排除本人互转：个人收支按资金划转单列，不虚增收入/支出"
        else -> null
    }
}

/**
 * 列表「只看本人互转」筛选在 SQL 侧使用的**粗粒度**条件（与
 * [SelfTransferProjection.matchesSelfOnly] 同一语义的超集）。
 *
 * 之所以放在 SQL：列表、条数与汇总必须用完全相同的筛选条件（不能只在 UI 内存过滤）。
 * SQL 只做动作词匹配（朝朝宝转入/转出），独立费用/收益例外（`朝朝宝转出手续费` 等）
 * 留给解释层判定，因此筛选结果可能比汇总的本人互转桶多出这些费用行，**不会少**。
 */
object SelfTransferFilterSql {
    /** 朝朝宝本人互转的动作词（与 [CapitalTransferRules] 自动语义使用同一组措辞）。 */
    val PHRASES: List<String> = listOf(
        "朝朝宝转入", "转入朝朝宝", "朝朝宝转出", "转出朝朝宝",
    )
}
