package com.relos.personalfinance.data

import android.content.Context
import androidx.room.Dao
import androidx.room.Database
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.room.Update
import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase
import kotlinx.coroutines.flow.Flow
import com.relos.personalfinance.data.ledger.LedgerAccountEntity
import com.relos.personalfinance.data.ledger.LedgerCoverageEntity
import com.relos.personalfinance.data.ledger.LedgerDao
import com.relos.personalfinance.data.ledger.LedgerDecisionEntity
import com.relos.personalfinance.data.ledger.LedgerEventEntity
import com.relos.personalfinance.data.ledger.LedgerOperationEntity
import com.relos.personalfinance.data.ledger.LedgerRecordAllocationEntity
import com.relos.personalfinance.data.ledger.LedgerRefundAllocationEntity
import com.relos.personalfinance.data.ledger.LedgerTransferLegEntity
import com.relos.personalfinance.data.ledger.DuplicateSourceDecisionEntity
import com.relos.personalfinance.data.ledger.HistoricalReanalysisRunEntity

@Dao
interface FinanceDao {
    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insertProvider(provider: ProviderEntity)

    @Insert(onConflict = OnConflictStrategy.ABORT)
    suspend fun insertEmailAccount(account: EmailAccountEntity)

    @Update
    suspend fun updateEmailAccount(account: EmailAccountEntity)

    @Query("SELECT * FROM email_accounts ORDER BY createdAtEpochMs ASC, accountId ASC")
    fun emailAccountsFlow(): Flow<List<EmailAccountEntity>>

    @Query("SELECT * FROM email_accounts ORDER BY createdAtEpochMs ASC, accountId ASC")
    suspend fun emailAccountsOnce(): List<EmailAccountEntity>

    @Query("SELECT * FROM email_accounts WHERE accountId = :accountId")
    suspend fun emailAccount(accountId: String): EmailAccountEntity?

    @Query("SELECT COUNT(*) FROM email_accounts WHERE verificationStatus = 'VERIFIED' AND enabled = 1")
    fun verifiedEmailAccountCountFlow(): Flow<Int>

    @Query("DELETE FROM email_accounts WHERE accountId = :accountId")
    suspend fun deleteEmailAccount(accountId: String): Int

    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insertEmailAttachmentImport(record: EmailAttachmentImportEntity): Long

    @Update
    suspend fun updateEmailAttachmentImport(record: EmailAttachmentImportEntity)

    @Query("SELECT * FROM email_attachment_imports WHERE attachmentSha256 = :sha256 LIMIT 1")
    suspend fun emailAttachmentBySha(sha256: String): EmailAttachmentImportEntity?

    @Query("SELECT * FROM email_attachment_imports WHERE accountId = :accountId ORDER BY receivedAtEpochMs DESC LIMIT :limit")
    suspend fun emailAttachmentImports(accountId: String, limit: Int = 100): List<EmailAttachmentImportEntity>

    @Query("SELECT * FROM email_attachment_imports WHERE status = 'PENDING_PASSWORD' ORDER BY receivedAtEpochMs DESC, createdAtEpochMs DESC")
    fun pendingPasswordEmailAttachmentsFlow(): Flow<List<EmailAttachmentImportEntity>>

    @Query("SELECT * FROM email_attachment_imports WHERE accountId = :accountId AND status = 'PENDING_PASSWORD'")
    suspend fun pendingPasswordEmailAttachmentsOfAccount(accountId: String): List<EmailAttachmentImportEntity>

    @Query("DELETE FROM email_attachment_imports WHERE accountId = :accountId AND status = 'PENDING_PASSWORD'")
    suspend fun deletePendingPasswordEmailAttachmentsOfAccount(accountId: String): Int

    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insertAccount(account: AccountEntity)

    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insertDocument(document: SourceDocumentEntity): Long

    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insertRawRecords(records: List<RawRecordEntity>)

    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insertEvents(events: List<NormalizedEventEntity>): List<Long>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertSyncRun(run: SyncRunEntity)

    @Insert(onConflict = OnConflictStrategy.ABORT)
    suspend fun insertAttempt(attempt: ImportAttemptEntity)

    @Update
    suspend fun updateAttempt(attempt: ImportAttemptEntity)

    @Query("SELECT * FROM import_attempts WHERE attemptId = :attemptId")
    suspend fun attempt(attemptId: String): ImportAttemptEntity?

    @Query("SELECT * FROM import_attempts ORDER BY createdAtEpochMs DESC, attemptId DESC LIMIT :limit")
    suspend fun attemptsOnce(limit: Int): List<ImportAttemptEntity>

    @Query("SELECT * FROM import_attempts ORDER BY createdAtEpochMs DESC, attemptId DESC LIMIT :limit")
    fun attemptsFlow(limit: Int): Flow<List<ImportAttemptEntity>>

    @Query("SELECT COUNT(*) FROM import_attempts")
    suspend fun attemptCount(): Int

    @Query("SELECT COUNT(*) FROM normalized_events")
    suspend fun eventCount(): Int

    @Query("SELECT COUNT(*) FROM normalized_events")
    fun eventCountFlow(): Flow<Int>

    @Query("SELECT COUNT(*) FROM source_documents")
    fun documentCountFlow(): Flow<Int>

    @Query("SELECT COUNT(*) FROM import_attempts")
    fun attemptCountFlow(): Flow<Int>

    @Query("SELECT COUNT(*) FROM source_documents")
    suspend fun documentCount(): Int

    @Query("SELECT COUNT(*) FROM raw_records")
    suspend fun rawRecordCount(): Int

    @Query("SELECT * FROM source_documents WHERE providerId = :providerId AND accountId = :accountId AND sha256 = :sha256")
    suspend fun documentBySha(providerId: String, accountId: String, sha256: String): SourceDocumentEntity?

    @Query("SELECT * FROM source_documents WHERE documentId = :documentId")
    suspend fun documentById(documentId: String): SourceDocumentEntity?

    @Query("SELECT * FROM source_documents WHERE providerId = :providerId ORDER BY importedAtEpochMs ASC, documentId ASC")
    suspend fun documentsOfProvider(providerId: String): List<SourceDocumentEntity>

    @Query("SELECT * FROM source_documents ORDER BY importedAtEpochMs ASC, documentId ASC")
    suspend fun allDocuments(): List<SourceDocumentEntity>

    @Query(
        """
        SELECT e.* FROM normalized_events e
        LEFT JOIN raw_records r ON r.rawId = e.rawId
        WHERE e.documentId = :documentId OR r.documentId = :documentId
        ORDER BY COALESCE(e.sourceRowNumber, r.rowIndex) ASC, e.eventId ASC
        """,
    )
    suspend fun eventsOfDocument(documentId: String): List<NormalizedEventEntity>

    @Query("SELECT * FROM raw_records WHERE documentId = :documentId ORDER BY rowIndex ASC")
    suspend fun rawRecordsOf(documentId: String): List<RawRecordEntity>

    @Query("SELECT * FROM normalized_events ORDER BY occurredAtText DESC, eventId ASC LIMIT :limit")
    suspend fun eventsOnce(limit: Int): List<NormalizedEventEntity>

    /** Keyset-free offset page used only by read-only v2 diagnostics/backfill preview. */
    @Query("SELECT * FROM normalized_events ORDER BY occurredAtText DESC, eventId ASC LIMIT :limit OFFSET :offset")
    suspend fun eventsPage(limit: Int, offset: Int): List<NormalizedEventEntity>

    @Query(
        """
        SELECT e.eventId AS eventId, e.providerId AS providerId, e.occurredAtText AS occurredAtText,
               e.direction AS direction, e.amountDecimal AS amountDecimal, e.currency AS currency,
               e.status AS status, e.eventType AS eventType, e.quality AS quality,
               e.nativeId AS nativeId,
               COALESCE(e.documentId, r.documentId) AS documentId,
               COALESCE(e.sourceRowNumber, r.rowIndex) AS sourceRowNumber,
               d.fileName AS fileName, d.sha256 AS fileSha256, r.parserVersion AS rowParserVersion,
               e.merchant AS merchant, e.product AS product, e.note AS note,
               e.paymentMethod AS paymentMethod, e.transactionType AS transactionType,
               e.sourceCategory AS sourceCategory, e.suggestedCategory AS suggestedCategory,
               e.categoryOrigin AS categoryOrigin, e.metadataVersion AS metadataVersion,
               m.categoryId AS manualCategory,
               COALESCE(m.categoryId, e.suggestedCategory) AS effectiveCategory,
               CASE WHEN m.categoryId IS NOT NULL THEN 'MANUAL' ELSE e.categoryOrigin END
                   AS effectiveCategoryOrigin,
               t.decision AS selfTransferDecision, '0.00' AS refundTotalDecimal
        FROM normalized_events e
        LEFT JOIN raw_records r ON r.rawId = e.rawId
        LEFT JOIN source_documents d ON d.documentId = COALESCE(e.documentId, r.documentId)
        LEFT JOIN event_categories m ON m.eventId = e.eventId
        LEFT JOIN event_transfers t ON t.eventId = e.eventId
        ORDER BY e.occurredAtText DESC, e.eventId ASC
        LIMIT :limit
        """,
    )
    fun recentEventsWithProvenance(limit: Int): Flow<List<EventWithProvenance>>

    /**
     * 带筛选的交易列表：筛选/搜索在 SQL 里完成，**先过滤再 LIMIT**，
     * 因此「全库筛选 + 计数」不受列表展示条数影响。
     *
     * - [providerId] / [categoryId] / [month] 为 null 或空表示不限制；
     * - [categoryId] 比较的是**生效分类**（手动覆盖优先，其次账单/规则建议）；
     * - [search] 是对商户/商品/备注/类型/来源等文本的字面子串搜索（`instr` + `lower`，
     *   不走 LIKE 通配符，因此 `%`、`_` 都是普通字符）；
     * - 排序固定为「时间倒序 + 事件 ID」，保证结果确定、可分页复现。
     */
    @Query(
        """
        SELECT e.eventId AS eventId, e.providerId AS providerId, e.occurredAtText AS occurredAtText,
               e.direction AS direction, e.amountDecimal AS amountDecimal, e.currency AS currency,
               e.status AS status, e.eventType AS eventType, e.quality AS quality,
               e.nativeId AS nativeId,
               COALESCE(e.documentId, r.documentId) AS documentId,
               COALESCE(e.sourceRowNumber, r.rowIndex) AS sourceRowNumber,
               d.fileName AS fileName, d.sha256 AS fileSha256, r.parserVersion AS rowParserVersion,
               e.merchant AS merchant, e.product AS product, e.note AS note,
               e.paymentMethod AS paymentMethod, e.transactionType AS transactionType,
               e.sourceCategory AS sourceCategory, e.suggestedCategory AS suggestedCategory,
               e.categoryOrigin AS categoryOrigin, e.metadataVersion AS metadataVersion,
               m.categoryId AS manualCategory,
               COALESCE(m.categoryId, e.suggestedCategory) AS effectiveCategory,
               CASE WHEN m.categoryId IS NOT NULL THEN 'MANUAL' ELSE e.categoryOrigin END
                   AS effectiveCategoryOrigin,
               t.decision AS selfTransferDecision, '0.00' AS refundTotalDecimal
        FROM normalized_events e
        LEFT JOIN raw_records r ON r.rawId = e.rawId
        LEFT JOIN source_documents d ON d.documentId = COALESCE(e.documentId, r.documentId)
        LEFT JOIN event_categories m ON m.eventId = e.eventId
        LEFT JOIN event_transfers t ON t.eventId = e.eventId
        WHERE (:providerId IS NULL OR :providerId = '' OR e.providerId = :providerId)
          AND (:categoryId IS NULL OR :categoryId = ''
               OR COALESCE(m.categoryId, e.suggestedCategory) = :categoryId
               OR EXISTS (
                   SELECT 1 FROM event_amount_splits s
                   WHERE s.eventId = e.eventId AND s.categoryId = :categoryId))
          AND (:month IS NULL OR :month = '' OR
               CASE
                   WHEN e.occurredAtText GLOB '[0-9][0-9][0-9][0-9][0-9][0-9][0-9][0-9]*'
                        AND substr(e.occurredAtText, 5, 1) <> '-'
                   THEN substr(e.occurredAtText, 1, 4) || '-' || substr(e.occurredAtText, 5, 2)
                   ELSE substr(replace(replace(replace(e.occurredAtText, '/', '-'), '年', '-'), '月', '-'), 1, 7)
               END = :month)
          AND (:search = '' OR instr(
                   lower(e.merchant || ' ' || e.product || ' ' || e.note || ' ' ||
                         e.paymentMethod || ' ' || e.transactionType || ' ' || e.sourceCategory || ' ' ||
                         e.eventType || ' ' || e.status || ' ' || e.providerId || ' ' ||
                         e.amountDecimal || ' ' || COALESCE(e.nativeId, '') || ' ' ||
                         COALESCE(d.fileName, '')),
                   lower(:search)) > 0)
        ORDER BY e.occurredAtText DESC, e.eventId ASC
        LIMIT :limit
        """,
    )
    fun transactionsFlow(
        providerId: String?,
        categoryId: String?,
        month: String?,
        search: String,
        limit: Int,
    ): Flow<List<EventWithProvenance>>

    /** 与 [transactionsFlow] 完全相同的筛选条件，但返回全库匹配条数（不受 LIMIT 影响）。 */
    @Query(
        """
        SELECT COUNT(*)
        FROM normalized_events e
        LEFT JOIN raw_records r ON r.rawId = e.rawId
        LEFT JOIN source_documents d ON d.documentId = COALESCE(e.documentId, r.documentId)
        LEFT JOIN event_categories m ON m.eventId = e.eventId
        WHERE (:providerId IS NULL OR :providerId = '' OR e.providerId = :providerId)
          AND (:categoryId IS NULL OR :categoryId = ''
               OR COALESCE(m.categoryId, e.suggestedCategory) = :categoryId
               OR EXISTS (
                   SELECT 1 FROM event_amount_splits s
                   WHERE s.eventId = e.eventId AND s.categoryId = :categoryId))
          AND (:month IS NULL OR :month = '' OR
               CASE
                   WHEN e.occurredAtText GLOB '[0-9][0-9][0-9][0-9][0-9][0-9][0-9][0-9]*'
                        AND substr(e.occurredAtText, 5, 1) <> '-'
                   THEN substr(e.occurredAtText, 1, 4) || '-' || substr(e.occurredAtText, 5, 2)
                   ELSE substr(replace(replace(replace(e.occurredAtText, '/', '-'), '年', '-'), '月', '-'), 1, 7)
               END = :month)
          AND (:search = '' OR instr(
                   lower(e.merchant || ' ' || e.product || ' ' || e.note || ' ' ||
                         e.paymentMethod || ' ' || e.transactionType || ' ' || e.sourceCategory || ' ' ||
                         e.eventType || ' ' || e.status || ' ' || e.providerId || ' ' ||
                         e.amountDecimal || ' ' || COALESCE(e.nativeId, '') || ' ' ||
                         COALESCE(d.fileName, '')),
                   lower(:search)) > 0)
        """,
    )
    fun matchingEventCountFlow(
        providerId: String?,
        categoryId: String?,
        month: String?,
        search: String,
    ): Flow<Int>

