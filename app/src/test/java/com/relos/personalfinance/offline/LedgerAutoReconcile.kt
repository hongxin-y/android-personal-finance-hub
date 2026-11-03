package com.relos.personalfinance.offline

import com.relos.personalfinance.data.ReconciliationRepository

/**
 * 全局自动关联的**生产代码**入口（规格 §四 / S2 / S3 共用）。
 *
 * 为什么不允许逐文件关联：自动退款匹配、跨来源匹配都要看**整本账**
 * （候选、剩余额度、唯一性都依赖其它来源的记录）。按文件依次关联会让
 * 「先导入的文件」决定最终关联对象 → 导入顺序依赖。这里固定一次全局关联：
 *
 * 1. 跨来源：`rebuildSameTransactionLinks()`（只重建 `origin = AUTO` 的关联）。
 *    必须先跑：钱包行与银行行先被认成「同一笔物理交易」，退款匹配才知道
 *    「这两条是同一笔」，不会给同一笔交易的两条腿各挂一次退款。
 * 2. 退款：`rebuildRefundLinks()`（只删除并重建 `origin = AUTO` 的退款关联，
 *    人工确认的关联不参与重建）。
 *
 * 两条都是幂等的：同样的账本重复执行不会改变结果。
 */
object LedgerAutoReconcile {
    suspend fun run(database: com.relos.personalfinance.data.FinanceDatabase): AutoReconcileResult {
        val repository = ReconciliationRepository(database)
        val cross = repository.rebuildSameTransactionLinks()
        val refunds = repository.rebuildRefundLinks()
        val result = AutoReconcileResult(
            refundLinks = refunds.matched.matchedPairs,
            refundReviews = refunds.matched.ambiguousRefunds,
            crossLinks = cross.matched.matchedPairs,
            crossReviews = cross.matched.ambiguousWallets,
        )
        runCatching { GoldenReportSink.append("[S2] 全局自动关联：$result") }
        return result
    }
}

data class AutoReconcileResult(
    val refundLinks: Int,
    val refundReviews: Int,
    val crossLinks: Int,
    val crossReviews: Int,
) {
    override fun toString(): String =
        "退款关联=$refundLinks（待核对 $refundReviews），跨来源关联=$crossLinks（待核对 $crossReviews）"
}
