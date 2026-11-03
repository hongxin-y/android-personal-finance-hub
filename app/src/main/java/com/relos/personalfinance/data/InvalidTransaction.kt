package com.relos.personalfinance.data

import java.math.BigDecimal
import java.util.Locale

/**
 * 用户对「无效交易」的决定。与 [SelfTransferDecision] 同构：没有行 = 未决定。
 */
enum class InvalidTransactionDecision {
    /** 账单里没有成交、也没有匹配到退款，不计入收支。 */
    INVALID,

    /** 用户明确否认：这笔照常计入收支，且不会被下一次一键识别改回无效。 */
    VALID,
    ;

    companion object {
        fun fromIdOrNull(id: String?): InvalidTransactionDecision? =
            entries.firstOrNull { it.name == id }
    }
}

/**
 * 一键识别无效交易的结果（供界面给出可核对的一句话结论）。
 *
 * - [markedCount]：本次新标为无效的条数；
 * - [skippedValidCount]：已被用户显式标为「有效」而跳过的条数（用户决定优先）；
 * - [linkedRefundCount]：状态未成交但**已匹配到退款**、因而不算无效的条数。
 */
data class InvalidDetectionResult(
    val markedCount: Int = 0,
    val skippedValidCount: Int = 0,
    val linkedRefundCount: Int = 0,
) {
    val hasChange: Boolean get() = markedCount > 0

    /** 给界面/维护记录共用的一句话结论。 */
    fun summary(): String = when {
        markedCount > 0 && skippedValidCount > 0 ->
            "已标记 $markedCount 笔无效交易；另有 $skippedValidCount 笔你曾标为有效，已跳过。"
        markedCount > 0 ->
            "已标记 $markedCount 笔无效交易（状态未成交且没有匹配到退款）。"
        skippedValidCount > 0 ->
            "没有新的无效交易：$skippedValidCount 笔你曾标为有效，已跳过。"
        linkedRefundCount > 0 ->
            "没有新的无效交易：未成交的 $linkedRefundCount 笔都已匹配到退款，按净额抵扣处理。"
        else -> "没有找到需要标记的无效交易。"
    }
}

/**
 * v0.13.4「无效交易」语义（用户反馈：交易关闭的单也被算进收支）。
 *
 * 为什么需要它：支付宝/微信把**已退款的原订单**导出成「交易关闭」，绝大多数这类记录不是
 * 真实消费，而是「先扣款、后退款」的中间态。本应用历史上只在状态是明确的完成措辞时才
 * 计入收支（`StatementFlowEligibility`），但两个缺口让「交易关闭」漏进统计：
 *
 * 1. 解析器把「交易关闭」原单的 eventType 直接留成 `TRANSACTION`（只有状态里带「退款」
 *    字样的那行才是 `REFUND`），于是原单与退款行都算「可信流水」；
 * 2. 真正把两者连起来依赖「已确认的退款关联」，而候选规则要求**同标准店名**——真实
 *    账单里交易对方是脱敏的（`星冠**店`、`zo**9`），这个证据根本不存在，于是退款永远
 *    配不上，原单就一直按支出计。
 *
 * 本文件提供纯函数判定，供「一键识别无效交易」与候选补强共用：
 *
 * - 只有 `status` 明确是**未完成/未成交**措辞（交易关闭、已关闭、交易取消、已撤销、
 *   交易失败…）才可能是无效交易，`交易成功` / `支付成功` / `等待确认收货` 一律不碰；
 * - 「退款匹配不到才算」由调用方保证：已被退款关联覆盖的记录不算无效，它们本来就已经
 *   在净额口径里抵扣掉了，再标一次无效就会重复扣减。
 */
object InvalidTransactionRules {
    /**
     * v0.14（规格 §5.3）：本规则表的版本号。
     *
     * v1 = 「交易关闭 + 有还款字样」即可判无效（`信用借还` 大类曾参与命中）；
     * v2 = 收紧：`信用借还` 不再是付款证据，只有原始状态明确未成交才算候选。
     * 自动写下的 `event_validity` 会带上这个版本，历史重算据此识别「旧规则误判」。
     */
    const val RULE_VERSION = "invalid-v2"

    /** 该决定串是否表示「已标为无效」（唯一的判定入口，UI 与仓库都走这里）。 */
    fun isInvalid(decision: String?): Boolean =
        decision == InvalidTransactionDecision.INVALID.name

    /** 该决定串是否表示「用户明确否认无效」。 */
    fun isValid(decision: String?): Boolean =
        decision == InvalidTransactionDecision.VALID.name

    /** 明确表示「这笔交易没有成交」的状态措辞（逐字/包含匹配，全部是原始账单用词）。 */
    private val NOT_COMPLETED_STATUS = listOf(
        "交易关闭", "已关闭", "关闭", "交易取消", "已取消", "取消",
        "已撤销", "撤销", "交易失败", "支付失败", "已失效", "失效",
    )