    /**
     * 流水汇总投影：筛选条件与 [transactionsFlow] **逐字相同**，但**不带 LIMIT**，
     * 因此覆盖全部匹配记录（不受界面 200 / 2000 条展示上限影响）。
     *
     * 只返回判定与金额累加需要的紧凑字段 + 用户手动决定；精确十进制累加由
     * [com.relos.personalfinance.data.TransactionSummaryCalculator] 在
     * [com.relos.personalfinance.data.TransactionRepository.observeSummary] 里完成。
     *
     * 查询 JOIN 了 `event_transfers`，所以手动标记变化会同时让列表与汇总失效重算。
     *
     * **不要用它做账务断言（S7.4）**：这个投影没有 JOIN `event_validity` /
     * `duplicate_source_decisions`，`validityDecision` 恒为 null，标了「无效」的记录
     * 仍会照常出现。真实账本口径请用 [reconciledSummaryRowsFlow]。
     */
    @Deprecated(
        message = "不含无效交易与重复来源决定，不能用于账务统计；请用 reconciledSummaryRowsFlow",
        ReplaceWith("reconciledSummaryRowsFlow(...)"),
    )
    @Query(
        """
        SELECT e.eventId AS eventId, e.providerId AS providerId,
               e.amountDecimal AS amountDecimal, e.currency AS currency,
               e.direction AS direction, e.status AS status, e.eventType AS eventType,
               e.quality AS quality, e.occurredAtText AS occurredAtText,
               t.decision AS selfTransferDecision,
               e.merchant AS merchant, e.product AS product, e.note AS note,
               e.transactionType AS transactionType, e.sourceCategory AS sourceCategory,
               e.paymentMethod AS paymentMethod,
               COALESCE(m.categoryId, e.suggestedCategory) AS effectiveCategory
        FROM normalized_events e
        LEFT JOIN raw_records r ON r.rawId = e.rawId
        LEFT JOIN source_documents d ON d.documentId = COALESCE(e.documentId, r.documentId)
        LEFT JOIN event_categories m ON m.eventId = e.eventId
        LEFT JOIN event_transfers t ON t.eventId = e.eventId
        WHERE (:providerId IS NULL OR :providerId = '' OR e.providerId = :providerId)
          AND (:categoryId IS NULL OR :categoryId = ''
               OR COALESCE(m.categoryId, e.suggestedCategory) = :categoryId
               OR EXISTS (
                   SELECT 1 FROM event_amount_splits s
                   WHERE s.eventId = e.eventId AND s.categoryId = :categoryId))
          AND (:month IS NULL OR :month = '' OR
               CASE
                   WHEN e.occurredAtText GLOB '[0-9][0-9][0-9][0-9][0-9][0-9][0-9][0-9]*'
                        AND substr(e.occurredAtText, 5, 1) <> '-'
                   THEN substr(e.occurredAtText, 1, 4) || '-' || substr(e.occurredAtText, 5, 2)
                   ELSE substr(replace(replace(replace(e.occurredAtText, '/', '-'), '年', '-'), '月', '-'), 1, 7)
               END = :month)
          AND (:search = '' OR instr(
                   lower(e.merchant || ' ' || e.product || ' ' || e.note || ' ' ||
                         e.paymentMethod || ' ' || e.transactionType || ' ' || e.sourceCategory || ' ' ||
                         e.eventType || ' ' || e.status || ' ' || e.providerId || ' ' ||
                         e.amountDecimal || ' ' || COALESCE(e.nativeId, '') || ' ' ||
                         COALESCE(d.fileName, '')),
                   lower(:search)) > 0)
        ORDER BY e.occurredAtText DESC, e.eventId ASC
        """,
    )
    fun summaryRowsFlow(
        providerId: String?,
        categoryId: String?,
        month: String?,
        search: String,
    ): Flow<List<TransactionSummaryRow>>

    // ------------------------------------- v0.5 关联后的列表 / 计数 / 汇总

    /**
     * v0.5 常规规范列表：筛选语义与 [transactionsFlow] 相同，但
     * - 已确认「同一笔交易」的银行影子（secondary）**不出现**；
     * - `providerId = CMB` 时，已配对的**钱包规范记录**也会命中（界面展示 支付宝*招商银行）；
     * - 搜索范围包含规范记录自己的 merchant/paymentMethod 与其银行来源的展示文本；
     * - 去影子、互转可见性、退款可见性全部在 SQL 里完成，所以 [limit] 是
     *   「按当前显示规则过滤之后」的条数 —— 前 200 笔被隐藏时仍能继续加载（审计 P0-10）。
     *
     * `refundTotalDecimal` / `netExpenseDecimal` / `refundParentEventId` 由仓库用
     * [java.math.BigDecimal] 补算（SQL 绝不做 REAL 求和），这里只给占位列。
     */
    @Query(
        LEDGER_LIST_SELECT + """
        FROM normalized_events e
""" + LEDGER_EVENT_JOINS + LEDGER_SHADOW_EXCLUSION + LEDGER_EVENT_FILTER + LEDGER_DISPLAY_FILTER + LEDGER_EVENT_ORDER + """
        LIMIT :limit
        """,
    )
    fun reconciledTransactionsFlow(
        providerId: String?,
        categoryId: String?,
        month: String?,
        search: String,
        limit: Int,
        merchant: String?,
        direction: String?,
        dateFrom: String?,
        dateTo: String?,
        selfTransferOnly: Boolean,
        excludeSelfTransfers: Boolean,
        refundVisibility: Int,
        sort: String,
        excludeInvalid: Int,
        /** v0.15：列表可见性（0 全部 / 1 排除已隐藏 / 2 只看已隐藏）。 */
        hiddenMode: Int,
        /** v0.15：「隐藏不计入个人收支的交易」规则算出的 `|id|id|` 串；空串 = 规则关闭。 */
        nonContributingCsv: String,
    ): Flow<List<EventWithProvenance>>

    /**
     * 与 [reconciledTransactionsFlow] **逐字相同**的筛选，返回全库匹配条数（不受 LIMIT 影响）。
     *
     * 两个数字同源、同一个函数：
     * - 「当前显示」= 传入真实 [LedgerViewOptions]；
     * - 「全部匹配」= 三个可见性参数都传默认值（`false/false/0`）。
     */
    @Query(
        """
        SELECT COUNT(*)
        FROM normalized_events e
""" + LEDGER_EVENT_JOINS + LEDGER_SHADOW_EXCLUSION + LEDGER_EVENT_FILTER + LEDGER_DISPLAY_FILTER + """
        """,
    )
    fun reconciledMatchingCountFlow(
        providerId: String?,
        categoryId: String?,
        month: String?,
        search: String,
        merchant: String?,
        direction: String?,
        dateFrom: String?,
        dateTo: String?,
        selfTransferOnly: Boolean,
        excludeSelfTransfers: Boolean,
        refundVisibility: Int,
        excludeInvalid: Int,
        hiddenMode: Int,
        nonContributingCsv: String,
    ): Flow<Int>

    /** 无搜索词时的快速匹配计数：跳过仅用于搜索文本的 `raw_records` / `source_documents` / `fp` 联表。 */
    @Query(
        """
        SELECT COUNT(*)
        FROM normalized_events e
""" + LEDGER_EVENT_JOINS_NO_SEARCH + LEDGER_SHADOW_EXCLUSION + LEDGER_EVENT_FILTER_NO_SEARCH + LEDGER_DISPLAY_FILTER + """
        """,
    )
    fun reconciledMatchingCountNoSearchFlow(
        providerId: String?,
        categoryId: String?,
        month: String?,
        merchant: String?,
        direction: String?,
        dateFrom: String?,
        dateTo: String?,
        selfTransferOnly: Boolean,
        excludeSelfTransfers: Boolean,
        refundVisibility: Int,
        excludeInvalid: Int,
        hiddenMode: Int,
        nonContributingCsv: String,
    ): Flow<Int>

    /**
     * 账本里出现过的月份（`yyyy-MM`，倒序）。
     * 兼容 `yyyy-MM-dd`、`yyyy/MM/dd`、`yyyy年MM月dd日` 与紧凑 `yyyyMMdd` 写法；
     * 无法识别成月份的原文不会出现在结果里。
     */
    @Query(
        """
        SELECT DISTINCT substr(e.occurredDateIso, 1, 7) AS monthKey
        FROM normalized_events e
        WHERE length(e.occurredDateIso) = 10
          AND substr(e.occurredDateIso, 1, 4) BETWEEN '1990' AND '2100'
          AND substr(e.occurredDateIso, 6, 2) BETWEEN '01' AND '12'
        ORDER BY monthKey DESC
        """,
    )
    fun availableMonthsFlow(): Flow<List<String>>

    /**
     * v0.5 汇总投影：筛选语义与 [reconciledTransactionsFlow] **逐字相同**（同样去掉银行影子），
     * 但不带 LIMIT，因此覆盖全部匹配记录。
     *
     * 退款可见性在这里固定传 `0`（不折叠）：汇总需要看到原始退款行才能把
     * 「计入 / 已抵扣 / 未匹配 / 本金 / 待复核」五个桶的条数算平（见
     * [TransactionSummary] 的恒等式），折叠只影响列表怎么摆。
     */
    @Query(
        LEDGER_SUMMARY_SELECT + """
        FROM normalized_events e
""" + LEDGER_EVENT_JOINS + LEDGER_SHADOW_EXCLUSION + LEDGER_EVENT_FILTER + """
        """,
    )
    fun reconciledSummaryRowsFlow(
        providerId: String?,
        categoryId: String?,
        month: String?,
        search: String,
        merchant: String?,
        direction: String?,
        dateFrom: String?,
        dateTo: String?,
        selfTransferOnly: Boolean,
        excludeSelfTransfers: Boolean,
        refundVisibility: Int,
        excludeInvalid: Int,
    ): Flow<List<TransactionSummaryRow>>

    /** 无搜索词时的快速汇总/统计投影：与 [reconciledSummaryRowsFlow] 语义完全一致，跳过 4 张仅搜索用联表。 */
    @Query(
        LEDGER_SUMMARY_SELECT + """
        FROM normalized_events e
""" + LEDGER_EVENT_JOINS_NO_SEARCH + LEDGER_SHADOW_EXCLUSION + LEDGER_EVENT_FILTER_NO_SEARCH + """
        """,
    )
    fun reconciledSummaryRowsNoSearchFlow(
        providerId: String?,
        categoryId: String?,
        month: String?,
        merchant: String?,
        direction: String?,
        dateFrom: String?,
        dateTo: String?,
        selfTransferOnly: Boolean,
        excludeSelfTransfers: Boolean,
        refundVisibility: Int,
        excludeInvalid: Int,
    ): Flow<List<TransactionSummaryRow>>

    /**
     * v0.5 独立参考计数：当前筛选范围里被省去的银行影子记录数。
     *
     * 影子自己的月份/分类不算数（口径以钱包规范记录为准），因此条件作用在 primary 上；
     * 这个计数**不进入** `matchingCount` 的恒等式。
     */
    @Query(
        """
        SELECT COUNT(DISTINCT sh.secondaryEventId)
        FROM event_links sh
        JOIN normalized_events e ON e.eventId = sh.primaryEventId
""" + LEDGER_EVENT_JOINS + """
        WHERE sh.kind = 'SAME_TRANSACTION'
""" + LEDGER_EVENT_FILTER + """
        """,
    )
    fun reconciledSourceCountFlow(
        providerId: String?,
        categoryId: String?,
        month: String?,
        search: String,
        merchant: String?,
        direction: String?,
        dateFrom: String?,
        dateTo: String?,
        selfTransferOnly: Boolean,
        excludeSelfTransfers: Boolean,
        refundVisibility: Int,
        excludeInvalid: Int,
    ): Flow<Int>

    /** 无搜索词时的快速影子参考计数。 */
    @Query(
        """
        SELECT COUNT(DISTINCT sh.secondaryEventId)
        FROM event_links sh
        JOIN normalized_events e ON e.eventId = sh.primaryEventId
""" + LEDGER_EVENT_JOINS_NO_SEARCH + """
        WHERE sh.kind = 'SAME_TRANSACTION'
""" + LEDGER_EVENT_FILTER_NO_SEARCH + """
        """,
    )
    fun reconciledSourceCountNoSearchFlow(
        providerId: String?,
        categoryId: String?,
        month: String?,
        merchant: String?,
        direction: String?,
        dateFrom: String?,
        dateTo: String?,
        selfTransferOnly: Boolean,
        excludeSelfTransfers: Boolean,
        refundVisibility: Int,
        excludeInvalid: Int,
    ): Flow<Int>
    @Query("SELECT COUNT(*) FROM normalized_events WHERE eventId = :eventId")
    suspend fun eventExists(eventId: String): Int

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertEventCategory(category: EventCategoryEntity)

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertEventCategories(categories: List<EventCategoryEntity>)

    @Query("DELETE FROM event_categories WHERE eventId = :eventId")
    suspend fun deleteEventCategory(eventId: String): Int

    @Query("DELETE FROM event_categories WHERE eventId IN (SELECT eventId FROM normalized_events WHERE merchant = :merchant)")
    suspend fun deleteEventCategoriesByMerchant(merchant: String): Int

    @Query("DELETE FROM event_categories WHERE eventId IN (SELECT e.eventId FROM normalized_events e LEFT JOIN event_categories c ON c.eventId = e.eventId WHERE COALESCE(c.categoryId, e.suggestedCategory) = :category)")
    suspend fun deleteEventCategoriesByEffectiveCategory(category: String): Int

    /**
     * 写入/覆盖用户的本人互转决定（[EventTransferEntity.decision] = SELF / NOT_SELF）。
     * 调用方必须先确认事件真实存在，避免留下指向幽灵事件的决定。
     */
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertEventTransfer(transfer: EventTransferEntity)

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertEventTransfers(transfers: List<EventTransferEntity>)

    /** 清除决定：回到「未决定」，提示规则可以再次生效。 */
    @Query("DELETE FROM event_transfers WHERE eventId = :eventId")
    suspend fun deleteEventTransfer(eventId: String): Int

