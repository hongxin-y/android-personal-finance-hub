package com.relos.personalfinance.offline

import com.relos.personalfinance.data.StatementFlowEligibility
import com.relos.personalfinance.data.TransactionSummaryCalculator
import com.relos.personalfinance.data.TransactionSummaryRow
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.math.BigDecimal

/**
 * S2 补充：同名同额同日的真实交易、以及状态差异较大的「订单号共用」行。
 *
 * 规格 三 明确：**原始文件中的真实重复消费必须保留其物理多重性，不能简单按同日同额同商户去重**；
 * 规格 四-6 要求「同一天同商户同金额但订单号不同的真实交易绝不能误合并」。
 */
class DuplicatePreservationTest : OfflineReplayTestCase() {
    @Test
    fun sameDaySameMerchantSameAmountWithDifferentOrderNumbersAreAllKept() = runBlocking {
        importAllBills()
        // 真实账单里同日同额的多笔交易（同一名下多次消费、或一笔消费加一笔退款）。
        val groups = ReplayQueries.events(database)
            .map { it.row }
            .filter { it.nativeId != null && StatementFlowEligibility.evaluate(it) != null }
            .groupBy { listOf(it.providerId, it.dateKey(), it.merchant, it.amountDecimal, it.direction).joinToString("|") }
            .filterValues { rows -> rows.mapNotNull { it.nativeId }.distinct().size > 1 }
        println("[S2-DUP] 同日同商户同额但订单号不同的分组：${groups.size}")
        groups.entries.take(12).forEach { (key, rows) ->
            println("[S2-DUP] $key -> ${rows.map { it.nativeId }}")
        }
        assertTrue("真实账单里应存在同日同额不同订单号的交易（否则用例失去意义）", groups.isNotEmpty())
        groups.values.forEach { rows ->
            val ids = rows.mapNotNull { it.nativeId }
            assertEquals("同组每条记录都必须是独立物理交易：${rows.map { it.eventId }}", ids.size, ids.distinct().size)
            assertEquals("同日同额不同订单号不得被合并：$ids", rows.size, rows.map { it.eventId }.distinct().size)
            val summary = TransactionSummaryCalculator.calculate(rows, excludeSelfTransfers = false, checkCancellation = {})
            val capital = summary.currencies.sumOf { BigDecimal(it.capitalInDecimal) + BigDecimal(it.capitalOutDecimal) }
            val counted = summary.currencies.sumOf { it.includedCount }
            // v0.14.0：被排除的行必须落在**明确的口径桶**里，不能凭空消失。
            val awaiting = summary.pendingRefundCount + summary.notPostedCount + summary.needsReviewCount +
                summary.excludedCapitalTransferCount + summary.excludedReconciledCount + summary.excludedSelfTransferCount
            // 本金申赎/退款待核对的行不进入收支（它们由资金搬运或退款口径接管），
            // 但**任何一行都不允许消失**：要么计入，要么挂在明确的待核对桶里。
            if (capital.compareTo(BigDecimal.ZERO) > 0 || awaiting > 0) {
                assertEquals(
                    "被排除的行必须有明确桶（${ids}），实际：${rows.first().merchant}/${rows.first().status}/${rows.first().eventType}/${rows.first().product}/${rows.first().transactionType}/${rows.first().sourceCategory}",
                    rows.size,
                    counted + awaiting,
                )
            } else {
                assertEquals(
                    "每笔物理交易都必须单独计入（${ids}），实际：${rows.first().merchant}/${rows.first().status}/${rows.first().eventType}/${rows.first().product}/${rows.first().transactionType}/${rows.first().sourceCategory}",
                    rows.size,
                    counted,
                )
            }
            if (capital.compareTo(BigDecimal.ZERO) == 0 && summary.pendingRefundCount == 0) {
                val expectedTotal = rows.mapNotNull { StatementFlowEligibility.parseAmount(it.amountDecimal) }
                    .fold(BigDecimal.ZERO, BigDecimal::add)
                val actualTotal = summary.currencies.sumOf { BigDecimal(it.expenseDecimal) + BigDecimal(it.incomeDecimal) }
                assertEquals("金额必须按物理多重性累计：${ids}", 0, actualTotal.compareTo(expectedTotal))
            }
        }
    }

    @Test
    fun sharedOrderNumberNeverSilentlyDropsAPhysicalRow() = runBlocking {
        importAllBills()
        val all = ReplayQueries.events(database).map { it.row }.filter { it.nativeId != null }
        val shared = all.groupBy { it.nativeId }.filterValues { it.size > 1 }
        println("[S2-DUP] 共用订单号的事件组：${shared.size} -> ${shared.keys}")
        shared.forEach { (nativeId, rows) ->
            println("[S2-DUP] $nativeId => ${rows.map { "${it.direction}/${it.amountDecimal}/${it.status}/${it.merchant}" }}")
        }
        shared.forEach { (nativeId, rows) ->
            assertEquals("共用订单号的两条记录都必须在库里（$nativeId）", 2, rows.toSet().size)
        }
    }

    private fun TransactionSummaryRow.dateKey(): String = occurredAtText.take(10)

    private fun eventsOf(merchant: String): List<TransactionSummaryRow> =
        ReplayQueries.events(database).map { it.row }.filter { it.merchant.contains(merchant) }

    private suspend fun importAllBills() {
        replay.importAll(allBills())
        reconcileAll()
    }
}
