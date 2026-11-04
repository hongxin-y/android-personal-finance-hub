package com.relos.personalfinance.data

import java.math.BigDecimal

/**
 * v0.15：「隐藏不计入个人收支的交易」这条**显示规则**的唯一判定（规格第 6 条）。
 *
 * 为什么不能写成 `merchant LIKE '%还款%'`：商户名只是账单文本，既不稳定也不完整
 * （同一条规则在不同银行/钱包里的措辞完全不同，而且用户改了分类、标了本人互转、
 * 确认了退款之后「计不计入」会变）。规格明确要求「基于现有统计口径计算，不得简单
 * 按商户名称匹配」，所以这里直接调用统计器用的同一个解析器
 * [AccountingContributionResolver]，判定结果与收支汇总逐条一致：
 *
 * - `NOT_POSTED`（钱没发生）、重复来源、本人互转、本金搬运、待核对 → 个人支出与
 *   个人收入都是 0 → 不计入 → 可以隐藏；
 * - 普通消费 / 普通收入 → 计入 → 永不隐藏；
 * - **退款两侧不参与这条规则**：退款行与原付款由「退款」可见性管（原始 / 净额 / 仅退款），
 *   否则两套规则会互相抢同一行，用户看到的条数就会与退款净额对不上。
 *
 * 结果只用于列表 SQL 的 `:nonContributingCsv`，不写库、不改任何决定，也不影响统计。
 */
object NonContributingRule {

    /**
     * 返回在给定口径下「不计入个人收支」的事件 ID 集合。
     *
     * @param rows 当前筛选范围内的汇总行（含无效 / 隐藏状态，与统计同源）。
     * @param refundLinkedIds 任一方向参与了 `REFUND` 关联的事件 ID（这些行交给退款可见性）。
     * @param excludeSelfTransfers 当前是否开启「排除本人互转」；开启时本人互转已被
     *   [LedgerViewOptions.selfTransfer] 过滤，这里仍按同口径判定，避免两处口径不一致。
     */
    fun ids(
        rows: List<TransactionSummaryRow>,
        refundLinkedIds: Set<String> = emptySet(),
        excludeSelfTransfers: Boolean = false,
    ): Set<String> {
        if (rows.isEmpty()) return emptySet()
        val result = LinkedHashSet<String>()
        for (row in rows) {
            if (row.eventId in refundLinkedIds) continue
            val contribution = AccountingContributionResolver.resolve(
                row = row,
                evidence = TransactionSummaryCalculator.evidenceSnapshotOf(row),
                confirmedRefund = false,
                refundParent = false,
                refundParentConfirmed = false,
                confirmedRefundLink = false,
                refundOffset = BigDecimal.ZERO,
                splitCategories = emptyMap(),
            )
            if (countsInPersonal(contribution, excludeSelfTransfers)) continue
            result += row.eventId
        }
        return result
    }

    /**
     * 这一行是否计入个人收支：个人支出大于 0，或贡献里带收入桶。
     *
     * 只看「个人支出 / 个人收入」两个桶，不看 `cashIn` / `cashOut`：
     * 本人互转与本金搬运会写资金流桶但个人支出是 0，这正是「不计入日常收支」的定义。
     */
    private fun countsInPersonal(
        contribution: AccountingContribution,
        @Suppress("UNUSED_PARAMETER") excludeSelfTransfers: Boolean,
    ): Boolean {
        if (contribution.personalExpense.signum() != 0) return true
        val income = contribution.categoryContributions[AccountingContributionResolver.INCOME_CATEGORY]
        return income != null && income.signum() != 0
    }

    /**
     * 把 ID 集合拼成 SQL 参数（`|id1|id2|`）；空集合返回空串 = 规则关闭。
     *
     * 分隔符必须是 `|`：SQL 侧的判定是 `instr(:nonContributingCsv, '|' || e.eventId || '|')`，
     * 只有每个 ID 都被 `|` 包住才能命中。v0.16.0 曾误用空分隔符（拼成 `|id1id2…|`），
     * 导致「不计入个人收支」超过一条时规则静默失效（列表与计数都不变）。
     */
    fun csv(ids: Set<String>): String =
        if (ids.isEmpty()) "" else ids.joinToString(separator = "|", prefix = "|", postfix = "|")
}