    @Query("DELETE FROM event_transfers WHERE eventId IN (SELECT eventId FROM normalized_events WHERE merchant = :merchant)")
    suspend fun deleteEventTransfersByMerchant(merchant: String): Int

    @Query("SELECT eventId FROM normalized_events WHERE merchant = :merchant ORDER BY eventId ASC")
    suspend fun eventIdsByMerchant(merchant: String): List<String>

    /**
     * v0.13.29「按商户记住分类」用：该商户下**还没有手动分类**的记录。
     *
     * 只补没有手动分类的行 —— 用户已经逐笔改过的不碰，否则「记住规则」
     * 会变成「悄悄覆盖我上次的手动调整」。
     */
    @Query(
        """
        SELECT e.eventId FROM normalized_events e
        LEFT JOIN event_categories c ON c.eventId = e.eventId
        WHERE c.eventId IS NULL AND lower(trim(e.merchant)) = lower(trim(:merchant))
        ORDER BY e.eventId ASC
        """,
    )
    suspend fun eventIdsByMerchantWithoutCategory(merchant: String): List<String>

    @Query("SELECT e.eventId FROM normalized_events e LEFT JOIN event_categories c ON c.eventId = e.eventId WHERE COALESCE(c.categoryId, e.suggestedCategory) = :category ORDER BY e.eventId ASC")
    suspend fun eventIdsByEffectiveCategory(category: String): List<String>

    /**
     * 审计 D-05：批量改分类前先算清影响面（N 笔、跨哪些月份、其中多少笔已有手动分类）。
     * 用一条聚合查询，避免把整批 eventId 拉到内存。
     */
    @Query(
        """
        SELECT COUNT(*) AS affectedCount,
               SUM(CASE WHEN c.categoryId IS NOT NULL THEN 1 ELSE 0 END) AS manualCount,
               MIN(e.occurredAtText) AS earliest,
               MAX(e.occurredAtText) AS latest
        FROM normalized_events e
        LEFT JOIN event_categories c ON c.eventId = e.eventId
        WHERE e.merchant = :merchant
        """,
    )
    suspend fun categoryBulkPreviewForMerchant(merchant: String): CategoryBulkPreviewRow

    @Query(
        """
        SELECT COUNT(*) AS affectedCount,
               SUM(CASE WHEN c.categoryId IS NOT NULL THEN 1 ELSE 0 END) AS manualCount,
               MIN(e.occurredAtText) AS earliest,
               MAX(e.occurredAtText) AS latest
        FROM normalized_events e
        LEFT JOIN event_categories c ON c.eventId = e.eventId
        WHERE COALESCE(c.categoryId, e.suggestedCategory) = :category
        """,
    )
    suspend fun categoryBulkPreviewForCategory(category: String): CategoryBulkPreviewRow

    @Query("SELECT COUNT(*) FROM event_transfers")
    suspend fun eventTransferCount(): Int

    @Query("SELECT * FROM event_transfers WHERE eventId = :eventId")
    suspend fun eventTransfer(eventId: String): EventTransferEntity?

    @Query("SELECT * FROM event_categories WHERE eventId = :eventId")
    suspend fun eventCategoryOf(eventId: String): EventCategoryEntity?

    @Query("SELECT COUNT(*) FROM event_categories")
    suspend fun eventCategoryCount(): Int

    /** 还缺展示元数据的事件所在的文档（去重）。 */
    @Query(
        """
        SELECT DISTINCT COALESCE(e.documentId, r.documentId) AS documentId
        FROM normalized_events e
        LEFT JOIN raw_records r ON r.rawId = e.rawId
        WHERE e.metadataVersion = 0 AND COALESCE(e.documentId, r.documentId) IS NOT NULL
        """,
    )
    suspend fun documentIdsNeedingMetadata(): List<String>

    /** 指定文档下还缺展示元数据的事件（metadataVersion = 0）。 */
    @Query(
        """
        SELECT e.* FROM normalized_events e
        LEFT JOIN raw_records r ON r.rawId = e.rawId
        WHERE e.metadataVersion = 0
          AND (e.documentId = :documentId OR r.documentId = :documentId)
        ORDER BY COALESCE(e.sourceRowNumber, r.rowIndex) ASC, e.eventId ASC
        """,
    )
    suspend fun eventsNeedingMetadata(documentId: String): List<NormalizedEventEntity>

    /**
     * 指定源文档写入的事件 ID。v0.7 自动匹配用它限定「本次新导入的记录」，
     * 避免用户取消关联后，下一次导入其他账单又把旧配对自动写回。
     */
    @Query(
        """
        SELECT e.eventId FROM normalized_events e
        LEFT JOIN raw_records r ON r.rawId = e.rawId
        WHERE e.documentId = :documentId OR r.documentId = :documentId
        """,
    )
    suspend fun eventIdsForDocument(documentId: String): List<String>

    /**
     * 补齐展示元数据：只写展示字段 + 建议分类 + 版本号。
     * `metadataVersion = 0` 是乐观条件，避免覆盖并发写入/已补齐的行；
     * 金额、时间、指纹、原始行关联、事件 ID 一律不动。
     */
    @Query(
        """
        UPDATE normalized_events
        SET merchant = :merchant, product = :product, note = :note,
            paymentMethod = :paymentMethod, transactionType = :transactionType,
            sourceCategory = :sourceCategory, suggestedCategory = :suggestedCategory,
            categoryOrigin = :categoryOrigin, metadataVersion = :metadataVersion
        WHERE eventId = :eventId AND metadataVersion = 0
        """,
    )
    suspend fun updateEventMetadata(
        eventId: String,
        merchant: String,
        product: String,
        note: String,
        paymentMethod: String,
        transactionType: String,
        sourceCategory: String,
        suggestedCategory: String,
        categoryOrigin: String,
        metadataVersion: Int,
    ): Int

    /** 修复无原生流水号账单的规范化日期；原始行、指纹和事件 ID 保持不变。 */
    @Query("UPDATE normalized_events SET occurredAtText = :occurredAtText, occurredDateIso = :occurredDateIso WHERE eventId = :eventId")
    suspend fun updateEventOccurredAt(
        eventId: String,
        occurredAtText: String,
        occurredDateIso: String = NormalizedDateIso.extract(occurredAtText),
    ): Int

    /** 找出尚未填充规范日期索引列（如非常规单位数月/日写法）的历史事件，供升级后首次启动自动补刷。 */
    @Query("SELECT eventId, occurredAtText FROM normalized_events WHERE occurredDateIso = '' AND occurredAtText <> ''")
    suspend fun eventsNeedingDateIsoBackfill(): List<EventOccurredAtProjection>

    @Query("UPDATE normalized_events SET occurredDateIso = :occurredDateIso WHERE eventId = :eventId AND occurredDateIso = ''")
    suspend fun updateEventOccurredDateIso(eventId: String, occurredDateIso: String): Int

    @Query("UPDATE normalized_events SET quality = :quality WHERE eventId IN (:eventIds)")
    suspend fun updateEventQuality(eventIds: List<String>, quality: String)

    /** 规则升级后修复旧版支付宝“ 不计收支 ”留下的 UNKNOWN 方向。 */
    @Query("SELECT * FROM normalized_events WHERE direction = 'UNKNOWN'")
    suspend fun unknownDirectionEvents(): List<NormalizedEventEntity>

    @Query("UPDATE normalized_events SET direction = :direction, quality = :quality WHERE eventId = :eventId AND direction = 'UNKNOWN'")
    suspend fun updateEventDirectionAndQuality(eventId: String, direction: String, quality: String): Int

    @Query(
        """
        SELECT eventFingerprint FROM normalized_events
        WHERE providerId = :providerId AND accountId = :accountId AND documentId = :documentId
        """,
    )
    suspend fun fingerprintsOfDocument(
        providerId: String,
        accountId: String,
        documentId: String,
    ): List<String>

    /**
     * v1 遗留的「无订单号」事件（迁移后 importAttemptId 仍为 NULL）。
     *
     * v0.1 的行号是「去掉空行后的序号」，v0.2 改成真实物理行号，因此同一份含空行的
     * 文件升级后重导会让 `R|...|sha|行号` 指纹漂移。这里取回旧事件用于按语义元组
     * 做**多重集**匹配（保留同金额多笔交易的数量，不能简单去重）。
     */
    @Query(
        """
        SELECT eventId AS eventId, eventFingerprint AS eventFingerprint, eventType AS eventType,
               direction AS direction, amountDecimal AS amountDecimal, currency AS currency,
               occurredAtText AS occurredAtText, status AS status
        FROM normalized_events
        WHERE providerId = :providerId AND accountId = :accountId AND documentId = :documentId
          AND nativeId IS NULL AND importAttemptId IS NULL
        """,
    )
    suspend fun legacyUnnumberedEvents(
        providerId: String,
        accountId: String,
        documentId: String,
    ): List<LegacyUnnumberedEvent>

    /**
     * 同一原生订单号在本平台账户下已有的全部事件。
     * v1 指纹只含订单号，所以升级后必须按语义元组逐条比较才能保持幂等又不丢退款/状态变体。
     */
    @Query(
        """
        SELECT eventId AS eventId, eventType AS eventType, direction AS direction,
               amountDecimal AS amountDecimal, currency AS currency,
               occurredAtText AS occurredAtText, status AS status
        FROM normalized_events
        WHERE providerId = :providerId AND accountId = :accountId AND nativeId = :nativeId
        """,
    )
    suspend fun existingNativeEvents(
        providerId: String,
        accountId: String,
        nativeId: String,
    ): List<ExistingNativeEvent>

    /**
     * 取本账户下「没有原生订单号」的历史记录，用于识别跨文件候选重复。
     * 返回结构化字段而不是拼接好的字符串，由调用方用 [EventIdentity.canonicalAmount]
     * 统一规范化，避免 `12.50` 与 `12.5` 被当成不同金额。
     * [ownDocumentId] 排除当前文档自己的历史行，保证同一文件重复导入时不会误报。
     */
    @Query(
        """
         SELECT e.eventId AS eventId, e.direction AS direction,
                e.amountDecimal AS amountDecimal, e.occurredAtText AS occurredAtText,
                e.eventType AS eventType, e.currency AS currency, e.status AS status,
                COALESCE(e.documentId, r.documentId) AS documentId,
                COALESCE(e.sourceRowNumber, r.rowIndex) AS sourceRowNumber
         FROM normalized_events e
         LEFT JOIN raw_records r ON r.rawId = e.rawId
         WHERE e.providerId = :providerId
           AND e.accountId = :accountId
           AND e.nativeId IS NULL
           AND (e.documentId IS NULL OR e.documentId <> :ownDocumentId)
        """,
    )
    suspend fun unnumberedEventKeys(
        providerId: String,
        accountId: String,
        ownDocumentId: String,
    ): List<UnnumberedEventKey>

    // ------------------------------------------------ v0.5 关联（event_links）

    /** 写入一条用户手动确认的关联。冲突（重复/唯一约束）由调用方转成中文错误。 */
    @Insert(onConflict = OnConflictStrategy.ABORT)
    suspend fun insertEventLink(link: EventLinkEntity)

    @Query("DELETE FROM event_links WHERE linkId = :linkId")
    suspend fun deleteEventLink(linkId: String): Int

    @Query("DELETE FROM event_links WHERE kind = :kind AND secondaryEventId = :secondaryEventId")
    suspend fun deleteEventLinksByKindAndSecondary(kind: String, secondaryEventId: String): Int

    @Query(
        """
        SELECT DISTINCT secondaryEventId
        FROM event_links
        WHERE kind = 'SAME_TRANSACTION' AND primaryEventId IN (:eventIds)
        """,
    )
    suspend fun sameTransactionSecondariesByPrimaryIds(eventIds: List<String>): List<String>

    /**
     * 清空某一类关联（v0.13.13：「重建退款关联」用）。
     *
     * 只按 kind 删，不碰 SAME_TRANSACTION，也不碰任何交易本身。
     */
    @Query("DELETE FROM event_links WHERE kind = :kind")
    suspend fun deleteEventLinksOfKind(kind: String): Int

    @Query("SELECT * FROM event_links WHERE linkId = :linkId")
    suspend fun eventLink(linkId: String): EventLinkEntity?

    @Query("SELECT COUNT(*) FROM event_links")
    suspend fun eventLinkCount(): Int

    /** 该事件参与的任何关联（两个方向）条数；用于「已有关系不得改 SELF」的校验。 */
    @Query("SELECT COUNT(*) FROM event_links WHERE primaryEventId = :eventId OR secondaryEventId = :eventId")
    suspend fun eventLinkCountOf(eventId: String): Int

    @Query(
        "SELECT COUNT(*) FROM event_links WHERE kind = :kind AND " +
            "(primaryEventId = :eventId OR secondaryEventId = :eventId)",
    )
    suspend fun eventLinkCountOfKind(eventId: String, kind: String): Int

    /** 详情页：该事件参与的全部关联（两个方向），关联变化会自动刷新。 */
    @Query(
        """
        SELECT * FROM event_links
        WHERE primaryEventId = :eventId OR secondaryEventId = :eventId
        ORDER BY createdAtEpochMs ASC, linkId ASC
        """,
    )
    fun eventLinksOf(eventId: String): Flow<List<EventLinkEntity>>

    /** 紧凑关联投影（含创建时间与全额退款标记，供撤销原样写回）。 */
    @Query(
        """
        SELECT linkId AS linkId, kind AS kind, primaryEventId AS primaryEventId,
               secondaryEventId AS secondaryEventId, origin AS origin,
               createdAtEpochMs AS createdAtEpochMs, isFullRefund AS isFullRefund
        FROM event_links
        """,
    )
    suspend fun allEventLinks(): List<EventLinkRow>

    /** 在重建事务中只删除预览明确列出的自动关联，人工/来源不明关联始终保留。 */
    @Query("DELETE FROM event_links WHERE linkId IN (:linkIds)")
    suspend fun deleteEventLinksByIds(linkIds: List<String>): Int

    /** 全部退款关联的紧凑投影（金额为原始十进制文本，绝不用 REAL）。 */
    @Query(
        """
        SELECT l.linkId AS linkId, l.primaryEventId AS primaryEventId,
               l.secondaryEventId AS secondaryEventId,
               s.amountDecimal AS amountDecimal, s.currency AS currency
        FROM event_links l
        JOIN normalized_events s ON s.eventId = l.secondaryEventId
        WHERE l.kind = 'REFUND'
        """,
    )
    suspend fun refundLinkRows(): List<RefundLinkRow>

    /** 汇总用：全部退款关联（Flow，关联变化会让汇总失效重算）。 */
    @Query(
        """
        SELECT l.linkId AS linkId, l.primaryEventId AS primaryEventId,
               l.secondaryEventId AS secondaryEventId,
               s.amountDecimal AS amountDecimal, s.currency AS currency
        FROM event_links l
        JOIN normalized_events s ON s.eventId = l.secondaryEventId
        WHERE l.kind = 'REFUND'
        """,
    )
    fun refundLinkRowsFlow(): Flow<List<RefundLinkRow>>

