package com.relos.personalfinance.data

/**
 * 「本人互转」在列表 / 笔数 / 汇总 / 统计里的可见性。
 *
 * 这是**三态**而不是一个开关：审计文档 §9.1 指出，把「只看互转」与「排除互转」
 * 塞进同一个 [Boolean] 会产生两个互相矛盾的真相来源 ——
 * `TransactionFilters.selfTransferOnly` 与 `MainViewModel.excludeSelfTransfers`
 * 各自持久化、各自影响不同的数字，用户看到的条数与金额因此对不上。
 *
 * 现在两者合并成同一个枚举，天然互斥：任何时刻只可能是三者之一。
 */
enum class SelfTransferVisibility(val label: String, val shortLabel: String) {
    /** 不按本人互转筛选：全部交易都在列表里（互转仍带徽章）。 */
    ALL("显示全部交易", "全部"),

    /** 只看本人互转（含规则建议与手动标记）。 */
    ONLY("只看本人互转", "仅互转"),

    /** 隐藏本人互转：列表、笔数、汇总、统计同时生效。 */
    HIDE("隐藏本人互转", "排除互转"),
    ;

    companion object {
        /** 只接受契约内的稳定 ID；未知值回退到 [ALL]（不猜、不炸）。 */
        fun fromIdOrNull(id: String?): SelfTransferVisibility? =
            entries.firstOrNull { it.name == id }

        fun fromIdOrDefault(id: String?): SelfTransferVisibility = fromIdOrNull(id) ?: ALL
    }
}

/**
 * 「退款」在列表 / 笔数里的呈现方式。
 *
 * - [RAW_ALL]：原始退款行独立出现，原消费显示原额（不折叠）；
 * - [NET_FOLD]：已匹配的退款**折叠**进原消费（原消费显示净支出），全额退款整组隐藏；
 * - [REFUND_ONLY]：只看已匹配的退款行。
 *
 * 关键约束（审计 P0-02 / P0-10）：这三种语义必须由**同一套 SQL 谓词**决定，
 * 列表、`matchingCount`、汇总、统计都走它，禁止在 Kotlin 展示层再过滤一遍，
 * 否则「先 LIMIT 后过滤」会让前 200 笔全被隐藏时无法继续加载。
 */
enum class RefundVisibility(val label: String, val shortLabel: String) {
    RAW_ALL("显示原始退款行", "原始"),
    NET_FOLD("按净额折叠退款", "净额"),
    REFUND_ONLY("只看已匹配退款", "仅退款"),
    ;

    /** 传给 SQL 的稳定整数（0/1/2），避免把枚举名散落进查询。 */
    val sqlMode: Int
        get() = when (this) {
            RAW_ALL -> 0
            NET_FOLD -> 1
            REFUND_ONLY -> 2
        }

    /** 是否折叠（隐藏退款行、原消费折净、全额退款整组隐藏）。 */
    val folds: Boolean get() = this == NET_FOLD

    companion object {
        fun fromIdOrNull(id: String?): RefundVisibility? = entries.firstOrNull { it.name == id }

        fun fromIdOrDefault(id: String?): RefundVisibility = fromIdOrNull(id) ?: RAW_ALL

        fun fromSqlMode(mode: Int): RefundVisibility =
            entries.firstOrNull { it.sqlMode == mode } ?: RAW_ALL
    }
}

/**
 * 「无效交易」在列表 / 笔数 / 汇总 / 统计里的可见性（v0.13.4）。
 *
 * 与「本人互转」「退款」同构的三态，而不是一个「隐藏无效」开关：
 *
 * - [SHOW_ALL]：全部显示（默认）。被标为无效的记录照常出现在列表里，只是带「无效」标签，
 *   用户可以随时在详情里改回来 —— 默认隐藏等于让用户无法找回自己误标的东西；
 * - [HIDE_INVALID]：隐藏无效交易：列表、笔数、汇总卡、统计同时生效；
 * - [ONLY_INVALID]：只看无效交易（整理页核对用）。
 */
enum class ValidityVisibility(val label: String, val shortLabel: String) {
    SHOW_ALL("显示全部交易", "全部"),
    HIDE_INVALID("隐藏无效交易", "排除无效"),
    ONLY_INVALID("只看无效交易", "仅无效"),
    ;

    /** 传给 SQL 的稳定整数，与 `LedgerSql.VALIDITY_MODE_*` 一一对应。 */
    val sqlMode: Int
        get() = when (this) {
            SHOW_ALL -> 0
            HIDE_INVALID -> 1
            ONLY_INVALID -> 2
        }

    companion object {
        fun fromIdOrNull(id: String?): ValidityVisibility? = entries.firstOrNull { it.name == id }

        fun fromIdOrDefault(id: String?): ValidityVisibility = fromIdOrNull(id) ?: SHOW_ALL
    }
}

