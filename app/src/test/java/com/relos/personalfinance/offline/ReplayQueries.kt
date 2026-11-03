package com.relos.personalfinance.offline

import com.relos.personalfinance.data.FinanceDatabase
import com.relos.personalfinance.data.LinkKind
import com.relos.personalfinance.data.RefundLinkRow
import com.relos.personalfinance.data.TransactionSummaryRow
import java.math.BigDecimal

/**
 * 只读 SQL 查询：从真实 Room 库读出生成快照所需的最小投影。
 *
 * 为什么不加进生产 DAO：这些查询只服务于离线回放（规格 S1），
 * 放进生产 DAO 会扩大线上接口面；测试里直接用 `openHelper.readableDatabase`
 * 读取，等价于真实数据库、但不改任何数据。
 */
object ReplayQueries {
    /**
     * 一笔事件的稳定经济身份。
     *
     * 规格 2.6：随机 UUID、自增 ID、导入审计记录数量都不允许影响「两个等价账本是否相同」，
     * 因此这里的键只用原始账单里的东西：
     * - 有订单号：`N:<订单号>@<来源SHA前8位>#<行号>`（支付宝会把退款行的「交易订单号」写成"原订单号_退款单号"，
 *   而个别退款行的「交易订单号」与「商家订单号」互换，所以订单号必须和来源行一起定位）；
     * - 没有订单号：`R:<来源文件SHA前12位>#<来源行号>`，**不能带 eventId** —— eventId 是每次导入
     *   新生成的随机 UUID，带上它会让同一份账单的两次回放永远「不相等」。
     */
    fun stableKeyOf(nativeId: String?, sha256: String?, sourceRowNumber: Int?, eventId: String): String {
        val native = nativeId?.takeIf { it.isNotBlank() }
        // 支付宝退款行的「交易订单号」会写成「原订单号_退款单号」，只取根订单号，才能和消费行对上。
        if (native != null) return "N:$native"
        return "R:${sha256?.take(12) ?: "?"}#${sourceRowNumber ?: -1}"
    }

    fun events(database: FinanceDatabase): List<EconomicSnapshotFactory.InputEvent> {
        val sql = """
            SELECT e.eventId, e.providerId, e.accountId, e.nativeId, e.amountDecimal, e.currency,
                   e.direction, e.status, e.eventType, e.quality, e.occurredAtText, e.merchant,
                   e.product, e.note, e.transactionType, e.sourceCategory, e.paymentMethod,
                   e.sourceRowNumber, e.suggestedCategory, COALESCE(d.sha256, 'WX:' || e.accountId) AS documentSha, t.decision AS transferDecision, t.origin AS transferOrigin,
                   v.decision AS validityDecision, c.categoryId AS manualCategory,
                   ds.duplicateEventId AS duplicateDecisionId, ds.canonicalEventId AS duplicateCanonicalId
            FROM normalized_events e
            LEFT JOIN source_documents d ON d.documentId = e.documentId
            LEFT JOIN event_transfers t ON t.eventId = e.eventId
            LEFT JOIN event_validity v ON v.eventId = e.eventId
            LEFT JOIN event_categories c ON c.eventId = e.eventId
            LEFT JOIN duplicate_source_decisions ds ON ds.duplicateEventId = e.eventId
            ORDER BY e.eventId
        """.trimIndent()
        val result = mutableListOf<EconomicSnapshotFactory.InputEvent>()
        database.openHelper.readableDatabase.query(sql).use { cursor ->
            while (cursor.moveToNext()) {
                fun textOrNull(index: Int): String? = if (cursor.isNull(index)) null else cursor.getString(index)
                val tableNames = (0 until cursor.columnCount).map { cursor.getColumnName(it) }
                fun col(name: String): Int = tableNames.indexOfFirst { it.equals(name, ignoreCase = true) }
                fun colText(name: String): String = col(name).let { if (it < 0 || cursor.isNull(it)) "" else cursor.getString(it) }
                fun colTextOrNull(name: String): String? = col(name).let { if (it < 0 || cursor.isNull(it)) null else cursor.getString(it) }
                fun colIntOrNull(name: String): Int? = col(name).let { if (it < 0 || cursor.isNull(it)) null else cursor.getInt(it) }
                val eventId = colText("eventId")
                val nativeId = colTextOrNull("nativeId")
                val manualCategory = colTextOrNull("manualCategory")
                val suggested = colText("suggestedCategory")
                val sourceRowNumber = colIntOrNull("sourceRowNumber")
                val documentSha = colTextOrNull("documentSha")
                val row = TransactionSummaryRow(
                    eventId = eventId,
                    providerId = colText("providerId"),
                    amountDecimal = colText("amountDecimal"),
                    currency = colText("currency"),
                    direction = colText("direction"),
                    status = colText("status"),
                    eventType = colText("eventType"),
                    quality = colText("quality"),
                    occurredAtText = colText("occurredAtText"),
                    selfTransferDecision = colTextOrNull("transferDecision"),
                    selfTransferOrigin = colTextOrNull("transferOrigin"),
                    merchant = colText("merchant"),
                    product = colText("product"),
                    note = colText("note"),
                    transactionType = colText("transactionType"),
                    sourceCategory = colText("sourceCategory"),
                    paymentMethod = colText("paymentMethod"),
                    effectiveCategory = manualCategory ?: suggested,
                    nativeId = nativeId,
                    validityDecision = colTextOrNull("validityDecision"),
                    duplicateSourceDecision = colTextOrNull("duplicateDecisionId")?.let { "DUPLICATE" },
                    duplicateSourceCanonicalId = colTextOrNull("duplicateCanonicalId"),
                )
                result += EconomicSnapshotFactory.InputEvent(
                    eventId = eventId,
                    providerId = row.providerId,
                    accountId = colText("accountId"),
                    stableKey = stableKeyOf(nativeId, documentSha, sourceRowNumber, eventId),
                    row = row,
                )
            }
        }
        return result
    }

