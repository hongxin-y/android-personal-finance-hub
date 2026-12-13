package com.relos.personalfinance.data

import java.util.Locale

/**
 * 跨来源同笔（钱包 ↔ 招商银行）的**支付语义**判定（纯函数，无数据库/Android 依赖）。
 *
 * 为什么需要它：钱包记录的商户名是店铺，招行流水的交易对方可能是「支付宝」「财付通」
 * 或另一个名称，**商户名相等不能作为硬条件**；但也不能因此把两笔不同的消费按金额配对。
 * 这里只回答一个问题：这两份记录在支付语义上是否可能描述同一次资金移动。
 *
 * 判定口径（全部来自账单原文，不做推断）：
 * 1. 钱包记录的支付方式/交易类型/备注明确写了招商银行（或与招行流水相同的卡尾号）；
 * 2. 或招行流水的摘要/交易类型/备注明确写了支付宝/微信/财付通（且不能是另一个钱包品牌）；
 * 3. 钱包记录明确写了其他银行卡、余额、零钱、余额宝、花呗等**非招行来源**时，判为冲突；
 * 4. 招行流水明确写了与钱包品牌不同的另一个钱包（如招行写「支付宝」而钱包是微信）时，判为冲突；
 * 5. 两边都没有可核对的支付语义时返回 [SourcePaymentMatch.UNKNOWN]，**不自动匹配**。
 *
 * 只读展示字段，绝不写回任何原始金额/方向/状态/指纹/商户。
 */
object SourceSemantics {
    /** 支付语义判定结果。 */
    enum class SourcePaymentMatch {
        /** 至少一侧能证明这次扣款经过该钱包/招行，且没有冲突线索。 */
        MATCH,

        /** 没有足够的支付语义线索：不自动配对，也不声称「同一笔」。 */
        UNKNOWN,

        /** 明确指向另一个资金来源（其他银行卡/余额/零钱/另一个钱包），不能配对。 */
        CONFLICT,
    }

    private val CMB_MARKERS = listOf("招商银行", "招行", "一卡通", "cmb")

    /**
     * 其他常见银行/支付来源。出现这些字样且没有同时出现招商银行时，钱包记录的资金
     * 来源不是招行，不能和招行扣款自动配对。
     *
     * 只用于**钱包侧**的支付方式/交易类型/备注，避免把商户名里的银行字样当成来源。
     */
    private val OTHER_BANK_MARKERS = listOf(
        "工商银行", "工行", "建设银行", "建行", "农业银行", "农行", "中国银行", "中行",
        "交通银行", "交行", "邮储银行", "邮政储蓄", "邮储", "浦发银行", "浦发",
        "中信银行", "中信", "民生银行", "民生", "兴业银行", "兴业", "光大银行", "光大",
        "平安银行", "广发银行", "广发", "华夏银行", "华夏", "北京银行", "上海银行",
        "宁波银行", "江苏银行", "浙商银行", "浙商", "恒丰银行", "渤海银行", "渤海",
        "农商银行", "农村商业银行", "花旗银行", "汇丰银行", "渣打银行", "东亚银行",
    )

    /** 钱包内余额/信用付等非银行卡来源：不能对应到招行借记卡扣款。 */
    private val NON_BANK_MARKERS = listOf(
        "余额宝", "余额", "零钱", "花呗", "借呗", "白条", "月付", "亲情卡", "亲属卡",
    )

    private val ALIPAY_MARKERS = listOf("支付宝", "alipay")
    private val WECHAT_MARKERS = listOf("微信", "wechat", "财付通", "tenpay", "wxpay")

    /**
     * 卡尾号：`招商银行储蓄卡(9805)`、`尾号 9805`、`储蓄卡9805` 等。
     * 只认带「卡/尾号」上下文的四位数字，避免把日期、金额、流水号当成卡号。
     */
    private val CARD_TAIL = Regex(
        "(?:尾号|卡号|储蓄卡|信用卡|借记卡|一卡通|卡)[\\s（(：:-]*([0-9]{4})(?![0-9])",
        RegexOption.IGNORE_CASE,
    )

    private fun normalize(text: String): String = text.trim().lowercase(Locale.ROOT)

    private fun containsAny(text: String, markers: List<String>): Boolean =
        markers.any { text.contains(it) }

    private fun cardTails(text: String): Set<String> =
        CARD_TAIL.findAll(normalize(text)).map { it.groupValues[1] }.toSet()

    /** 提取钱包记录中明确出现的银行卡尾号，供合并付款同卡一致性校验。 */
    internal fun walletCardTails(row: LinkCandidateRow): Set<String> = cardTails(walletText(row))

    /** 区分钱包记录明确指向储蓄卡/借记卡还是信用卡；未写明时返回 null。 */
    internal fun walletCardKind(row: LinkCandidateRow): String? {
        val text = walletText(row)
        val hasDebit = text.contains("储蓄卡") || text.contains("借记卡") || text.contains("一卡通")
        val hasCredit = text.contains("信用卡") || text.contains("贷记卡")
        return when {
            hasDebit && !hasCredit -> "DEBIT"
            hasCredit && !hasDebit -> "CREDIT"
            else -> null
        }
    }