    @Query(
        """
        SELECT l.linkId AS linkId, l.primaryEventId AS primaryEventId,
               l.secondaryEventId AS secondaryEventId,
               s.amountDecimal AS amountDecimal, s.currency AS currency
        FROM event_links l
        JOIN normalized_events s ON s.eventId = l.secondaryEventId
        WHERE l.kind = 'REFUND' AND l.primaryEventId = :primaryEventId
        """,
    )
    suspend fun refundLinksOfEvent(primaryEventId: String): List<RefundLinkRow>

    /** 指定事件集合涉及的退款关联（原消费或退款任一侧命中）。 */
    @Query(
        """
        SELECT l.linkId AS linkId, l.primaryEventId AS primaryEventId,
               l.secondaryEventId AS secondaryEventId,
               s.amountDecimal AS amountDecimal, s.currency AS currency
        FROM event_links l
        JOIN normalized_events s ON s.eventId = l.secondaryEventId
        WHERE l.kind = 'REFUND' AND (l.primaryEventId IN (:eventIds) OR l.secondaryEventId IN (:eventIds))
        """,
    )
    suspend fun refundLinkRowsFor(eventIds: List<String>): List<RefundLinkRow>

    @Query("SELECT * FROM normalized_events WHERE eventId = :eventId")
    suspend fun eventById(eventId: String): NormalizedEventEntity?

    @Query(
        """
        SELECT e.eventId AS eventId, e.providerId AS providerId, e.occurredAtText AS occurredAtText,
               e.direction AS direction, e.amountDecimal AS amountDecimal, e.currency AS currency,
               e.status AS status, e.eventType AS eventType, e.quality AS quality,
               e.nativeId AS nativeId,
               COALESCE(e.documentId, r.documentId) AS documentId,
               COALESCE(e.sourceRowNumber, r.rowIndex) AS sourceRowNumber,
               d.fileName AS fileName, d.sha256 AS fileSha256, r.parserVersion AS rowParserVersion,
               e.merchant AS merchant, e.product AS product, e.note AS note,
               e.paymentMethod AS paymentMethod, e.transactionType AS transactionType,
               e.sourceCategory AS sourceCategory, e.suggestedCategory AS suggestedCategory,
               e.categoryOrigin AS categoryOrigin, e.metadataVersion AS metadataVersion,
               m.categoryId AS manualCategory,
               COALESCE(m.categoryId, e.suggestedCategory) AS effectiveCategory,
               CASE WHEN m.categoryId IS NOT NULL THEN 'MANUAL' ELSE e.categoryOrigin END
                   AS effectiveCategoryOrigin,
               t.decision AS selfTransferDecision,
               fp.providerId AS fundingProviderId, fp.eventId AS fundingEventId,
               sl.linkId AS sameTransactionLinkId,
               '0.00' AS refundTotalDecimal, NULL AS netExpenseDecimal,
               NULL AS refundParentEventId
        FROM normalized_events e
        LEFT JOIN raw_records r ON r.rawId = e.rawId
        LEFT JOIN source_documents d ON d.documentId = COALESCE(e.documentId, r.documentId)
        LEFT JOIN event_categories m ON m.eventId = e.eventId
        LEFT JOIN event_transfers t ON t.eventId = e.eventId
        LEFT JOIN event_links sl ON sl.kind = 'SAME_TRANSACTION' AND sl.primaryEventId = e.eventId
        LEFT JOIN normalized_events fp ON fp.eventId = sl.secondaryEventId
        WHERE e.eventId = :eventId
        """,
    )
    suspend fun eventWithProvenanceById(eventId: String): EventWithProvenance?

    /** 候选命中后按 ID 批量取完整投影（保持调用方给定的顺序）。 */
    @Query(
        """
        SELECT e.eventId AS eventId, e.providerId AS providerId, e.occurredAtText AS occurredAtText,
               e.direction AS direction, e.amountDecimal AS amountDecimal, e.currency AS currency,
               e.status AS status, e.eventType AS eventType, e.quality AS quality,
               e.nativeId AS nativeId,
               COALESCE(e.documentId, r.documentId) AS documentId,
               COALESCE(e.sourceRowNumber, r.rowIndex) AS sourceRowNumber,
               d.fileName AS fileName, d.sha256 AS fileSha256, r.parserVersion AS rowParserVersion,
               e.merchant AS merchant, e.product AS product, e.note AS note,
               e.paymentMethod AS paymentMethod, e.transactionType AS transactionType,
               e.sourceCategory AS sourceCategory, e.suggestedCategory AS suggestedCategory,
               e.categoryOrigin AS categoryOrigin, e.metadataVersion AS metadataVersion,
               m.categoryId AS manualCategory,
               COALESCE(m.categoryId, e.suggestedCategory) AS effectiveCategory,
               CASE WHEN m.categoryId IS NOT NULL THEN 'MANUAL' ELSE e.categoryOrigin END
                   AS effectiveCategoryOrigin,
               t.decision AS selfTransferDecision,
               fp.providerId AS fundingProviderId, fp.eventId AS fundingEventId,
               sl.linkId AS sameTransactionLinkId,
               '0.00' AS refundTotalDecimal, NULL AS netExpenseDecimal,
               NULL AS refundParentEventId
        FROM normalized_events e
        LEFT JOIN raw_records r ON r.rawId = e.rawId
        LEFT JOIN source_documents d ON d.documentId = COALESCE(e.documentId, r.documentId)
        LEFT JOIN event_categories m ON m.eventId = e.eventId
        LEFT JOIN event_transfers t ON t.eventId = e.eventId
        LEFT JOIN event_links sl ON sl.kind = 'SAME_TRANSACTION' AND sl.primaryEventId = e.eventId
        LEFT JOIN normalized_events fp ON fp.eventId = sl.secondaryEventId
        WHERE e.eventId IN (:eventIds)
        """,
    )
    suspend fun eventsWithProvenanceByIds(eventIds: List<String>): List<EventWithProvenance>

    /**
     * 候选扫描：只按币种/方向/平台/搜索做粗过滤，金额与时间在仓库里用 BigDecimal +
     * 保守日期解析判定（避免 SQL 把 TEXT 金额转成 REAL）。[scanLimit] 只是内存保护上限。
     *
     * v0.6：方向改为**列表**，这样寻找退款时可以把方向 UNKNOWN（支付宝把退款记为
     * 「不计收支」）一并扫出来，再由 [com.relos.personalfinance.data.RefundRecognition]
     * 严格过滤；其他 UNKNOWN 记录不会因此放行。
     */
    @Query(
        """
        SELECT e.eventId AS eventId, e.providerId AS providerId, e.direction AS direction,
               e.amountDecimal AS amountDecimal, e.currency AS currency, e.status AS status,
               e.eventType AS eventType, e.quality AS quality, e.occurredAtText AS occurredAtText,
               e.nativeId AS nativeId, COALESCE(e.documentId, r.documentId) AS documentId,
               COALESCE(e.sourceRowNumber, r.rowIndex) AS sourceRowNumber,
               e.merchant AS merchant, e.product AS product, e.note AS note,
               e.paymentMethod AS paymentMethod, t.decision AS selfTransferDecision,
               e.transactionType AS transactionType, e.sourceCategory AS sourceCategory
        FROM normalized_events e
        LEFT JOIN raw_records r ON r.rawId = e.rawId
        LEFT JOIN event_transfers t ON t.eventId = e.eventId
        WHERE (:currency = '' OR e.currency = :currency)
          AND (:directionsEmpty = 1 OR e.direction IN (:directions))
          AND (:providerId = '' OR e.providerId = :providerId)
          AND (:excludeProviderId = '' OR e.providerId <> :excludeProviderId)
          AND (:search = '' OR instr(
                   lower(e.merchant || ' ' || e.product || ' ' || e.note || ' ' || e.paymentMethod
                         || ' ' || e.amountDecimal || ' ' || e.status || ' ' || e.eventType
                         || ' ' || COALESCE(e.nativeId, '')),
                   lower(:search)) > 0)
        ORDER BY e.occurredAtText DESC, e.eventId ASC
        LIMIT :scanLimit
        """,
    )
    suspend fun candidateRows(
        currency: String,
        directions: List<String>,
        directionsEmpty: Int,
        providerId: String,
        excludeProviderId: String,
        search: String,
        scanLimit: Int,
    ): List<LinkCandidateRow>

    /**
     * v0.6 全局退款建议用的**一次**紧凑扫描（不带平台/方向过滤，最多 [scanLimit] 行）。
     *
     * 只读判定需要的列（含展示元数据），富投影只为最终返回的建议读取，
     * 避免「每个退款锚点 × 5000 行富投影」的放大。
     */
    @Query(
        """
        SELECT e.eventId AS eventId, e.providerId AS providerId, e.direction AS direction,
               e.amountDecimal AS amountDecimal, e.currency AS currency, e.status AS status,
               e.eventType AS eventType, e.quality AS quality, e.occurredAtText AS occurredAtText,
               e.nativeId AS nativeId, COALESCE(e.documentId, r.documentId) AS documentId,
               COALESCE(e.sourceRowNumber, r.rowIndex) AS sourceRowNumber,
               e.merchant AS merchant, e.product AS product, e.note AS note,
               e.paymentMethod AS paymentMethod, t.decision AS selfTransferDecision,
               e.transactionType AS transactionType, e.sourceCategory AS sourceCategory
        FROM normalized_events e
        LEFT JOIN raw_records r ON r.rawId = e.rawId
        LEFT JOIN event_transfers t ON t.eventId = e.eventId
        ORDER BY e.occurredAtText DESC, e.eventId ASC
        LIMIT :scanLimit
        """,
    )
    suspend fun compactRows(scanLimit: Int): List<LinkCandidateRow>

    /**
     * v0.13.15：某笔原付款**已匹配的全部退款**，逐条列出。
     *
     * 一笔支付可以分多次退（淘宝、酒店、机票很常见）。只显示「已退 ¥X」会让人
     * 以为只有一笔退款；这里把每一笔的日期/金额/状态都拿出来，界面才能显示
     * 「已退 3 笔 · 合计 ¥60 · 剩余 ¥40」并允许逐笔取消关联。
     */
    @Query(
        """
        SELECT e.eventId AS eventId, l.linkId AS linkId, e.occurredAtText AS occurredAtText,
               e.amountDecimal AS amountDecimal, e.currency AS currency, e.status AS status,
               e.merchant AS merchant, e.product AS product, e.direction AS direction,
               e.quality AS quality
        FROM event_links l
        JOIN normalized_events e ON e.eventId = l.secondaryEventId
        WHERE l.kind = 'REFUND' AND l.primaryEventId = :primaryEventId
        ORDER BY e.occurredAtText ASC, e.eventId ASC
        """,
    )
    suspend fun refundParts(primaryEventId: String): List<RefundPart>

    // ---- v0.6 多分类金额拆分 ----

    /** 一笔交易的已保存拆分项，按位置升序（v0.6）。 */
    @Query("SELECT * FROM event_amount_splits WHERE eventId = :eventId ORDER BY position ASC")
    fun observeSplitsFlow(eventId: String): Flow<List<EventAmountSplitEntity>>

    /** 全库拆分项（统计聚合用，按 eventId / position 排序）。 */
    @Query("SELECT * FROM event_amount_splits ORDER BY eventId ASC, position ASC")
    fun observeAllSplitsFlow(): Flow<List<EventAmountSplitEntity>>

    /** 一键事务读取某笔交易的拆分项（原子保存后回读）。 */
    @Query("SELECT * FROM event_amount_splits WHERE eventId = :eventId ORDER BY position ASC")
    suspend fun splitsForEvent(eventId: String): List<EventAmountSplitEntity>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertSplits(splits: List<EventAmountSplitEntity>)

    /** 清空某笔交易的全部拆分项（= 恢复单分类行为）。 */
    @Query("DELETE FROM event_amount_splits WHERE eventId = :eventId")
    suspend fun clearSplits(eventId: String): Int

    // ------------------------------------------------ 删除已导入账单（级联清理）

    /** 按事件 ID 批量清理分类覆盖（用于删除账单时清掉这些事件的手动分类）。 */
    @Query("DELETE FROM event_categories WHERE eventId IN (:eventIds)")
    suspend fun deleteEventCategoriesByEventIds(eventIds: List<String>): Int

    /** 按事件 ID 批量清理本人互转标记。 */
    @Query("DELETE FROM event_transfers WHERE eventId IN (:eventIds)")
    suspend fun deleteEventTransfersByEventIds(eventIds: List<String>): Int

    /** 按事件 ID 批量清理金额拆分项。 */
    @Query("DELETE FROM event_amount_splits WHERE eventId IN (:eventIds)")
    suspend fun deleteSplitsByEventIds(eventIds: List<String>): Int

    /** 按事件 ID 批量清理退款/互转关联（该事件作为任一端）。 */
    @Query("DELETE FROM event_links WHERE primaryEventId IN (:eventIds) OR secondaryEventId IN (:eventIds)")
    suspend fun deleteEventLinksByEventIds(eventIds: List<String>): Int

    /**
     * 删除某份源文档下（或其原始行所属文档下）的全部规范化事件。
     * 文档 ID 关联新老两套：新事件 e.documentId 直接指向文档，老事件经 raw_records.documentId 归属。
     */
    @Query(
        """
        DELETE FROM normalized_events
        WHERE documentId = :documentId
           OR rawId IN (SELECT rawId FROM raw_records WHERE documentId = :documentId)
        """,
    )
    suspend fun deleteEventsOfDocument(documentId: String): Int

    /** 删除某份源文档的全部原始行。 */
    @Query("DELETE FROM raw_records WHERE documentId = :documentId")
    suspend fun deleteRawRecords(documentId: String): Int

    /** 删除源文档记录本身。 */
    @Query("DELETE FROM source_documents WHERE documentId = :documentId")
    suspend fun deleteSourceDocument(documentId: String): Int

    /** 删除指向该文档的全部导入审计记录。 */
    @Query("DELETE FROM import_attempts WHERE documentId = :documentId")
    suspend fun deleteAttemptsByDocument(documentId: String): Int

    /** 当前源文档被多少条导入审计记录引用。重复导入时同一个 documentId 会被共享。 */
    @Query("SELECT COUNT(*) FROM import_attempts WHERE documentId = :documentId")
    suspend fun attemptCountByDocument(documentId: String): Int

