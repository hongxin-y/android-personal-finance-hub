package com.relos.personalfinance.data

/**
 * 用户对「这笔记录是不是本人账户之间的互转」的显式决定。
 *
 * 契约（v0.4 数据层）：
 * - 落库只存 [name] 字符串，未知值一律按「未决定」处理，绝不猜；
 * - 没有 `event_transfers` 行 = 未决定（[EventWithProvenance.selfTransferDecision] 为 null）；
 * - 决定与用途/分类（FOOD、TRANSFER 等）**完全独立**：标记本人互转不改变分类，
 *   改分类也不改变标记；
 * - 只有用户手动确认的 [SELF] 才可能在勾选「排除本人账户互转」时被排除；
 *   [SelfTransferRules.suggestion] 只是提示，绝不会自动写入或自动排除；
 * - [NOT_SELF] 表示用户明确否认，此后不再提示。
 */
enum class SelfTransferDecision {
    /** 用户确认：这笔是本人账户之间的互转（例如银行卡 -> 零钱）。 */
    SELF,

    /** 用户明确否认：这笔不是本人互转，此后不再提示。 */
    NOT_SELF,
    ;

    companion object {
        /** 只接受契约内的两个稳定 ID；其余（含 null/空串/未知值）返回 null = 未决定。 */
        fun fromIdOrNull(id: String?): SelfTransferDecision? =
            entries.firstOrNull { it.name == id }
    }
}

/**
 * 保守的「本人账户互转」提示规则（纯本地、离线、无网络、不收集姓名/别名）。
 *
 * 只在**用户还没决定**时给出一个简短中文理由，帮助用户判断；理由只复述账单原文里的
 * 线索（例如「账单包含零钱提现，需确认账户归属」），不会把线索说成已验证的账户归属。它：
 * - 绝不写入数据库、绝不自动标记 [SelfTransferDecision.SELF]、绝不自动排除任何统计；
 * - 只在来源文本里出现**明确**的本人账户线索时提示；
 * - 普通「转账」、商户名相同、金额/时间相同、支付宝扣款、话费充值等**都不是证据**。
 *
 * 判断只使用单条记录自己的展示文本（商户/商品/备注/交易类型/账单分类），
 * 不做金额/时间配对，也不做跨来源匹配。
 */
object SelfTransferRules {
    /**
     * 返回简短中文提示理由；没有明确线索、或用户已经决定（SELF / NOT_SELF）时返回 null。
     */
    fun suggestion(event: EventWithProvenance): String? {
        if (event.selfTransferDecision != null) return null
        // “余额宝收益发放/到账”等明确收益记录不能再显示本人互转提示，
        // 即使同一条账单的交易类型同时带有“余额宝转出”字样。
        if (CapitalTransferRules.isExplicitIncomeCredit(event)) return null
        return suggestionForText(
            event.merchant,
            event.product,
            event.note,
            event.transactionType,
            event.sourceCategory,
        )
    }

    /**
     * 供测试与演示仓库复用的纯文本入口：参数就是账单里的展示文本列。
     * 顺序即优先级，第一条命中的明确线索就是提示理由。
     */
    fun suggestionForText(vararg texts: String): String? {
        val haystack = texts.joinToString(" ")
        if (haystack.isBlank()) return null
        for (hint in HINTS) {
            if (hint.phrases.any { haystack.contains(it) }) return hint.reason
        }
        return null
    }

    private class Hint(val reason: String, val phrases: List<String>)

    /**
     * 明确线索清单（保守）。
     *
     * 两条硬约束：
     * 1. 只收「本人/同名账户」「转给自己」「零钱提现/充值」「余额宝转入/转出」这类
     *    语义上指向本人名下账户之间移动的措辞；不收「转账」「提现」「充值」「扣款」等
     *    单独出现的通用词——普通转账给他人同样会命中，不能当证据。
     * 2. **理由只描述账单原文里的线索，不断言已验证的账户归属**：账单写着「同名账户」
     *    也只是线索（同名不等于本人账户），所以理由统一要求用户自己确认归属。
     */
    private val HINTS = listOf(
        Hint(
            reason = "账单提到本人账户，需确认账户归属",
            phrases = listOf("本人账户", "本人帐户", "本人名下"),
        ),
        Hint(
            reason = "账单提到同名账户，需确认账户归属",
            phrases = listOf("同名账户", "同名帐户"),
        ),
        Hint(
            reason = "账单包含「转给自己」，需确认账户归属",
            phrases = listOf("转给自己", "自己转给自己"),
        ),
        Hint(
            reason = "账单包含零钱提现，需确认账户归属",
            phrases = listOf("零钱提现"),
        ),
        Hint(
            reason = "账单包含零钱充值，需确认账户归属",
            phrases = listOf("零钱充值"),
        ),
        Hint(
            reason = "账单包含余额宝转入/转出，需确认账户归属",
            phrases = listOf("余额宝转入", "转入余额宝", "余额宝转出", "转出余额宝"),
        ),
    )
}