    private fun walletText(row: LinkCandidateRow): String = normalize(
        listOf(
            row.paymentMethod,
            row.transactionType,
            row.sourceCategory,
            row.note,
            row.product,
        ).joinToString(" "),
    )

    /**
     * 招行流水侧看摘要/交易类型/支付方式/备注/商品；商户名只在**整段就是钱包渠道名**
     * 时采用（如「支付宝」「财付通」「微信支付」），避免把「微信读书」这类真实店铺
     * 当成钱包来源证据。
     */
    private fun bankText(row: LinkCandidateRow): String = normalize(
        listOf(
            row.transactionType,
            row.paymentMethod,
            row.note,
            row.product,
            walletChannelMerchant(row.merchant),
        ).joinToString(" "),
    )

    /** 交易对方整段就是钱包渠道名时返回原文，否则返回空串。 */
    private fun walletChannelMerchant(merchant: String): String {
        val text = merchant.trim()
        if (text.isEmpty()) return ""
        val lower = text.lowercase(Locale.ROOT)
        return when {
            text.startsWith("支付宝") -> text
            lower.startsWith("alipay") -> text
            text.startsWith("财付通") -> text
            lower.startsWith("tenpay") -> text
            text.startsWith("微信支付") -> text
            else -> ""
        }
    }

    private fun walletBrandsInBankText(text: String): Set<ProviderKey> {
        val brands = LinkedHashSet<ProviderKey>()
        if (containsAny(text, ALIPAY_MARKERS)) brands += ProviderKey.ALIPAY
        if (containsAny(text, WECHAT_MARKERS)) brands += ProviderKey.WECHAT
        return brands
    }

    /**
     * 判断钱包记录与招行流水是否具备一致的支付语义。
     *
     * @param wallet 钱包记录（支付宝/微信），必须已经通过来源角色校验。
     * @param bank 招商银行流水。
     */
    fun sameTransaction(
        wallet: LinkCandidateRow,
        bank: LinkCandidateRow,
    ): SourcePaymentMatch {
        if (!ReconciliationRules.isWalletProvider(wallet.providerId)) return SourcePaymentMatch.CONFLICT
        if (!ReconciliationRules.isBankProvider(bank.providerId)) return SourcePaymentMatch.CONFLICT

        val walletText = walletText(wallet)
        val bankText = bankText(bank)

        val walletMentionsCmb = containsAny(walletText, CMB_MARKERS)
        val walletMentionsOtherBank = containsAny(walletText, OTHER_BANK_MARKERS)
        val walletMentionsNonBank = containsAny(walletText, NON_BANK_MARKERS)
        val walletTails = cardTails(walletText)
        val bankTails = cardTails(bankText)
        val sharedTail = walletTails.isNotEmpty() && walletTails.any { it in bankTails }

        // 两侧都给出了具体卡尾但没有交集时，招商银行只是同品牌，不能证明是
        // 同一张卡。此前只要钱包文本包含“招商银行”就会放行，4995/3336、9805/5926
        // 这类跨账户金额会被错误地当成同一笔交易。
        if (walletTails.isNotEmpty() && bankTails.isNotEmpty() && !sharedTail) {
            return SourcePaymentMatch.CONFLICT
        }

        // 钱包明确用了别的银行卡/余额/零钱/花呗：不是招行扣款。
        if (!walletMentionsCmb && !sharedTail && (walletMentionsOtherBank || walletMentionsNonBank)) {
            return SourcePaymentMatch.CONFLICT
        }

        val bankWalletBrands = walletBrandsInBankText(bankText)
        // 招行摘要明确写了另一个钱包品牌（如钱包是微信，流水却写支付宝）。
        if (bankWalletBrands.isNotEmpty() && wallet.providerId !in bankWalletBrands.map { it.name }) {
            return SourcePaymentMatch.CONFLICT
        }

        val walletSideProvesCmb = walletMentionsCmb || sharedTail
        val bankSideProvesWallet = bankWalletBrands.isNotEmpty()

        return if (walletSideProvesCmb || bankSideProvesWallet) {
            SourcePaymentMatch.MATCH
        } else {
            SourcePaymentMatch.UNKNOWN
        }
    }

    /**
     * 给候选/详情展示的简短理由；没有可核对线索时返回 null。
     * 只复述账单原文里出现的事实，不给概率。
     */
    fun evidence(wallet: LinkCandidateRow, bank: LinkCandidateRow): String? {
        val walletText = walletText(wallet)
        val bankText = bankText(bank)
        val walletCmb = containsAny(walletText, CMB_MARKERS)
        val sharedTail = cardTails(walletText).any { it in cardTails(bankText) }
        val brands = walletBrandsInBankText(bankText)
        return when {
            walletCmb && brands.isNotEmpty() ->
                "钱包记录使用招商银行，招行流水显示经${brands.joinToString("/") { it.label }}扣款"
            walletCmb -> "钱包记录使用招商银行资金来源"
            sharedTail -> "两份记录出现相同的卡尾号"
            brands.isNotEmpty() -> "招行流水显示经${brands.joinToString("/") { it.label }}扣款"
            else -> null
        }
    }
}