    /** 当前源文档的导入审计记录 ID，用于删除前向用户说明共享关系。 */
    @Query("SELECT attemptId FROM import_attempts WHERE documentId = :documentId ORDER BY createdAtEpochMs ASC, attemptId ASC")
    suspend fun attemptIdsByDocument(documentId: String): List<String>

    /** 当前源文档包含的原始行数，包含无效/重复/页脚行。 */
    @Query("SELECT COUNT(*) FROM raw_records WHERE documentId = :documentId")
    suspend fun rawRecordCountByDocument(documentId: String): Int

    /** 当前源文档事件涉及的退款/同账/跨来源关联数。 */
    @Query(
        """
        SELECT COUNT(*) FROM event_links
        WHERE primaryEventId IN (
            SELECT e.eventId FROM normalized_events e
            LEFT JOIN raw_records r ON r.rawId = e.rawId
            WHERE e.documentId = :documentId OR r.documentId = :documentId
        )
        OR secondaryEventId IN (
            SELECT e.eventId FROM normalized_events e
            LEFT JOIN raw_records r ON r.rawId = e.rawId
            WHERE e.documentId = :documentId OR r.documentId = :documentId
        )
        """,
    )
    suspend fun eventLinkCountByDocument(documentId: String): Int

    /** 当前源文档事件的金额拆分项数。 */
    @Query(
        """
        SELECT COUNT(*) FROM event_amount_splits
        WHERE eventId IN (
            SELECT e.eventId FROM normalized_events e
            LEFT JOIN raw_records r ON r.rawId = e.rawId
            WHERE e.documentId = :documentId OR r.documentId = :documentId
        )
        """,
    )
    suspend fun splitCountByDocument(documentId: String): Int

    // ------------------------------------------------ v0.13.4 无效交易（event_validity）

    /** 写入/覆盖一条无效交易决定（用户决定优先于规则，重复执行幂等）。 */
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertEventValidity(row: EventValidityEntity)

    @Query("SELECT * FROM event_validity WHERE eventId = :eventId")
    suspend fun eventValidity(eventId: String): EventValidityEntity?

    @Query("DELETE FROM event_validity WHERE eventId = :eventId")
    suspend fun deleteEventValidity(eventId: String): Int

    @Query("SELECT * FROM event_validity")
    suspend fun allEventValidity(): List<EventValidityEntity>

    /** 按决定统计条数（一键识别的状态行与维护记录用）。 */
    @Query("SELECT COUNT(*) FROM event_validity WHERE decision = :decision")
    suspend fun countEventValidity(decision: String): Int

    /** 全库无效交易行（Flow：标/取消后列表与统计自动刷新）。 */
    @Query("SELECT * FROM event_validity")
    fun eventValidityFlow(): Flow<List<EventValidityEntity>>

    /** 与这些事件 ID 相关的无效交易行，用于删除导入/事件时一并清理。 */
    @Query("DELETE FROM event_validity WHERE eventId IN (:eventIds)")
    suspend fun deleteEventValidityByEventIds(eventIds: List<String>): Int

    /**
     * 候选扫描：状态未成交的支出记录 + 是否已有退款关联。
     *
     * 只给出「可能无效」的原始事实（状态、金额、订单号、已退款额），判定全部由
     * [com.relos.personalfinance.data.InvalidTransactionRules] 与调用方完成，
     * 避免把规则写进 SQL 变成第二套口径。
     */
    @Query(
        """
        SELECT e.eventId AS eventId, e.providerId AS providerId, e.direction AS direction,
               e.amountDecimal AS amountDecimal, e.currency AS currency, e.status AS status,
               e.eventType AS eventType, e.quality AS quality, e.occurredAtText AS occurredAtText,
               e.nativeId AS nativeId, COALESCE(e.documentId, r.documentId) AS documentId,
               e.merchant AS merchant, e.product AS product, e.note AS note,
               e.paymentMethod AS paymentMethod, t.decision AS selfTransferDecision,
               e.transactionType AS transactionType, e.sourceCategory AS sourceCategory,
               (
                   SELECT COALESCE(SUM(CAST(ROUND(CAST(rs.amountDecimal AS REAL) * 100) AS INTEGER)), 0)
                   FROM event_links rl
                   JOIN normalized_events rs ON rs.eventId = rl.secondaryEventId
                   WHERE rl.kind = 'REFUND' AND rl.primaryEventId = e.eventId
               ) AS linkedRefundMinor
        FROM normalized_events e
        LEFT JOIN raw_records r ON r.rawId = e.rawId
        LEFT JOIN event_transfers t ON t.eventId = e.eventId
        WHERE e.direction = 'OUT'
        ORDER BY e.occurredAtText DESC, e.eventId ASC
        LIMIT :scanLimit
        """,
    )
    suspend fun invalidCandidateRows(scanLimit: Int): List<InvalidCandidateRow>

    /** 按 ID 删除一条导入记录审计行（[deleteAttempt] 的别名，历史命名兼容）。 */
    @Query("DELETE FROM import_attempts WHERE attemptId = :attemptId")
    suspend fun deleteAttemptRecord(attemptId: String): Int

    /** 按 ID 删除一条导入审计记录（用于删除未成功/无文档的导入记录）。 */
    @Query("DELETE FROM import_attempts WHERE attemptId = :attemptId")
    suspend fun deleteAttempt(attemptId: String): Int

    /** 与该 sha256 关联的剩余源文档数（用于判断原始文件是否仍被其他账单引用，决定是否删除文件）。 */
    @Query("SELECT COUNT(*) FROM source_documents WHERE sha256 = :sha256")
    suspend fun documentCountBySha(sha256: String): Int

    // ------------------------------------- v0.14 重复来源裁决（规格 §4.3）

    /** 所有「同一物理资金事实的重复来源」裁决；保留原记录，只影响资金贡献。 */
    @Query("SELECT * FROM duplicate_source_decisions ORDER BY createdAtEpochMs ASC, decisionId ASC")
    suspend fun allDuplicateSourceDecisions(): List<DuplicateSourceDecisionEntity>

    @Query(
        """
        SELECT * FROM duplicate_source_decisions
        WHERE canonicalEventId = :eventId OR duplicateEventId = :eventId
        ORDER BY createdAtEpochMs ASC, decisionId ASC
        """,
    )
    suspend fun duplicateSourceDecisionsOf(eventId: String): List<DuplicateSourceDecisionEntity>

    @Query("SELECT * FROM duplicate_source_decisions WHERE decisionId = :decisionId")
    suspend fun duplicateSourceDecision(decisionId: String): DuplicateSourceDecisionEntity?

    /** 幂等写入：同一条重复记录只有一条裁决（唯一索引兜底）。 */
    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insertDuplicateSourceDecision(decision: DuplicateSourceDecisionEntity): Long

    @Query("DELETE FROM duplicate_source_decisions WHERE decisionId = :decisionId")
    suspend fun deleteDuplicateSourceDecision(decisionId: String): Int

    // ------------------------------------- v0.14 历史重算（规格 §5）

    /** keyset 分页扫描：按 (eventId) 稳定升序，**不受任何 UI LIMIT 截断**。 */
    @Query(
        """
        SELECT eventId FROM normalized_events
        WHERE eventId > :afterEventId
        ORDER BY eventId ASC
        LIMIT :pageSize
        """,
    )
    suspend fun eventIdsPage(afterEventId: String, pageSize: Int): List<String>

    @Query("SELECT eventId FROM normalized_events ORDER BY eventId ASC")
    suspend fun allEventIds(): List<String>

    @Query("SELECT COUNT(*) FROM normalized_events WHERE eventId > :afterEventId")
    suspend fun countEventsAfter(afterEventId: String): Int

    /** 历史重算的运行记录（永久报告 / 可回滚凭证）。 */
    @Query("SELECT * FROM historical_reanalysis_runs ORDER BY createdAtEpochMs DESC")
    suspend fun allReanalysisRuns(): List<HistoricalReanalysisRunEntity>

    @Query("SELECT * FROM historical_reanalysis_runs WHERE operationId = :operationId")
    suspend fun reanalysisRun(operationId: String): HistoricalReanalysisRunEntity?

    /** 幂等：同一个 operationId 只能有一条（唯一索引）。 */
    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insertReanalysisRun(run: HistoricalReanalysisRunEntity): Long

    @Query(
        """
        UPDATE historical_reanalysis_runs
        SET status = :status, undoJson = :undoJson, updatedAtEpochMs = :updatedAtEpochMs
        WHERE operationId = :operationId
        """,
    )
    suspend fun updateReanalysisRun(operationId: String, status: String, undoJson: String, updatedAtEpochMs: Long): Int

    /** 按 ID 批量取汇总行（历史重算分页读，用正式汇总 SELECT，口径与界面一致）。 */
    @Query(
        LEDGER_SUMMARY_SELECT + """
        FROM normalized_events e
""" + LEDGER_EVENT_JOINS + """
        WHERE e.eventId IN (:eventIds)
        """,
    )
    suspend fun summaryRowsByIds(eventIds: List<String>): List<TransactionSummaryRow>

    /** 按 ID 批量取本人互转决定（历史重算判断「是否人工决定」用）。 */
    @Query("SELECT * FROM event_transfers WHERE eventId IN (:eventIds)")
    suspend fun eventTransfersOf(eventIds: List<String>): List<EventTransferEntity>

    /**
     * 决定类数据的**变更指纹**（规格 §5.4-8：预览之后分类/本人互转/有效性/重复来源
     * 任何一处被改动，旧计划都必须作废）。
     *
     * 只聚合「条数 + 最后修改时间」这类廉价可比的标量，不读全表内容：
     * 计划过期检查每次应用前都要跑一次，不能因为它把整库读进内存。
     */
    @Query("SELECT COALESCE(MAX(updatedAtEpochMs), 0) FROM event_categories")
    suspend fun eventCategoryLatestUpdate(): Long

    @Query("SELECT COALESCE(MAX(updatedAtEpochMs), 0) FROM event_transfers")
    suspend fun eventTransferLatestUpdate(): Long

    @Query("SELECT COUNT(*) FROM duplicate_source_decisions")
    suspend fun duplicateSourceDecisionCount(): Int

    /** 按 ID 批量取所属源文档（历史重算预览统计「涉及多少份文件」用；汇总行不含该字段）。 */
    @Query("SELECT eventId, documentId FROM normalized_events WHERE eventId IN (:eventIds)")
    suspend fun eventDocumentIdsOf(eventIds: List<String>): List<EventDocumentId>

    /**
     * 规格 §4.2 只读源记录溯源：事件 + 原始行 + 源文档（单条参数化 `@Query`，绝不拼接输入）。
     *
     * 文档归属取 `COALESCE(e.documentId, r.documentId)`：旧事件可能只写了 `rawId`，
     * 新事件两者都写；行号同理。`originalRange` 只来自源文档，是「原始页面/行」仅有的证据。
     */
    @Query(
        """
        SELECT e.eventId AS eventId, e.providerId AS providerId, e.accountId AS accountId,
               e.eventType AS eventType, e.direction AS direction, e.amountDecimal AS amountDecimal,
               e.currency AS currency, e.occurredAtText AS occurredAtText, e.status AS status,
               e.quality AS quality, e.nativeId AS nativeId, e.eventFingerprint AS eventFingerprint,
               e.rawId AS rawId,
               COALESCE(e.sourceRowNumber, r.rowIndex) AS sourceRowNumber,
               COALESCE(e.documentId, r.documentId) AS documentId,
               d.fileName AS fileName, d.sha256 AS fileSha256, r.parserVersion AS parserVersion,
               r.rawPayload AS rawPayload, d.originalRange AS originalRange,
               e.merchant AS merchant, e.product AS product, e.note AS note,
               e.paymentMethod AS paymentMethod, e.transactionType AS transactionType,
               e.sourceCategory AS sourceCategory, e.suggestedCategory AS suggestedCategory,
               e.categoryOrigin AS categoryOrigin,
               t.decision AS selfTransferDecision
        FROM normalized_events e
        LEFT JOIN raw_records r ON r.rawId = e.rawId
        LEFT JOIN source_documents d ON d.documentId = COALESCE(e.documentId, r.documentId)
        LEFT JOIN event_transfers t ON t.eventId = e.eventId
        WHERE e.eventId IN (:eventIds)
        ORDER BY e.occurredAtText DESC, e.eventId ASC
        """,
    )
    suspend fun eventsWithRawContext(eventIds: List<String>): List<SourceRawContextRow>

    /**
     * 规格 §4.2：按月份取事件 ID（与 [transactionsFlow] 的月份归一化**完全同一表达式**）。
     *
     * 只读：导出诊断时用它把范围限制在当前筛选月份，避免为了看几条记录扫全库。
     */
    @Query(
        """
        SELECT eventId FROM normalized_events e
        WHERE (:month IS NULL OR :month = '' OR
               CASE
                   WHEN e.occurredAtText GLOB '[0-9][0-9][0-9][0-9][0-9][0-9][0-9][0-9]*'
                        AND substr(e.occurredAtText, 5, 1) <> '-'
                   THEN substr(e.occurredAtText, 1, 4) || '-' || substr(e.occurredAtText, 5, 2)
                   ELSE substr(replace(replace(replace(e.occurredAtText, '/', '-'), '年', '-'), '月', '-'), 1, 7)
               END = :month)
        ORDER BY e.occurredAtText DESC, e.eventId ASC
        LIMIT :limit
        """,
    )
    suspend fun transactionsForProvenance(month: String?, limit: Int): List<String>

    /**
     * 规格 §4.2：这些事件作为**任一端**参与的全部关联（含对端展示字段），只读。
     *
     * 用 UNION ALL 把每条关联展开成「本端一行、对端一行」：两端都在 :eventIds 时得到两行，
     * 只有一端在时得到一行（本端那一行）。仓库层按 eventId 分组即可拿到双向关联，
     * 不会把「对端」误当成本事件，也不需要第二套查询。
     */
    @Query(
        """
        SELECT l.linkId AS linkId, l.kind AS kind, l.origin AS origin,
               l.primaryEventId AS primaryEventId, l.secondaryEventId AS secondaryEventId,
               s.eventId AS eventId, p.providerId AS peerProviderId,
               p.amountDecimal AS peerAmountDecimal, p.occurredAtText AS peerOccurredAtText,
               p.status AS peerStatus
        FROM event_links l
        JOIN normalized_events s ON s.eventId = l.primaryEventId
        JOIN normalized_events p ON p.eventId = l.secondaryEventId
        WHERE l.primaryEventId IN (:eventIds)
        UNION ALL
        SELECT l.linkId AS linkId, l.kind AS kind, l.origin AS origin,
               l.primaryEventId AS primaryEventId, l.secondaryEventId AS secondaryEventId,
               s.eventId AS eventId, p.providerId AS peerProviderId,
               p.amountDecimal AS peerAmountDecimal, p.occurredAtText AS peerOccurredAtText,
               p.status AS peerStatus
        FROM event_links l
        JOIN normalized_events s ON s.eventId = l.secondaryEventId
        JOIN normalized_events p ON p.eventId = l.primaryEventId
        WHERE l.secondaryEventId IN (:eventIds)
        ORDER BY linkId ASC
        """,
    )
    suspend fun sourceProvenanceLinks(eventIds: List<String>): List<SourceProvenanceLinkRow>