/**
 * v0.15：用户在列表里「隐藏此交易」之后的可见性（规格「列表可见性」第 5 条）。
 *
 * 与 [SelfTransferVisibility] / [ValidityVisibility] 同构的三态，但**语义完全不同**：
 * 它只决定「账单列表显示哪些行」，不参与任何金额计算 —— 隐藏一条记录不会改变
 * 总收入、总支出、分类统计、退款净额，也不会让历史重算改变结论（规格第 4 条）。
 *
 * 默认 [HIDE_HIDDEN]：升级到这一版时还没有任何记录被隐藏，所以旧版列表行为不变
 * （规格第 7 条「避免升级后大量记录突然消失」）；用户主动隐藏之后，默认列表就不再显示它。
 */
enum class HiddenVisibility(val label: String, val shortLabel: String) {
    /** 显示全部交易，包括用户隐藏过的（隐藏只影响默认视图，随时能找回）。 */
    SHOW_ALL("显示全部交易（含已隐藏）", "全部"),

    /** 默认：隐藏用户手动隐藏的交易。 */
    HIDE_HIDDEN("隐藏已隐藏的交易", "排除隐藏"),

    /** 只看已隐藏的交易（找回 / 批量恢复用）。 */
    ONLY_HIDDEN("只看已隐藏的交易", "仅隐藏"),
    ;

    /** 传给 SQL 的稳定整数，与 `LedgerSql.HIDDEN_MODE_*` 一一对应。 */
    val sqlMode: Int
        get() = when (this) {
            SHOW_ALL -> 0
            HIDE_HIDDEN -> 1
            ONLY_HIDDEN -> 2
        }

    companion object {
        fun fromIdOrNull(id: String?): HiddenVisibility? = entries.firstOrNull { it.name == id }

        fun fromIdOrDefault(id: String?): HiddenVisibility = fromIdOrNull(id) ?: HIDE_HIDDEN
    }
}

/**
 * 交易显示规则的单源状态（审计 §9.1 `LedgerViewOptions`）。
 *
 * 一份实例同时驱动：交易列表、匹配笔数、收支汇总卡、统计页、图表。
 * UI 只能通过 [withSelfTransfer] / [withRefund] / [withValidity] 生成新实例，
 * 不允许各页面各存一份布尔。
 */