    fun counts(database: FinanceDatabase): Triple<Int, Int, Int> {
        fun count(table: String): Int = database.openHelper.readableDatabase
            .query("SELECT COUNT(*) FROM $table")
            .use { if (it.moveToFirst()) it.getInt(0) else 0 }
        return Triple(count("normalized_events"), count("raw_records"), count("source_documents"))
    }

    /**
     * 与正式账本一致的**范围内**行集合。
     *
     * 正式账本（[com.relos.personalfinance.data.LedgerSql]）默认不把「同一笔交易」的银行影子行
     * 放进列表/统计，只进独立参考计数；离线快照如果直接吃全表，就会把钱包副本和银行副本各算一遍。
     */
    fun ledgerScopedRows(database: FinanceDatabase): List<com.relos.personalfinance.data.TransactionSummaryRow> {
        val shadowed = linkedSetOf<String>()
        database.openHelper.readableDatabase
            .query("SELECT secondaryEventId FROM event_links WHERE kind = 'SAME_TRANSACTION'")
            .use { cursor ->
                while (cursor.moveToNext()) shadowed += cursor.getString(0)
            }
        return events(database).map { it.row }.filter { it.eventId !in shadowed }
    }

    fun refundLinks(database: FinanceDatabase): List<RefundLinkRow> {
        val sql = """
            SELECT l.linkId, l.kind, l.primaryEventId, l.secondaryEventId, s.amountDecimal, s.currency
            FROM event_links l JOIN normalized_events s ON s.eventId = l.secondaryEventId
            WHERE l.kind = 'REFUND'
        """.trimIndent()
        return queryLinks(database, sql).map {
            RefundLinkRow(
                linkId = it.linkId,
                primaryEventId = it.primaryEventId,
                secondaryEventId = it.secondaryEventId,
                amountDecimal = it.amount,
                currency = it.currency,
            )
        }
    }

    fun allLinks(database: FinanceDatabase): List<EconomicSnapshotFactory.SnapshotLink> {
        val sql = "SELECT linkId, kind, primaryEventId, secondaryEventId, '' AS amountDecimal, '' AS currency FROM event_links"
        return queryLinks(database, sql).map {
            EconomicSnapshotFactory.SnapshotLink(
                kind = if (it.kind == LinkKind.REFUND.name) LinkKind.REFUND else LinkKind.SAME_TRANSACTION,
                primaryEventId = it.primaryEventId,
                secondaryEventId = it.secondaryEventId,
            )
        }
    }