    @Query("SELECT * FROM event_validity WHERE eventId IN (:eventIds)")
    suspend fun eventsValidityOf(eventIds: List<String>): List<EventValidityEntity>

    @Query("SELECT * FROM event_categories WHERE eventId IN (:eventIds)")
    suspend fun eventsCategoriesOf(eventIds: List<String>): List<EventCategoryEntity>

    @Query("SELECT * FROM event_amount_splits WHERE eventId IN (:eventIds) ORDER BY eventId ASC, position ASC")
    suspend fun eventsSplitsOf(eventIds: List<String>): List<EventAmountSplitEntity>

    /** 卡尾号来源：账户表（`maskedRef`）；没有账户行时调用方写 UNKNOWN，不猜。 */
    @Query("SELECT * FROM accounts WHERE accountId IN (:accountIds)")
    suspend fun accountsOf(accountIds: List<String>): List<AccountEntity>

    @Query(
        """
        SELECT * FROM duplicate_source_decisions
        WHERE canonicalEventId IN (:eventIds) OR duplicateEventId IN (:eventIds)
        """,
    )
    suspend fun duplicateDecisionsOfEvents(eventIds: List<String>): List<DuplicateSourceDecisionEntity>

    // ------------------------------------- v0.15 列表可见性（隐藏此交易）

    @Query("SELECT * FROM event_display_flags WHERE eventId = :eventId")
    suspend fun eventDisplayFlag(eventId: String): EventDisplayFlagEntity?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertEventDisplayFlag(flag: EventDisplayFlagEntity)

    @Query("DELETE FROM event_display_flags WHERE eventId = :eventId")
    suspend fun deleteEventDisplayFlag(eventId: String)

    @Query("DELETE FROM event_display_flags WHERE nativeKey = :nativeKey AND nativeKey <> ''")
    suspend fun deleteEventDisplayFlagsByNativeKey(nativeKey: String): Int

    @Query("SELECT * FROM event_display_flags ORDER BY hiddenAtEpochMs DESC")
    suspend fun allEventDisplayFlags(): List<EventDisplayFlagEntity>

    @Query("SELECT * FROM event_display_flags ORDER BY hiddenAtEpochMs DESC")
    fun eventDisplayFlagsFlow(): Flow<List<EventDisplayFlagEntity>>

    @Query(
        "SELECT e.eventId FROM normalized_events e WHERE EXISTS (" +
            "SELECT 1 FROM event_display_flags df WHERE df.hidden = 1 AND (" +
            "df.eventId = e.eventId OR (df.nativeKey <> '' AND df.nativeKey = e.providerId || '|' || COALESCE(e.nativeId, ''))))",
    )
    suspend fun hiddenEventIds(): List<String>

    @Query(
        "SELECT COUNT(*) FROM normalized_events e WHERE EXISTS (" +
            "SELECT 1 FROM event_display_flags df WHERE df.hidden = 1 AND (" +
            "df.eventId = e.eventId OR (df.nativeKey <> '' AND df.nativeKey = e.providerId || '|' || COALESCE(e.nativeId, ''))))",
    )
    fun hiddenEventCountFlow(): Flow<Int>
}

@Database(
    entities = [
        ProviderEntity::class,
        AccountEntity::class,
        SourceDocumentEntity::class,
        RawRecordEntity::class,
        NormalizedEventEntity::class,
        ImportAttemptEntity::class,
        SyncRunEntity::class,
        CoverageIntervalEntity::class,
        ProviderAuthorizationEntity::class,
        EventCategoryEntity::class,
        EventTransferEntity::class,
        EventAmountSplitEntity::class,
        EventLinkEntity::class,
        EventValidityEntity::class,
        LedgerAccountEntity::class,
        LedgerCoverageEntity::class,
        LedgerEventEntity::class,
        LedgerRecordAllocationEntity::class,
        LedgerRefundAllocationEntity::class,
        LedgerTransferLegEntity::class,
        LedgerDecisionEntity::class,
        LedgerOperationEntity::class,
        DuplicateSourceDecisionEntity::class,
        HistoricalReanalysisRunEntity::class,
        EventDisplayFlagEntity::class,
        EmailAccountEntity::class,
        EmailAttachmentImportEntity::class,
    ],
    version = 17,
    exportSchema = true,
)
abstract class FinanceDatabase : RoomDatabase() {
    abstract fun dao(): FinanceDao
    abstract fun ledgerDao(): LedgerDao

    companion object {
        const val MAIN_DATABASE_NAME = "finance_hub.db"

        @Volatile private var instance: FinanceDatabase? = null

        /** 生产库：唯一的用户账本库，绝不允许破坏性迁移。 */
        fun get(context: Context): FinanceDatabase = instance ?: synchronized(this) {
            instance ?: open(context, MAIN_DATABASE_NAME).also { instance = it }
        }

        fun open(context: Context, databaseName: String): FinanceDatabase =
            Room.databaseBuilder(context.applicationContext, FinanceDatabase::class.java, databaseName)
                .addMigrations(MIGRATION_1_2, MIGRATION_2_3, MIGRATION_3_4, MIGRATION_4_5, MIGRATION_5_6, MIGRATION_6_7, MIGRATION_7_8, MIGRATION_8_9, MIGRATION_9_10, MIGRATION_10_11, MIGRATION_11_12, MIGRATION_12_13, MIGRATION_13_14, MIGRATION_14_15, MIGRATION_15_16, MIGRATION_16_17)
                .build()

        /**
         * 仅供测试：把单例换成指定的库（通常是内存库），并返回原来的实例。
         *
         * 为什么要这个口子：Robolectric 同一个 sandbox 共享 `filesDir`，多个用例会先后
         * 打开同一个文件库，`get()` 的单例又会在用例之间残留，于是「空账本」用例可能
         * 读到上一个用例写进去的数据。让需要确定初始状态的用例显式换成内存库，比在
         * 文件系统层面删文件更可靠。
         */
        @androidx.annotation.VisibleForTesting
        fun swapInstanceForTest(replacement: FinanceDatabase?): FinanceDatabase? {
            val previous = instance
            instance = replacement
            return previous
        }

        /** 恢复加密备份前关闭并清空生产库单例，防止旧连接/WAL 锁住数据库文件。 */
        fun closeForRestore() = synchronized(this) {
            instance?.close()
            instance = null
        }

        /** 仅供 JVM/Robolectric 测试使用；不涉及真实用户数据。 */
        fun inMemory(context: Context): FinanceDatabase =
            Room.inMemoryDatabaseBuilder(context.applicationContext, FinanceDatabase::class.java)
                .addMigrations(MIGRATION_1_2, MIGRATION_2_3, MIGRATION_3_4, MIGRATION_4_5, MIGRATION_5_6, MIGRATION_6_7, MIGRATION_7_8, MIGRATION_8_9, MIGRATION_9_10, MIGRATION_10_11, MIGRATION_11_12, MIGRATION_12_13, MIGRATION_13_14, MIGRATION_14_15, MIGRATION_15_16, MIGRATION_16_17)
                .allowMainThreadQueries()
                .build()
    }
}

data class EventOccurredAtProjection(
    val eventId: String,
    val occurredAtText: String,
)

/**
 * 1 -> 2：非破坏性迁移。
 *
 * - 新增 `import_attempts`（导入审计）。
 * - `source_documents` 唯一键从 `sha256` 改为 `(providerId, accountId, sha256)`。
 * - `normalized_events` 增加来源列 `documentId/sourceRowNumber/importAttemptId` 与
 *   `(providerId, accountId, nativeId)` 索引（兼容 v1 指纹去重）。
 * - `raw_records` 增加 `parseStatus/parserVersion`，旧逻辑行与新物理行分别保存。
 *
 * 既有行、既有 documentId、既有 eventFingerprint 一律不改写，旧数据与哈希保持原样。
 */
val MIGRATION_1_2 = object : Migration(1, 2) {
    override fun migrate(db: SupportSQLiteDatabase) {
        db.execSQL(
            "CREATE TABLE IF NOT EXISTS `import_attempts` (" +
                "`attemptId` TEXT NOT NULL, `providerId` TEXT NOT NULL, `accountId` TEXT NOT NULL, " +
                "`fileName` TEXT NOT NULL, `format` TEXT NOT NULL, `sha256` TEXT NOT NULL, " +
                "`localPath` TEXT NOT NULL, `status` TEXT NOT NULL, `createdAtEpochMs` INTEGER NOT NULL, " +
                "`updatedAtEpochMs` INTEGER NOT NULL, `encoding` TEXT, `delimiterLabel` TEXT, " +
                "`headerRowIndex` INTEGER, `rawRowCount` INTEGER NOT NULL, `parsedCount` INTEGER NOT NULL, " +
                "`invalidCount` INTEGER NOT NULL, `duplicateInFileCount` INTEGER NOT NULL, " +
                "`duplicateExistingCount` INTEGER NOT NULL, `crossFileCandidateCount` INTEGER NOT NULL, " +
                "`committedEventCount` INTEGER NOT NULL, `warningsText` TEXT, `errorMessage` TEXT, " +
                "`documentId` TEXT, PRIMARY KEY(`attemptId`))",
        )
        db.execSQL("CREATE INDEX IF NOT EXISTS `index_import_attempts_createdAtEpochMs` ON `import_attempts` (`createdAtEpochMs`)")
        db.execSQL(
            "CREATE INDEX IF NOT EXISTS `index_import_attempts_providerId_accountId` " +
                "ON `import_attempts` (`providerId`, `accountId`)",
        )

        db.execSQL("DROP INDEX IF EXISTS `index_source_documents_sha256`")
        db.execSQL(
            "CREATE UNIQUE INDEX IF NOT EXISTS `index_source_documents_providerId_accountId_sha256` " +
                "ON `source_documents` (`providerId`, `accountId`, `sha256`)",
        )

        db.execSQL("ALTER TABLE `normalized_events` ADD COLUMN `documentId` TEXT")
        db.execSQL("ALTER TABLE `normalized_events` ADD COLUMN `sourceRowNumber` INTEGER")
        db.execSQL("ALTER TABLE `normalized_events` ADD COLUMN `importAttemptId` TEXT")
        db.execSQL(
            "CREATE INDEX IF NOT EXISTS `index_normalized_events_providerId_accountId_nativeId` " +
                "ON `normalized_events` (`providerId`, `accountId`, `nativeId`)",
        )

        db.execSQL("ALTER TABLE `raw_records` ADD COLUMN `parseStatus` TEXT NOT NULL DEFAULT 'PARSED'")
        db.execSQL("ALTER TABLE `raw_records` ADD COLUMN `parserVersion` INTEGER NOT NULL DEFAULT 1")
        db.execSQL("DROP INDEX IF EXISTS `index_raw_records_documentId_rowIndex`")
        db.execSQL(
            "CREATE UNIQUE INDEX IF NOT EXISTS `index_raw_records_documentId_rowIndex_parserVersion` " +
                "ON `raw_records` (`documentId`, `rowIndex`, `parserVersion`)",
        )

        // 用既有 raw_records（rawId 关联）把来源补回到 v1 事件上，旧事件 ID / 指纹保持不变。
        db.execSQL(
            "UPDATE `normalized_events` SET `documentId` = (" +
                "SELECT r.`documentId` FROM `raw_records` r WHERE r.`rawId` = `normalized_events`.`rawId`) " +
                "WHERE `documentId` IS NULL AND EXISTS (" +
                "SELECT 1 FROM `raw_records` r WHERE r.`rawId` = `normalized_events`.`rawId`)",
        )
        db.execSQL(
            "UPDATE `normalized_events` SET `sourceRowNumber` = (" +
                "SELECT r.`rowIndex` FROM `raw_records` r WHERE r.`rawId` = `normalized_events`.`rawId`) " +
                "WHERE `sourceRowNumber` IS NULL AND EXISTS (" +
                "SELECT 1 FROM `raw_records` r WHERE r.`rawId` = `normalized_events`.`rawId`)",
        )
    }
}

/**
 * 2 -> 3：非破坏性迁移。
 *
 * - `normalized_events` 增加展示元数据列（商户/商品/备注/支付方式/交易类型/账单分类）、
 *   建议分类 + 来源、`metadataVersion`；默认值与实体 `@ColumnInfo(defaultValue=...)` 完全一致。
 * - 新增 `event_categories`（用户手动分类覆盖，与事件表分离）。
 *
 * 既有行只得到默认值：事件 ID、金额、时间、指纹、原始行/文档关联、导入历史一律不改写，
 * 也**不**在这里回填商户等展示信息（那由 [TransactionRepository.enrichStoredTransactions]
 * 在迁移之外按原始文件补齐，可失败、可重复、可取消）。
 * 不提供任何破坏性回退路径。
 */
val MIGRATION_2_3 = object : Migration(2, 3) {
    override fun migrate(db: SupportSQLiteDatabase) {
        db.execSQL("ALTER TABLE `normalized_events` ADD COLUMN `merchant` TEXT NOT NULL DEFAULT ''")
        db.execSQL("ALTER TABLE `normalized_events` ADD COLUMN `product` TEXT NOT NULL DEFAULT ''")
        db.execSQL("ALTER TABLE `normalized_events` ADD COLUMN `note` TEXT NOT NULL DEFAULT ''")
        db.execSQL("ALTER TABLE `normalized_events` ADD COLUMN `paymentMethod` TEXT NOT NULL DEFAULT ''")
        db.execSQL("ALTER TABLE `normalized_events` ADD COLUMN `transactionType` TEXT NOT NULL DEFAULT ''")
        db.execSQL("ALTER TABLE `normalized_events` ADD COLUMN `sourceCategory` TEXT NOT NULL DEFAULT ''")
        db.execSQL(
            "ALTER TABLE `normalized_events` ADD COLUMN `suggestedCategory` TEXT NOT NULL DEFAULT 'UNCATEGORIZED'",
        )
        db.execSQL("ALTER TABLE `normalized_events` ADD COLUMN `categoryOrigin` TEXT NOT NULL DEFAULT 'NONE'")
        db.execSQL("ALTER TABLE `normalized_events` ADD COLUMN `metadataVersion` INTEGER NOT NULL DEFAULT 0")
        db.execSQL(
            "CREATE TABLE IF NOT EXISTS `event_categories` (" +
                "`eventId` TEXT NOT NULL, `categoryId` TEXT NOT NULL, `updatedAtEpochMs` INTEGER NOT NULL, " +
                "PRIMARY KEY(`eventId`))",
        )
    }
}