    /** 明确表示「已经成交」的状态措辞：这些即使包含上面的词也优先视为有效。 */
    private val COMPLETED_STATUS = listOf(
        "交易成功", "支付成功", "退款成功", "已退款", "已收钱", "收款成功",
        "转账成功", "充值成功", "提现成功", "代付成功", "还款成功", "已完成",
        "等待确认收货", "已发货", "已收货", "已存入零钱", "已领取", "已到账",
    )

    /** 识别理由里用到的动作词：账单明确说是退款或转账时，关闭不等于「没花钱」。 */
    private val MONEY_MOVEMENT_WORDS = listOf("退款", "退回", "转账", "还款", "赎回", "卖出", "转入", "转出")

    /**
     * v0.13.18：还款类语义。账单把「已结清的额度」写成 `交易关闭`，
     * 但钱是真的扣走了，不能当成「没成交的订单」清理掉。
     *
     * v0.14（规格 §3.2 陷阱一）：**「信用借还」已移出白名单**。它是支付宝的**大类名称**，
     * 不代表具体这笔钱一定动过 —— 真实的「美团金融 ¥2,596.52 交易关闭」就挂着这个分类，
     * 而用户已确认该笔支付取消、没有扣款。大类文案不能单独当「资金已发生」的证据；
     * 「关闭却已付款」的那类记录由资金证据 / 银行流水还原（见 [PostingFactResolver]）。
     */
    private val REPAYMENT_WORDS = listOf(
        "还款", "还信用卡", "月付", "信用卡还", "主动还款", "自动还款",
        "repay", "还款成功",
    )

    /** 状态是否明确「未成交」。 */
    fun isNotCompletedStatus(status: String): Boolean {
        val text = status.trim()
        if (text.isEmpty()) return false
        // 先看完成措辞：`退款成功` 里没有任何关闭词，但 `交易关闭` 与 `关闭成功` 都可能出现，
        // 这里让完成白名单优先，避免把「已关闭但退款成功」误判为无效。
        if (COMPLETED_STATUS.any { text.contains(it) }) return false
        return NOT_COMPLETED_STATUS.any { text.contains(it) }
    }

    /**
     * 事件是否「候选无效」：状态未成交、方向是支出、且没有退款/转账/还款语义。
     *
     * - 方向不是 `OUT` 的一律返回 false（退款入账、本金划转的关闭行由各自口径处理）；
     * - 已经确认退款关联的记录由调用方排除（见 [isUnmatchedClosedPayment]）。
     *
     * v0.13.19 口径变更（用户标准：「所有外部系统都要算支出」）：
     * 「交易关闭」**不再是**判无效的理由。支付宝把「付过款又退回」的订单也导出成
     * `交易关闭`（真实账单 37 笔关闭单里 33 笔都能配上一笔同订单号的退款），
     * 只看状态会把真实花过的钱整笔丢掉。真正「钱没动」的只有一个可靠信号：
     * 账单自己写明 **`不计收支`**（方向 `UNKNOWN`）—— 这类记录本来就不计收支，
     * 不需要清理；仍需清理的是「支出 + 关闭 + 确定没有退款」这种残留行。
     *
     * 保留足够强的判据，避免误伤：
     * 1. 状态必须是明确的未成交措辞（[isNotCompletedStatus]）；
     * 2. 必须没有任何退款 / 还款 / 转账语义（后面几条）；
     * 3. 用户规则显式定性过的记录不碰。
     */
    fun isCandidate(
        direction: String,
        status: String,
        eventType: String = "",
        merchant: String = "",
        product: String = "",
        transactionType: String = "",
        sourceCategory: String = "",
        paymentMethod: String = "",
        note: String = "",
    ): Boolean {
        if (direction != "OUT") return false
        if (!isNotCompletedStatus(status)) return false
        // 事件本身就是退款 / 交易类型或分类写着退款：这是退款流水，不是「没花钱的订单」。
        if (eventType == RefundRecognition.REFUND_TYPE) return false
        if (RefundRecognition.isRefundTypeWording(transactionType)) return false
        if (RefundRecognition.isRefundTypeWording(sourceCategory)) return false
        if (RefundRecognition.hasRefundLabel(merchant) || RefundRecognition.hasRefundLabel(product)) return false
        // v0.13.18：还款类流水即使状态是「交易关闭」也不是「没成交」。
        //
        // 起因：`美团金融 -2596.52 交易关闭`（商品「美团订单-【美团月付】主动还款2026年5月账单」、
        // 分类「信用借还」）被一键识别抓成无效交易。月付/信用卡/花呗的「还款」是**真的扣了钱**，
        // 只是账单把状态写成「交易关闭」（额度已结清）。这类记录必须留在账上。
        if (hasRepaymentWording(merchant, product, transactionType, sourceCategory)) return false
        // v0.13.18：用户用自定义规则显式声明过性质的记录，不再自动判无效。
        //
        // 规则优先级：用户明确说的 > 内置推断。支出规则说明「这是真实支出」，
        // 本人互转规则说明「这是账户间划转」，两者都不是「无效交易」。
        if (matchesUserPropertyRule(
                merchant = merchant,
                product = product,
                transactionType = transactionType,
                note = note,
                sourceCategory = sourceCategory,
                paymentMethod = paymentMethod,
            )
        ) {
            return false
        }
        return true
    }

