package com.relos.personalfinance.data.ledger

enum class RepaymentKind { INTERNAL_DEBT_REPAYMENT, PROXY_EXPENSE, INTERNAL_TRANSFER, NEEDS_REVIEW }

data class RepaymentDecision(
    val kind: RepaymentKind,
    val reasonCodes: Set<String>,
    val coverageGap: Boolean,
)

/** 还款必须基于具体账户和覆盖区间；只有银行品牌时不自动归类为内部还款。 */
object RepaymentResolver {
    fun resolve(
        fromAccount: SourceAccountKey,
        toAccount: SourceAccountKey?,
        sourceText: String,
        targetCovered: Boolean,
        sameOwner: Boolean? = null,
    ): RepaymentDecision {
        val mentionsRepayment = sourceText.contains("还款") || sourceText.contains("月付") || sourceText.contains("花呗")
        if (!mentionsRepayment) return RepaymentDecision(RepaymentKind.NEEDS_REVIEW, setOf("NOT_REPAYMENT_TEXT"), false)
        if (toAccount == null) {
            return if (targetCovered) RepaymentDecision(RepaymentKind.NEEDS_REVIEW, setOf("MISSING_TARGET_ACCOUNT"), false)
            else RepaymentDecision(RepaymentKind.PROXY_EXPENSE, setOf("SOURCE_EXTERNAL", "SOURCE_COVERAGE_GAP"), true)
        }
        val owner = sameOwner ?: (fromAccount.userMappedAccount != null && fromAccount.userMappedAccount == toAccount.userMappedAccount)
        if (owner && targetCovered) return RepaymentDecision(RepaymentKind.INTERNAL_DEBT_REPAYMENT, setOf("ACCOUNT_COVERAGE", "SAME_OWNER"), false)
        if (owner && !targetCovered) return RepaymentDecision(RepaymentKind.NEEDS_REVIEW, setOf("SOURCE_COVERAGE_GAP"), true)
        return RepaymentDecision(RepaymentKind.PROXY_EXPENSE, setOf("EXTERNAL_CREDIT", "NOT_SAME_OWNER"), !targetCovered)
    }
}