/**
 * 3 -> 4：纯加法迁移，只新建一张 `event_transfers` 表。
 *
 * - 不改写任何既有表结构、行内容、ID、金额、时间、指纹、证据关联或手动分类；
 * - 不预置任何决定（新表为空 = 所有记录「未决定」），因此升级后统计口径不变，
 *   不会有记录被自动当成本人互转而排除；
 * - 只有用户在界面上手动标记后才会出现行。
 */
val MIGRATION_3_4 = object : Migration(3, 4) {
    override fun migrate(db: SupportSQLiteDatabase) {
        db.execSQL(
            "CREATE TABLE IF NOT EXISTS `event_transfers` (" +
                "`eventId` TEXT NOT NULL, `decision` TEXT NOT NULL, " +
                "`updatedAtEpochMs` INTEGER NOT NULL, PRIMARY KEY(`eventId`))",
        )
    }
}

/**
 * 4 -> 5：纯加法迁移，只新建一张 `event_links` 表（+ 两个索引）。
 *
 * - 不改写任何既有表结构、行内容、ID、金额、方向、状态、质量、指纹、证据关联或手动分类；
 * - 不预置任何关联（新表为空 = 全部「未关联」），因此升级后列表与统计口径与 v0.4 完全一致；
 * - 索引名与 `EventLinkEntity` 的 `@Index` 声明逐字一致：
 *   `(kind, secondaryEventId)` 唯一（一笔退款只属于一笔消费 / 一笔银行流水只配一次）、
 *   `primaryEventId` 普通索引（详情与去影子查询）；
 * - 不提供任何破坏性回退路径。
 */
val MIGRATION_4_5 = object : Migration(4, 5) {
    override fun migrate(db: SupportSQLiteDatabase) {
        db.execSQL(
            "CREATE TABLE IF NOT EXISTS `event_links` (" +
                "`linkId` TEXT NOT NULL, `kind` TEXT NOT NULL, `primaryEventId` TEXT NOT NULL, " +
                "`secondaryEventId` TEXT NOT NULL, `createdAtEpochMs` INTEGER NOT NULL, " +
                "`isFullRefund` INTEGER NOT NULL DEFAULT 0, " +
                "PRIMARY KEY(`linkId`))",
        )
        db.execSQL(
            "CREATE UNIQUE INDEX IF NOT EXISTS `index_event_links_kind_secondaryEventId` " +
                "ON `event_links` (`kind`, `secondaryEventId`)",
        )
        db.execSQL(
            "CREATE INDEX IF NOT EXISTS `index_event_links_primaryEventId` " +
                "ON `event_links` (`primaryEventId`)",
        )
    }
}

/**
 * 5 -> 6：纯加法迁移，只新建一张 `event_amount_splits` 表（+ 两个索引）。
 *
 * - 不改写任何既有表结构、行内容、ID、金额、方向、状态、质量、指纹、证据关联或手动分类；
 * - 新表为空 = 全部交易保持单分类行为，因此升级后列表与统计口径与 v0.5 完全一致，**不做任何回填**；
 * - 索引名与 [EventAmountSplitEntity] 的 `@Index` 声明逐字一致：
 *   `(eventId)` 普通索引（查询某笔交易的拆分项）、`(eventId, position)` 唯一（拆分顺序稳定）；
 * - 拆分项合计精确等于原始金额时才有资格参与统计；本迁移不引入任何破坏性回退路径。
 */
val MIGRATION_5_6 = object : Migration(5, 6) {
    override fun migrate(db: SupportSQLiteDatabase) {
        // 兼容原始 v5 库：早期（未提交前的）MIGRATION_4_5 创建的 event_links 没有 isFullRefund 列，
        // 而 EventLinkEntity 声明了它。v4→v5→v6 全链已由修复后的 MIGRATION_4_5 建出该列；
        // 但“原始 v5 → v6”只跑本迁移，必须在未含该列时补加，否则 Room 打开时 schema 校验崩溃。
        val eventLinksHasFullRefund = db.query(
            "PRAGMA table_info(`event_links`)",
        ).use { cursor ->
            var found = false
            while (cursor.moveToNext()) {
                if (cursor.isNull(1)) continue
                if (cursor.getString(1) == "isFullRefund") { found = true; break }
            }
            found
        }
        if (!eventLinksHasFullRefund) {
            db.execSQL(
                "ALTER TABLE `event_links` ADD COLUMN `isFullRefund` INTEGER NOT NULL DEFAULT 0",
            )
        }
        db.execSQL(
            "CREATE TABLE IF NOT EXISTS `event_amount_splits` (" +
                "`splitId` TEXT NOT NULL, `eventId` TEXT NOT NULL, `categoryId` TEXT NOT NULL, " +
                "`amountDecimal` TEXT NOT NULL, `note` TEXT NOT NULL, `position` INTEGER NOT NULL, " +
                "`updatedAtEpochMs` INTEGER NOT NULL, PRIMARY KEY(`splitId`))",
        )
        db.execSQL(
            "CREATE INDEX IF NOT EXISTS `index_event_amount_splits_eventId` " +
                "ON `event_amount_splits` (`eventId`)",
        )
        db.execSQL(
            "CREATE UNIQUE INDEX IF NOT EXISTS `index_event_amount_splits_eventId_position` " +
                "ON `event_amount_splits` (`eventId`, `position`)",
        )
    }
}

/**
 * 6 -> 7：纯加法迁移，只新建一张 `event_validity` 表（v0.13.4 无效交易）。
 *
 * - 不改写任何既有表、行、ID、金额、方向、状态、质量、指纹、关联或拆分；
 * - 新表为空 = 没有任何记录被判为无效，升级后列表与统计口径与 v0.13.3 完全一致，
 *   **不做任何回填**：哪些「交易关闭」该算无效由用户在整理页显式点「一键识别」决定；
 * - 判定结果全部落在这一张表里，删除某一行即可回到「照常计入」，原始记录一条都不动。
 */
val MIGRATION_6_7 = object : Migration(6, 7) {
    override fun migrate(db: SupportSQLiteDatabase) {
        db.execSQL(
            "CREATE TABLE IF NOT EXISTS `event_validity` (" +
                "`eventId` TEXT NOT NULL, `decision` TEXT NOT NULL, " +
                "`reason` TEXT NOT NULL DEFAULT '', `updatedAtEpochMs` INTEGER NOT NULL, " +
                "PRIMARY KEY(`eventId`))",
        )
    }
}

/**
 * 7 -> 8：为关联补充可追溯写入来源。
 *
 * 旧关联无法从历史数据可靠区分自动/手动，因此统一标成 UNKNOWN 并在重建时保护；
 * 只有新代码明确写入 AUTO 的关联才允许被自动重建替换。原有关联、事件和用户决定均保留。
 */
val MIGRATION_7_8 = object : Migration(7, 8) {
    override fun migrate(db: SupportSQLiteDatabase) {
        db.execSQL("ALTER TABLE `event_links` ADD COLUMN `origin` TEXT NOT NULL DEFAULT 'UNKNOWN'")
    }
}

/**
 * 8 -> 9：建立可逐步回填的账务 v2 表。
 *
 * 迁移只增加空表、索引和约束，不改写 normalized_events、event_links 或用户决定；
 * v2 回填由 LedgerMutationRepository/诊断作业显式执行并保留 operation 审计。
 */
val MIGRATION_8_9 = object : Migration(8, 9) {
    override fun migrate(db: SupportSQLiteDatabase) {
        db.execSQL("CREATE TABLE IF NOT EXISTS `ledger_accounts_v2` (`id` TEXT NOT NULL, `providerId` TEXT NOT NULL, `accountType` TEXT NOT NULL, `cardLast4` TEXT, `displayName` TEXT NOT NULL, `ownership` TEXT NOT NULL, `verifiedByUser` INTEGER NOT NULL, `stableKey` TEXT NOT NULL, `createdAtMs` INTEGER NOT NULL, `updatedAtMs` INTEGER NOT NULL, PRIMARY KEY(`id`))")
        db.execSQL("CREATE INDEX IF NOT EXISTS `index_ledger_accounts_v2_providerId_accountType_cardLast4` ON `ledger_accounts_v2` (`providerId`, `accountType`, `cardLast4`)")
        db.execSQL("CREATE UNIQUE INDEX IF NOT EXISTS `index_ledger_accounts_v2_stableKey` ON `ledger_accounts_v2` (`stableKey`)")
        db.execSQL("CREATE TABLE IF NOT EXISTS `ledger_coverage_v2` (`id` TEXT NOT NULL, `accountId` TEXT NOT NULL, `dataKind` TEXT NOT NULL, `dateStart` TEXT NOT NULL, `dateEnd` TEXT NOT NULL, `certainty` TEXT NOT NULL, `sourceDocumentId` TEXT, `gapNote` TEXT, PRIMARY KEY(`id`))")
        db.execSQL("CREATE INDEX IF NOT EXISTS `index_ledger_coverage_v2_accountId_dataKind_dateStart_dateEnd` ON `ledger_coverage_v2` (`accountId`, `dataKind`, `dateStart`, `dateEnd`)")
        db.execSQL("CREATE TABLE IF NOT EXISTS `ledger_events_v2` (`id` TEXT NOT NULL, `kind` TEXT NOT NULL, `currency` TEXT NOT NULL, `amountMinor` INTEGER NOT NULL, `occurredDate` TEXT, `postingTruth` TEXT NOT NULL, `orderStatus` TEXT NOT NULL, `reviewState` TEXT NOT NULL, `createdAtMs` INTEGER NOT NULL, `updatedAtMs` INTEGER NOT NULL, PRIMARY KEY(`id`))")
        db.execSQL("CREATE INDEX IF NOT EXISTS `index_ledger_events_v2_kind_occurredDate` ON `ledger_events_v2` (`kind`, `occurredDate`)")
        db.execSQL("CREATE TABLE IF NOT EXISTS `ledger_record_allocations_v2` (`id` TEXT NOT NULL, `rawEventId` TEXT NOT NULL, `economicEventId` TEXT NOT NULL, `accountId` TEXT, `role` TEXT NOT NULL, `allocatedMinor` INTEGER NOT NULL, `origin` TEXT NOT NULL, `evidenceJson` TEXT NOT NULL, `ruleVersion` TEXT NOT NULL, `createdAtMs` INTEGER NOT NULL, PRIMARY KEY(`id`))")
        db.execSQL("CREATE INDEX IF NOT EXISTS `index_ledger_record_allocations_v2_rawEventId` ON `ledger_record_allocations_v2` (`rawEventId`)")
        db.execSQL("CREATE INDEX IF NOT EXISTS `index_ledger_record_allocations_v2_economicEventId` ON `ledger_record_allocations_v2` (`economicEventId`)")
        db.execSQL("CREATE UNIQUE INDEX IF NOT EXISTS `index_ledger_record_allocations_v2_rawEventId_economicEventId_role` ON `ledger_record_allocations_v2` (`rawEventId`, `economicEventId`, `role`)")
        db.execSQL("CREATE TABLE IF NOT EXISTS `ledger_refund_allocations_v2` (`id` TEXT NOT NULL, `refundEventId` TEXT NOT NULL, `purchaseEventId` TEXT NOT NULL, `currency` TEXT NOT NULL, `allocatedMinor` INTEGER NOT NULL, `origin` TEXT NOT NULL, `updatedAtMs` INTEGER NOT NULL, PRIMARY KEY(`id`))")
        db.execSQL("CREATE INDEX IF NOT EXISTS `index_ledger_refund_allocations_v2_purchaseEventId` ON `ledger_refund_allocations_v2` (`purchaseEventId`)")
        db.execSQL("CREATE UNIQUE INDEX IF NOT EXISTS `index_ledger_refund_allocations_v2_refundEventId_purchaseEventId` ON `ledger_refund_allocations_v2` (`refundEventId`, `purchaseEventId`)")
        db.execSQL("CREATE TABLE IF NOT EXISTS `ledger_transfer_legs_v2` (`id` TEXT NOT NULL, `economicEventId` TEXT NOT NULL, `accountId` TEXT NOT NULL, `role` TEXT NOT NULL, `direction` TEXT NOT NULL, `amountMinor` INTEGER NOT NULL, `currency` TEXT NOT NULL, `rawEventId` TEXT, `coverageState` TEXT NOT NULL, `origin` TEXT NOT NULL, PRIMARY KEY(`id`))")
        db.execSQL("CREATE INDEX IF NOT EXISTS `index_ledger_transfer_legs_v2_economicEventId` ON `ledger_transfer_legs_v2` (`economicEventId`)")
        db.execSQL("CREATE INDEX IF NOT EXISTS `index_ledger_transfer_legs_v2_accountId` ON `ledger_transfer_legs_v2` (`accountId`)")
        db.execSQL("CREATE TABLE IF NOT EXISTS `ledger_decisions_v2` (`id` TEXT NOT NULL, `subjectType` TEXT NOT NULL, `subjectId` TEXT NOT NULL, `decisionKey` TEXT NOT NULL, `decisionValue` TEXT NOT NULL, `origin` TEXT NOT NULL, `reasonJson` TEXT NOT NULL, `active` INTEGER NOT NULL, `supersedesId` TEXT, `createdAtMs` INTEGER NOT NULL, PRIMARY KEY(`id`))")
        db.execSQL("CREATE INDEX IF NOT EXISTS `index_ledger_decisions_v2_subjectType_subjectId_decisionKey_active` ON `ledger_decisions_v2` (`subjectType`, `subjectId`, `decisionKey`, `active`)")
        db.execSQL("CREATE TABLE IF NOT EXISTS `ledger_operations_v2` (`operationId` TEXT NOT NULL, `operationKind` TEXT NOT NULL, `createdAtMs` INTEGER NOT NULL, `origin` TEXT NOT NULL, `beforeJson` TEXT NOT NULL, `afterJson` TEXT NOT NULL, `ruleVersion` TEXT NOT NULL, `status` TEXT NOT NULL, PRIMARY KEY(`operationId`))")
        db.execSQL("CREATE INDEX IF NOT EXISTS `index_ledger_operations_v2_createdAtMs` ON `ledger_operations_v2` (`createdAtMs`)")
    }
}