    /**
     * 还款 / 信用账还款语义：这些流水「钱是真的动了」，不该被判为无效交易。
     *
     * 覆盖支付宝「【美团月付】主动还款」「花呗自动还款」「信用卡还款」、
     * 招行「信用卡还款」「美团月付还款」。**分类「信用借还」不再算数**（见 [REPAYMENT_WORDS]）：
     * 它是支付宝的大类名，取消掉的支付也挂着它。
     */
    private fun hasRepaymentWording(
        merchant: String,
        product: String,
        transactionType: String,
        sourceCategory: String,
    ): Boolean {
        // v0.14（规格 §3.2）：分类是「大类名称」，只有交易对方 / 商品 / 交易类型这三处
        // 描述**这笔交易本身**的文字才能当还款证据。
        val text = listOf(merchant, product, transactionType)
            .joinToString(" ")
            .lowercase()
        if (text.isBlank()) return false
        return REPAYMENT_WORDS.any { text.contains(it) }
    }

    /**
     * 是否被用户规则显式定性（本人互转 / 支出）。
     * 只认这两种动作：[AutoRuleAction.INCOME] 在 `direction == "OUT"` 的语境下不成立，
     * 因此不在这里参与。
     */
    private fun matchesUserPropertyRule(
        merchant: String,
        product: String,
        transactionType: String,
        note: String,
        sourceCategory: String,
        paymentMethod: String,
    ): Boolean {
        val fields = RuleFields(
            merchant = merchant,
            product = product,
            note = note,
            transactionType = transactionType,
            sourceCategory = sourceCategory,
            paymentMethod = paymentMethod,
        )
        return AutoRuleRegistry.match(AutoRuleAction.EXPENSE, fields) != null ||
            AutoRuleRegistry.match(AutoRuleAction.SELF_TRANSFER, fields) != null
    }

    fun isCandidate(event: EventWithProvenance): Boolean = isCandidate(
        direction = event.direction,
        status = event.status,
        eventType = event.eventType,
        merchant = event.merchant,
        product = event.product,
        transactionType = event.transactionType,
        sourceCategory = event.sourceCategory,
        paymentMethod = event.paymentMethod,
        note = event.note,
    )

    fun isCandidate(row: TransactionSummaryRow): Boolean = isCandidate(
        direction = row.direction,
        status = row.status,
        eventType = row.eventType,
        merchant = row.merchant,
        product = row.product,
        transactionType = row.transactionType,
        sourceCategory = row.sourceCategory,
        paymentMethod = row.paymentMethod,
        note = row.note,
    )

    /**
     * 「退款匹配不到」的判定：必须是候选，且**没有**被任何已确认退款关联覆盖。
     *
     * @param linkedRefundAmount 该笔记录作为原付款时已确认的退款合计（没有关联时为 0）。
     */
    fun isUnmatchedClosedPayment(candidate: Boolean, linkedRefundAmount: BigDecimal): Boolean =
        candidate && linkedRefundAmount.signum() <= 0

    /** 无需人工判断就能确定的指派理由（界面与审计日志共用同一句话）。 */
    fun autoDetectReason(event: EventWithProvenance): String = "状态「${event.status.trim()}」且没有匹配到退款"

    // ------------------------------------------------------- 候选补强：订单号证据

    /**
     * 订单号证据：退款与原付款共用同一订单号根（支付宝把退款流水写成
     * `<原订单号>_<退款流水号>`），且金额一致。
     *
     * 为什么需要它：真实支付宝账单里交易对方永远是脱敏的 `星冠**店`，同店名匹配基本失效；
     * 唯一稳定的证据是订单号 + 金额 + 时间。这条证据只作为**追加**候选来源，不替代
     * 既有规则（同店名仍然可以匹配）。
     */
    fun sameOrderRoot(paymentNativeId: String?, refundNativeId: String?): Boolean {
        val payment = orderRoot(paymentNativeId) ?: return false
        val refund = orderRoot(refundNativeId) ?: return false
        return payment == refund
    }

    /** 订单号根：去掉 `_退款流水号` 之后的部分；空号/占位符返回 null。 */
    fun orderRoot(nativeId: String?): String? {
        val text = nativeId?.trim()?.trimEnd('\t')?.trim().orEmpty()
        if (text.isEmpty()) return null
        if (text in PLACEHOLDER_IDS) return null
        val root = text.substringBefore('_').trim()
        return root.ifEmpty { null }
    }

    /** 平台展示名：理由里要写清「同订单号」，不能让用户以为按金额猜出来的。 */
    fun providerLabel(providerId: String): String = when (providerId) {
        ProviderKey.CMB.name -> "招商银行"
        ProviderKey.WECHAT.name -> "微信支付"
        else -> "支付宝"
    }

    fun normalizeId(text: String?): String = text?.trim()?.trimEnd('\t')?.trim()?.lowercase(Locale.ROOT).orEmpty()

    private val PLACEHOLDER_IDS = setOf("-", "--", "—", "/", "无", "空", "0", "null", "N/A", "未知")
}