    private data class RawLink(
        val linkId: String,
        val kind: String,
        val primaryEventId: String,
        val secondaryEventId: String,
        val amount: String,
        val currency: String,
    )

    /** 带 linkId 的原始关联行（测试里要「取消关联」时需要 linkId）。 */
    data class LinkRow(
        val linkId: String,
        val kind: LinkKind,
        val primaryEventId: String,
        val secondaryEventId: String,
        val origin: String,
    )

    fun linkIds(database: FinanceDatabase): List<LinkRow> {
        val sql = "SELECT linkId, kind, primaryEventId, secondaryEventId, COALESCE(origin, '') FROM event_links"
        val result = mutableListOf<LinkRow>()
        database.openHelper.readableDatabase.query(sql).use { cursor ->
            while (cursor.moveToNext()) {
                result += LinkRow(
                    linkId = cursor.getString(0),
                    kind = if (cursor.getString(1) == LinkKind.REFUND.name) LinkKind.REFUND else LinkKind.SAME_TRANSACTION,
                    primaryEventId = cursor.getString(2),
                    secondaryEventId = cursor.getString(3),
                    origin = cursor.getString(4).orEmpty(),
                )
            }
        }
        return result
    }

    private fun queryLinks(database: FinanceDatabase, sql: String): List<RawLink> {
        val result = mutableListOf<RawLink>()
        database.openHelper.readableDatabase.query(sql).use { cursor ->
            while (cursor.moveToNext()) {
                result += RawLink(
                    linkId = cursor.getString(0),
                    kind = cursor.getString(1),
                    primaryEventId = cursor.getString(2),
                    secondaryEventId = cursor.getString(3),
                    amount = cursor.getString(4),
                    currency = cursor.getString(5),
                )
            }
        }
        return result
    }

    fun validity(database: FinanceDatabase): Map<String, String> = mapOfColumn(database, "SELECT eventId, decision FROM event_validity")

    fun selfTransfers(database: FinanceDatabase): Map<String, String> =
        mapOfColumn(database, "SELECT eventId, decision FROM event_transfers")

    fun categories(database: FinanceDatabase): Map<String, String> =
        mapOfColumn(database, "SELECT eventId, categoryId FROM event_categories")

    fun duplicateDecisionCount(database: FinanceDatabase): Int = database.openHelper.readableDatabase
        .query("SELECT COUNT(*) FROM duplicate_source_decisions")
        .use { if (it.moveToFirst()) it.getInt(0) else 0 }

    private fun mapOfColumn(database: FinanceDatabase, sql: String): Map<String, String> {
        val result = linkedMapOf<String, String>()
        database.openHelper.readableDatabase.query(sql).use { cursor ->
            while (cursor.moveToNext()) result[cursor.getString(0)] = cursor.getString(1)
        }
        return result
    }

    /** 读取一份事件的金额（测试断言用；不改数据）。 */
    fun amountOf(database: FinanceDatabase, stableKey: String): BigDecimal? {
        val event = events(database).firstOrNull { it.stableKey == stableKey } ?: return null
        return runCatching { BigDecimal(event.row.amountDecimal) }.getOrNull()
    }

    /** 生成当前库的经济事实快照。 */
    fun snapshot(database: FinanceDatabase): EconomicSnapshot {
        val (eventCount, rawRowCount, documentCount) = counts(database)
        check(eventCount == events(database).size) { "事件数统计不一致：$eventCount" }
        return EconomicSnapshotFactory.build(
            EconomicSnapshotFactory.Inputs(
                events = events(database),
                rawRowCount = rawRowCount,
                documentCount = documentCount,
                refundLinks = refundLinks(database),
                allLinks = allLinks(database),
                validity = validity(database),
                selfTransfer = selfTransfers(database),
                categories = categories(database),
                duplicateDecisions = duplicateDecisionCount(database),
            ),
        )
    }
}