/**
 * 9 -> 10：给既有决定补上**来源**，并新建「重复来源」与「历史重算」两张表。
 *
 * - `event_categories.origin` / `event_transfers.origin` / `event_validity.origin`
 *   一律回填 `LEGACY_UNKNOWN`：升级前的行无法证明是用户亲手点的还是旧规则写下的，
 *   因此历史重算只把它们列为待确认，**绝不**自动改写；
 * - `duplicate_source_decisions` 只存幂等的事实：两条不同来源的记录描述的是同一笔钱；
 * - `historical_reanalysis_runs` 存每一次重算的清单与回滚清单，`operationId` 唯一，
 *   因此 ACK 丢失后重试是幂等的，回滚按 operationId 一次完成。
 *
 * 本迁移不改写任何事件、金额、状态、指纹、关联或用户已确认的值，也不提供破坏性回退。
 */
val MIGRATION_9_10 = object : Migration(9, 10) {
    override fun migrate(db: SupportSQLiteDatabase) {
        db.execSQL(
            "ALTER TABLE `event_categories` ADD COLUMN `origin` TEXT NOT NULL DEFAULT 'LEGACY_UNKNOWN'",
        )
        db.execSQL(
            "ALTER TABLE `event_transfers` ADD COLUMN `origin` TEXT NOT NULL DEFAULT 'LEGACY_UNKNOWN'",
        )
        db.execSQL(
            "ALTER TABLE `event_validity` ADD COLUMN `origin` TEXT NOT NULL DEFAULT 'LEGACY_UNKNOWN'",
        )
        db.execSQL(
            "CREATE TABLE IF NOT EXISTS `duplicate_source_decisions` (" +
                "`decisionId` TEXT NOT NULL, `canonicalEventId` TEXT NOT NULL, " +
                "`duplicateEventId` TEXT NOT NULL, `reason` TEXT NOT NULL DEFAULT '', " +
                "`origin` TEXT NOT NULL, `createdAtEpochMs` INTEGER NOT NULL, " +
                "PRIMARY KEY(`decisionId`))",
        )
        db.execSQL(
            "CREATE UNIQUE INDEX IF NOT EXISTS `index_duplicate_source_decisions_duplicateEventId` " +
                "ON `duplicate_source_decisions` (`duplicateEventId`)",
        )
        db.execSQL(
            "CREATE INDEX IF NOT EXISTS `index_duplicate_source_decisions_canonicalEventId` " +
                "ON `duplicate_source_decisions` (`canonicalEventId`)",
        )
        db.execSQL(
            "CREATE TABLE IF NOT EXISTS `historical_reanalysis_runs` (" +
                "`runId` TEXT NOT NULL, `operationId` TEXT NOT NULL, `status` TEXT NOT NULL, " +
                "`planFingerprint` TEXT NOT NULL, `planJson` TEXT NOT NULL, `undoJson` TEXT NOT NULL, " +
                "`createdAtEpochMs` INTEGER NOT NULL, `updatedAtEpochMs` INTEGER NOT NULL, " +
                "PRIMARY KEY(`runId`))",
        )
        db.execSQL(
            "CREATE UNIQUE INDEX IF NOT EXISTS `index_historical_reanalysis_runs_operationId` " +
                "ON `historical_reanalysis_runs` (`operationId`)",
        )
    }
}

/**
 * 10 -> 11：给决定补上**规则版本**（规格 §5.3）。
 *
 * 历史重算必须能回答「这条决定是旧版规则算的，还是用户自己点的」。决定来源已由
 * 9 -> 10 的 `origin` 表达，这里补上「当时用的是哪一版规则」：升级前的行一律留空，
 * 表示「不知道」，与 `LEGACY_UNKNOWN` 一样属于默认保护 —— 只列建议、不自动改写。
 *
 * 纯加法：不改任何事件的金额、状态、指纹、关联或用户已确认的值，也没有破坏性回退。
 */
val MIGRATION_10_11 = object : Migration(10, 11) {
    override fun migrate(db: SupportSQLiteDatabase) {
        db.execSQL("ALTER TABLE `event_categories` ADD COLUMN `ruleVersion` TEXT NOT NULL DEFAULT ''")
        db.execSQL("ALTER TABLE `event_transfers` ADD COLUMN `ruleVersion` TEXT NOT NULL DEFAULT ''")
        db.execSQL("ALTER TABLE `event_validity` ADD COLUMN `ruleVersion` TEXT NOT NULL DEFAULT ''")
    }
}
/**
 * 11 -> 12（v0.15）：新增 `event_display_flags`，只存「用户把这一行隐藏了」。
 *
 * 这是一张**纯展示**表：迁移不碰任何既有表、不重算任何金额，所以升级后账本数字不变、
 * 也不会凭空隐藏任何历史记录（规格第 7 条「默认保持旧版列表行为」）。
 * 按 `eventId` 存状态，重新导入同一份账单时指纹去重会复用同一个事件行，隐藏状态因此保留。
 */
val MIGRATION_11_12 = object : Migration(11, 12) {
    override fun migrate(db: SupportSQLiteDatabase) {
        db.execSQL(
            "CREATE TABLE IF NOT EXISTS `event_display_flags` (" +
                "`eventId` TEXT NOT NULL, " +
                "`hidden` INTEGER NOT NULL, " +
                "`hiddenAtEpochMs` INTEGER NOT NULL, " +
                "`origin` TEXT NOT NULL, " +
                "PRIMARY KEY(`eventId`))",
        )
        db.execSQL(
            "CREATE INDEX IF NOT EXISTS `index_event_display_flags_hidden` " +
                "ON `event_display_flags` (`hidden`)",
        )
    }
}

/**
 * 12 -> 13（v0.15.1）：给隐藏标记补上「业务身份」`nativeKey = providerId|nativeId`。
 *
 * 起因：`eventId` 不是稳定身份 —— 删掉来源文档再重新导入同一批账单，事件行会重新生成，
 * 旧实现按 `eventId` 存隐藏，用户的隐藏决定会静默失效（规格第 8 条）。
 * 单号在重新导入后不变，所以把 `providerId|nativeId` 一并存下来，可见性判定同时认两者。
 *
 * 回填只做能证明的事：用当前事件表把已有标记的 `nativeKey` 补上；补不到的（无单号 /
 * 事件已删除）留空串，行为与升级前完全一致，不会因此多隐藏或少隐藏任何记录。
 */
val MIGRATION_12_13 = object : Migration(12, 13) {
    override fun migrate(db: SupportSQLiteDatabase) {
        db.execSQL(
            "ALTER TABLE `event_display_flags` ADD COLUMN `nativeKey` TEXT NOT NULL DEFAULT ''",
        )
        db.execSQL(
            "UPDATE `event_display_flags` SET `nativeKey` = COALESCE((" +
                "SELECT e.`providerId` || '|' || e.`nativeId` FROM `normalized_events` e " +
                "WHERE e.`eventId` = `event_display_flags`.`eventId` " +
                "AND e.`nativeId` IS NOT NULL AND e.`nativeId` <> ''), '')",
        )
        db.execSQL(
            "CREATE INDEX IF NOT EXISTS `index_event_display_flags_nativeKey` " +
                "ON `event_display_flags` (`nativeKey`)",
        )
    }
}

/**
 * 13 -> 14：邮箱账户与附件去重审计。
 *
 * 只增加元数据表；邮箱密码/应用专用密码由 Android Keystore 保存，
 * 迁移不会触碰任何既有账单、交易、关联或分类。
 */
val MIGRATION_13_14 = object : Migration(13, 14) {
    override fun migrate(db: SupportSQLiteDatabase) {
        db.execSQL(
            "CREATE TABLE IF NOT EXISTS `email_accounts` (" +
                "`accountId` TEXT NOT NULL, `email` TEXT NOT NULL, `displayName` TEXT NOT NULL, " +
                "`provider` TEXT NOT NULL, `username` TEXT NOT NULL, " +
                "`imapHost` TEXT NOT NULL, `imapPort` INTEGER NOT NULL, `imapSsl` INTEGER NOT NULL, " +
                "`smtpHost` TEXT NOT NULL, `smtpPort` INTEGER NOT NULL, `smtpSsl` INTEGER NOT NULL, " +
                "`smtpStartTls` INTEGER NOT NULL, `secretAlias` TEXT NOT NULL, " +
                "`verificationStatus` TEXT NOT NULL, `verificationCodeHash` TEXT, " +
                "`verificationRequestedAtEpochMs` INTEGER, `verifiedAtEpochMs` INTEGER, " +
                "`enabled` INTEGER NOT NULL, `lastSyncAtEpochMs` INTEGER, `lastSyncError` TEXT, " +
                "`createdAtEpochMs` INTEGER NOT NULL, `updatedAtEpochMs` INTEGER NOT NULL, " +
                "PRIMARY KEY(`accountId`))",
        )
        db.execSQL(
            "CREATE UNIQUE INDEX IF NOT EXISTS `index_email_accounts_email` " +
                "ON `email_accounts` (`email`)",
        )
        db.execSQL(
            "CREATE TABLE IF NOT EXISTS `email_attachment_imports` (" +
                "`accountId` TEXT NOT NULL, `messageKey` TEXT NOT NULL, " +
                "`attachmentSha256` TEXT NOT NULL, `attachmentName` TEXT NOT NULL, " +
                "`subject` TEXT NOT NULL, `receivedAtEpochMs` INTEGER NOT NULL, " +
                "`status` TEXT NOT NULL, `attemptId` TEXT, `errorMessage` TEXT, " +
                "`createdAtEpochMs` INTEGER NOT NULL, " +
                "PRIMARY KEY(`accountId`, `messageKey`, `attachmentSha256`))",
        )
        db.execSQL(
            "CREATE UNIQUE INDEX IF NOT EXISTS `index_email_attachment_imports_attachmentSha256` " +
                "ON `email_attachment_imports` (`attachmentSha256`)",
        )
        db.execSQL(
            "CREATE INDEX IF NOT EXISTS `index_email_attachment_imports_accountId_receivedAtEpochMs` " +
                "ON `email_attachment_imports` (`accountId`, `receivedAtEpochMs`)",
        )
    }
}

/**
 * 14 -> 15：支持邮件加密 ZIP 暂存待解锁、MIME 附件名解码与招行月度 HTML 电子账单同步。
 *
 * - 为 `email_attachment_imports` 增加 `providerId`、`localFilePath`、`passwordHint` 三列；
 * - 清空 `email_accounts.lastSyncAtEpochMs` 触发一次 90 天幂等回扫（已导入附件靠
 *   `attachmentSha256` 唯一索引自动跳过，不会重复入账），补捞旧版因 MIME 编码或按天游标漏掉的账单。
 */
val MIGRATION_14_15 = object : Migration(14, 15) {
    override fun migrate(db: SupportSQLiteDatabase) {
        db.execSQL("ALTER TABLE `email_attachment_imports` ADD COLUMN `providerId` TEXT NOT NULL DEFAULT ''")
        db.execSQL("ALTER TABLE `email_attachment_imports` ADD COLUMN `localFilePath` TEXT")
        db.execSQL("ALTER TABLE `email_attachment_imports` ADD COLUMN `passwordHint` TEXT")
        db.execSQL("UPDATE `email_accounts` SET `lastSyncAtEpochMs` = NULL")
    }
}

/**
 * 15 -> 16：支持「多笔钱包合并付款 ↔ 单笔银行扣款」的 N 对 1 跨来源同笔关联。
 *
 * - 将 `event_links` 的唯一索引从 `(kind, secondaryEventId)` 放宽为 `(kind, primaryEventId, secondaryEventId)`，
 *   并保留 `(kind, secondaryEventId)` 非唯一索引以维持影子排除与按组取消的性能；
 * - 退款的「一笔退款只能属于一笔原消费」仍由仓库事务级校验严格保障；
 * - 不修改任何既有交易、关联、分类或金额数据。
 */
val MIGRATION_15_16 = object : Migration(15, 16) {
    override fun migrate(db: SupportSQLiteDatabase) {
        db.execSQL("DROP INDEX IF EXISTS `index_event_links_kind_secondaryEventId`")
        db.execSQL(
            "CREATE UNIQUE INDEX IF NOT EXISTS `index_event_links_kind_primaryEventId_secondaryEventId` " +
                "ON `event_links` (`kind`, `primaryEventId`, `secondaryEventId`)",
        )
        db.execSQL(
            "CREATE INDEX IF NOT EXISTS `index_event_links_kind_secondaryEventId` " +
                "ON `event_links` (`kind`, `secondaryEventId`)",
        )
    }
}

/**
 * 16 -> 17：为 `normalized_events` 新增规范化日期索引列 `occurredDateIso`（`yyyy-MM-dd`）并立即回填全部历史数据。
 *
 * - 迁移事务内一次性将 `yyyy-MM-dd` / `yyyy/MM/dd` / `yyyyMMdd` / `yyyy年MM月dd日` 等历史行规范回填；
 * - 极少数单位数月/日等非常规写法在 App 升级后首次启动时由 `TransactionRepository.backfillOccurredDateIsoIfNeeded()`
 *   自动用 `EventTimeParser` 幂等补齐；
 * - 建立 `(occurredDateIso, eventId)` 与 `(providerId, occurredDateIso)` 索引，加速按月、起止日期区间及可用月份查询；
 * - 绝不改动 `occurredAtText` 原文、金额、指纹、分类或关联数据。
 */
val MIGRATION_16_17 = object : Migration(16, 17) {
    override fun migrate(db: SupportSQLiteDatabase) {
        db.execSQL("ALTER TABLE `normalized_events` ADD COLUMN `occurredDateIso` TEXT NOT NULL DEFAULT ''")
        db.execSQL(
            """
            UPDATE `normalized_events`
            SET `occurredDateIso` = CASE
                WHEN trim(`occurredAtText`) GLOB '[0-9][0-9][0-9][0-9][0-9][0-9][0-9][0-9]*'
                     AND substr(trim(`occurredAtText`), 5, 1) <> '-'
                THEN substr(trim(`occurredAtText`), 1, 4) || '-' || substr(trim(`occurredAtText`), 5, 2) || '-' || substr(trim(`occurredAtText`), 7, 2)
                WHEN substr(replace(replace(replace(trim(`occurredAtText`), '/', '-'), '年', '-'), '月', '-'), 1, 10)
                     GLOB '[0-9][0-9][0-9][0-9]-[0-9][0-9]-[0-9][0-9]'
                THEN substr(replace(replace(replace(trim(`occurredAtText`), '/', '-'), '年', '-'), '月', '-'), 1, 10)
                ELSE ''
            END
            """.trimIndent(),
        )
        db.execSQL(
            "CREATE INDEX IF NOT EXISTS `index_normalized_events_occurredDateIso_eventId` " +
                "ON `normalized_events` (`occurredDateIso`, `eventId`)",
        )
        db.execSQL(
            "CREATE INDEX IF NOT EXISTS `index_normalized_events_providerId_occurredDateIso` " +
                "ON `normalized_events` (`providerId`, `occurredDateIso`)",
        )
    }
}