data class LedgerViewOptions(
    val selfTransfer: SelfTransferVisibility = SelfTransferVisibility.ALL,
    val refund: RefundVisibility = RefundVisibility.RAW_ALL,
    val validity: ValidityVisibility = ValidityVisibility.SHOW_ALL,
    /** v0.15：手动隐藏交易的可见性（纯展示，不影响金额）。 */
    val hidden: HiddenVisibility = HiddenVisibility.HIDE_HIDDEN,
    /** v0.15：是否隐藏「不计入个人收支」的交易（按统计口径判定，不是按商户名匹配）。 */
    val hideNonContributing: Boolean = false,
) {
    /** 供既有 SQL / 汇总器使用的派生布尔（与 [selfTransfer] 永远一致）。 */
    val excludeSelfTransfers: Boolean get() = selfTransfer == SelfTransferVisibility.HIDE

    /** 供既有 SQL 使用的派生布尔（与 [selfTransfer] 永远一致）。 */
    val selfTransferOnly: Boolean get() = selfTransfer == SelfTransferVisibility.ONLY

    /** 退款折叠是否开启（等价于旧 `excludeReconciledRefunds`）。 */
    val excludeReconciledRefunds: Boolean get() = refund.folds

    /** 只看退款。 */
    val refundOnly: Boolean get() = refund == RefundVisibility.REFUND_ONLY

    /** 是否隐藏无效交易（v0.13.4）。 */
    val excludeInvalid: Boolean get() = validity == ValidityVisibility.HIDE_INVALID

    /** 是否只看无效交易（v0.13.4）。 */
    val invalidOnly: Boolean get() = validity == ValidityVisibility.ONLY_INVALID

    /** v0.15：是否排除用户手动隐藏的交易（默认）。 */
    val excludeHidden: Boolean get() = hidden == HiddenVisibility.HIDE_HIDDEN

    /** v0.15：是否只看手动隐藏的交易。 */
    val hiddenOnly: Boolean get() = hidden == HiddenVisibility.ONLY_HIDDEN

    /** v0.15：传给 SQL 的列表可见性模式。 */
    val hiddenMode: Int get() = hidden.sqlMode

    /** 是否有任何一条非默认规则（用于「一键重置」按钮的可用态）。 */
    val isDefault: Boolean get() = this == DEFAULT

    /** 交易显示规则的一行摘要（抽屉标题、诊断行复用）。 */
    fun describe(): String = buildString {
        append(selfTransfer.shortLabel)
        append(" · ")
        append(refund.shortLabel)
        if (validity != ValidityVisibility.SHOW_ALL) {
            append(" · ")
            append(validity.shortLabel)
        }
        if (hidden != HiddenVisibility.HIDE_HIDDEN) {
            append(" · ")
            append(hidden.shortLabel)
        }
        if (hideNonContributing) {
            append(" · 不含非收支")
        }
    }

    fun withSelfTransfer(value: SelfTransferVisibility): LedgerViewOptions =
        copy(selfTransfer = value)

    fun withRefund(value: RefundVisibility): LedgerViewOptions = copy(refund = value)

    fun withValidity(value: ValidityVisibility): LedgerViewOptions = copy(validity = value)

    /** v0.15：设置手动隐藏交易的可见性。 */
    fun withHidden(value: HiddenVisibility): LedgerViewOptions = copy(hidden = value)

    /** v0.15：开关「隐藏不计入个人收支的交易」显示规则。 */
    fun withHideNonContributing(value: Boolean): LedgerViewOptions =
        copy(hideNonContributing = value)

    /**
     * 自适应切换：从 [HIDE] 再点一次互转 Chip 回到 [ALL]，[ONLY] 再点一次也回到 [ALL]。
     * 这样 Chip 是「按一下筛选、再按一下取消」，而不是要求用户记住两种布尔。
     */
    fun toggleSelfTransfer(value: SelfTransferVisibility): LedgerViewOptions =
        copy(selfTransfer = if (selfTransfer == value) SelfTransferVisibility.ALL else value)

    fun toggleRefund(value: RefundVisibility): LedgerViewOptions =
        copy(refund = if (refund == value) RefundVisibility.RAW_ALL else value)

    fun toggleValidity(value: ValidityVisibility): LedgerViewOptions =
        copy(validity = if (validity == value) ValidityVisibility.SHOW_ALL else value)

    /** v0.15：再点一次同一个 Chip 回到默认（排除已隐藏）。 */
    fun toggleHidden(value: HiddenVisibility): LedgerViewOptions =
        copy(hidden = if (hidden == value) HiddenVisibility.HIDE_HIDDEN else value)

    /** v0.15：开关式切换「隐藏不计入个人收支的交易」。 */
    fun toggleHideNonContributing(): LedgerViewOptions =
        copy(hideNonContributing = !hideNonContributing)

    companion object {
        val DEFAULT = LedgerViewOptions()

        /** 从持久化字符串还原：先读新键，读不到再兼容旧布尔键。 */
        fun restore(
            selfTransferId: String?,
            refundId: String?,
            legacyExcludeSelf: Boolean? = null,
            legacyExcludeRefund: Boolean? = null,
            validityId: String? = null,
            hiddenId: String? = null,
            hideNonContributing: Boolean = false,
        ): LedgerViewOptions {
            val self = SelfTransferVisibility.fromIdOrNull(selfTransferId)
                ?: when (legacyExcludeSelf) {
                    true -> SelfTransferVisibility.HIDE
                    false -> SelfTransferVisibility.ALL
                    null -> SelfTransferVisibility.ALL
                }
            val refund = RefundVisibility.fromIdOrNull(refundId)
                ?: when (legacyExcludeRefund) {
                    true -> RefundVisibility.NET_FOLD
                    false -> RefundVisibility.RAW_ALL
                    null -> RefundVisibility.RAW_ALL
                }
            return LedgerViewOptions(
                selfTransfer = self,
                refund = refund,
                validity = ValidityVisibility.fromIdOrDefault(validityId),
                hidden = HiddenVisibility.fromIdOrDefault(hiddenId),
                hideNonContributing = hideNonContributing,
            )
        }
    }
}

/**
 * 展示层判定：这一行在给定的退款可见性下是否需要在列表里折叠掉。
 *
 * **仅作说明与测试锚点用**：生产路径的过滤在 SQL（`FinanceDatabase` 的
 * `REFUND_VISIBILITY_PREDICATE`）里，本函数必须与那条 SQL 语义一致；
 * 任何「再加一层客户端过滤」的写法都会重新引入 P0-02/P0-10。
 */
fun isRowFoldedByRefundRule(
    options: LedgerViewOptions,
    isLinkedRefundRow: Boolean,
    hasFullRefundOffset: Boolean,
): Boolean = when (options.refund) {
    RefundVisibility.RAW_ALL -> false
    RefundVisibility.NET_FOLD -> isLinkedRefundRow || hasFullRefundOffset
    RefundVisibility.REFUND_ONLY -> !isLinkedRefundRow
}
