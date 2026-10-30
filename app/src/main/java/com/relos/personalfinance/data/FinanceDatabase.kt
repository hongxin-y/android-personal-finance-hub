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

@Dao
interface FinanceDao {
    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insertProvider(provider: ProviderEntity)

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
     */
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
     * - 去影子在 SQL 里完成，所以 [limit] 是「去掉影子之后」的条数，不会被影子占满。
     *
     * `refundTotalDecimal` / `netExpenseDecimal` / `refundParentEventId` 由仓库用
     * [java.math.BigDecimal] 补算（SQL 绝不做 REAL 求和），这里只给占位列。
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
        WHERE NOT EXISTS (
                  SELECT 1 FROM event_links sh
                  WHERE sh.kind = 'SAME_TRANSACTION' AND sh.secondaryEventId = e.eventId)
          AND (:providerId IS NULL OR :providerId = '' OR e.providerId = :providerId
               OR EXISTS (
                   SELECT 1 FROM event_links pl
                   JOIN normalized_events pn ON pn.eventId = pl.secondaryEventId
                   WHERE pl.kind = 'SAME_TRANSACTION' AND pl.primaryEventId = e.eventId
                     AND pn.providerId = :providerId))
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
                         COALESCE(d.fileName, '') || ' ' ||
                         COALESCE(fp.merchant, '') || ' ' || COALESCE(fp.product, '') || ' ' ||
                         COALESCE(fp.note, '') || ' ' || COALESCE(fp.paymentMethod, '') || ' ' ||
                         COALESCE(fp.providerId, '')),
                   lower(:search)) > 0)
          AND (:merchant IS NULL OR :merchant = '' OR
               instr(lower(COALESCE(e.merchant, '')), lower(:merchant)) > 0)
          AND (:direction IS NULL OR :direction = '' OR e.direction = :direction)
          AND (:dateFrom IS NULL OR :dateFrom = '' OR
               CASE
                   WHEN e.occurredAtText GLOB '[0-9][0-9][0-9][0-9][0-9][0-9][0-9][0-9]*'
                        AND substr(e.occurredAtText, 5, 1) <> '-'
                   THEN substr(e.occurredAtText, 1, 4) || '-' || substr(e.occurredAtText, 5, 2) || '-' || substr(e.occurredAtText, 7, 2)
                   ELSE substr(replace(replace(replace(e.occurredAtText, '/', '-'), '年', '-'), '月', '-'), 1, 10)
               END >= :dateFrom)
          AND (:dateTo IS NULL OR :dateTo = '' OR
               CASE
                   WHEN e.occurredAtText GLOB '[0-9][0-9][0-9][0-9][0-9][0-9][0-9][0-9]*'
                        AND substr(e.occurredAtText, 5, 1) <> '-'
                   THEN substr(e.occurredAtText, 1, 4) || '-' || substr(e.occurredAtText, 5, 2) || '-' || substr(e.occurredAtText, 7, 2)
                   ELSE substr(replace(replace(replace(e.occurredAtText, '/', '-'), '年', '-'), '月', '-'), 1, 10)
               END <= :dateTo)
           AND (
                :excludeReconciledRefunds = 0 OR NOT EXISTS (
                    SELECT 1 FROM event_links rr
                    WHERE rr.kind = 'REFUND' AND rr.isFullRefund = 1
                      AND (rr.primaryEventId = e.eventId OR e.eventId IN (
                        SELECT el2.secondaryEventId FROM event_links el2
                        WHERE el2.kind = 'REFUND' AND el2.primaryEventId = rr.primaryEventId
                      ))
                )
           )
           AND (
                :selfTransferOnly = 0 OR COALESCE(t.decision, '') = 'SELF' OR
                (COALESCE(t.decision, '') = '' AND (
                    instr(e.transactionType, '朝朝宝转入') > 0 OR instr(e.transactionType, '转入朝朝宝') > 0 OR
                    instr(e.transactionType, '朝朝宝转出') > 0 OR instr(e.transactionType, '转出朝朝宝') > 0 OR
                    instr(e.product, '朝朝宝转入') > 0 OR instr(e.product, '转入朝朝宝') > 0 OR
                    instr(e.product, '朝朝宝转出') > 0 OR instr(e.product, '转出朝朝宝') > 0 OR
                    (instr(e.product, '朝朝宝') > 0 AND (instr(e.transactionType, '转入') > 0 OR instr(e.transactionType, '转出') > 0)) OR
                    ((instr(lower(COALESCE(e.merchant, '')), '蚂蚁财富') > 0 OR instr(lower(COALESCE(e.merchant, '')), '蚂蚁基金') > 0) AND
                     (instr(e.merchant, '购买基金') > 0 OR instr(e.merchant, '基金申购') > 0 OR instr(e.product, '购买基金') > 0 OR
                      instr(e.product, '基金申购') > 0 OR instr(e.transactionType, '购买基金') > 0 OR instr(e.transactionType, '基金申购') > 0 OR
                      instr(e.transactionType, '申购基金') > 0 OR instr(e.transactionType, '基金认购') > 0 OR instr(e.transactionType, '认购基金') > 0 OR
                      instr(e.transactionType, '买入基金') > 0))
                ))
           )
           AND (
                :excludeSelfTransfers = 0 OR NOT (
                    COALESCE(t.decision, '') = 'SELF' OR
                    (COALESCE(t.decision, '') = '' AND (
                        instr(e.transactionType, '朝朝宝转入') > 0 OR instr(e.transactionType, '转入朝朝宝') > 0 OR
                        instr(e.transactionType, '朝朝宝转出') > 0 OR instr(e.transactionType, '转出朝朝宝') > 0 OR
                        instr(e.product, '朝朝宝转入') > 0 OR instr(e.product, '转入朝朝宝') > 0 OR
                        instr(e.product, '朝朝宝转出') > 0 OR instr(e.product, '转出朝朝宝') > 0 OR
                        (instr(e.product, '朝朝宝') > 0 AND (instr(e.transactionType, '转入') > 0 OR instr(e.transactionType, '转出') > 0)) OR
                        ((instr(lower(COALESCE(e.merchant, '')), '蚂蚁财富') > 0 OR instr(lower(COALESCE(e.merchant, '')), '蚂蚁基金') > 0) AND
                         (instr(e.merchant, '购买基金') > 0 OR instr(e.merchant, '基金申购') > 0 OR instr(e.product, '购买基金') > 0 OR
                          instr(e.product, '基金申购') > 0 OR instr(e.transactionType, '购买基金') > 0 OR instr(e.transactionType, '基金申购') > 0 OR
                          instr(e.transactionType, '申购基金') > 0 OR instr(e.transactionType, '基金认购') > 0 OR instr(e.transactionType, '认购基金') > 0 OR
                          instr(e.transactionType, '买入基金') > 0))
                    ))
                )
           )
           AND (:excludeSelfTransfers = 0 OR NOT (
                COALESCE(t.decision, '') = '' AND
                instr(lower(COALESCE(e.merchant, '') || ' ' || COALESCE(e.product, '') || ' ' || COALESCE(e.note, '') || ' ' || COALESCE(e.paymentMethod, '') || ' ' || COALESCE(e.transactionType, '') || ' ' || COALESCE(e.sourceCategory, '')), '基金') > 0 AND
                (instr(lower(COALESCE(e.merchant, '') || ' ' || COALESCE(e.product, '') || ' ' || COALESCE(e.note, '') || ' ' || COALESCE(e.paymentMethod, '') || ' ' || COALESCE(e.transactionType, '') || ' ' || COALESCE(e.sourceCategory, '')), '购买') > 0 OR instr(lower(COALESCE(e.merchant, '') || ' ' || COALESCE(e.product, '') || ' ' || COALESCE(e.note, '') || ' ' || COALESCE(e.paymentMethod, '') || ' ' || COALESCE(e.transactionType, '') || ' ' || COALESCE(e.sourceCategory, '')), '申购') > 0 OR instr(lower(COALESCE(e.merchant, '') || ' ' || COALESCE(e.product, '') || ' ' || COALESCE(e.note, '') || ' ' || COALESCE(e.paymentMethod, '') || ' ' || COALESCE(e.transactionType, '') || ' ' || COALESCE(e.sourceCategory, '')), '认购') > 0 OR
                 instr(lower(COALESCE(e.merchant, '') || ' ' || COALESCE(e.product, '') || ' ' || COALESCE(e.note, '') || ' ' || COALESCE(e.paymentMethod, '') || ' ' || COALESCE(e.transactionType, '') || ' ' || COALESCE(e.sourceCategory, '')), '买入') > 0 OR instr(lower(COALESCE(e.merchant, '') || ' ' || COALESCE(e.product, '') || ' ' || COALESCE(e.note, '') || ' ' || COALESCE(e.paymentMethod, '') || ' ' || COALESCE(e.transactionType, '') || ' ' || COALESCE(e.sourceCategory, '')), '定投') > 0 OR instr(lower(COALESCE(e.merchant, '') || ' ' || COALESCE(e.product, '') || ' ' || COALESCE(e.note, '') || ' ' || COALESCE(e.paymentMethod, '') || ' ' || COALESCE(e.transactionType, '') || ' ' || COALESCE(e.sourceCategory, '')), '赎回') > 0 OR
                 instr(lower(COALESCE(e.merchant, '') || ' ' || COALESCE(e.product, '') || ' ' || COALESCE(e.note, '') || ' ' || COALESCE(e.paymentMethod, '') || ' ' || COALESCE(e.transactionType, '') || ' ' || COALESCE(e.sourceCategory, '')), '卖出') > 0 OR instr(lower(COALESCE(e.merchant, '') || ' ' || COALESCE(e.product, '') || ' ' || COALESCE(e.note, '') || ' ' || COALESCE(e.paymentMethod, '') || ' ' || COALESCE(e.transactionType, '') || ' ' || COALESCE(e.sourceCategory, '')), '转换') > 0) AND
                instr(lower(COALESCE(e.merchant, '') || ' ' || COALESCE(e.product, '') || ' ' || COALESCE(e.note, '') || ' ' || COALESCE(e.paymentMethod, '') || ' ' || COALESCE(e.transactionType, '') || ' ' || COALESCE(e.sourceCategory, '')), '收益') = 0 AND instr(lower(COALESCE(e.merchant, '') || ' ' || COALESCE(e.product, '') || ' ' || COALESCE(e.note, '') || ' ' || COALESCE(e.paymentMethod, '') || ' ' || COALESCE(e.transactionType, '') || ' ' || COALESCE(e.sourceCategory, '')), '分红') = 0 AND instr(lower(COALESCE(e.merchant, '') || ' ' || COALESCE(e.product, '') || ' ' || COALESCE(e.note, '') || ' ' || COALESCE(e.paymentMethod, '') || ' ' || COALESCE(e.transactionType, '') || ' ' || COALESCE(e.sourceCategory, '')), '利息') = 0
           ))
        ORDER BY
          CASE WHEN :sort = 'AMOUNT_DESC' THEN CAST(e.amountDecimal AS REAL) END DESC,
          CASE WHEN :sort = 'AMOUNT_ASC' THEN CAST(e.amountDecimal AS REAL) END ASC,
          CASE WHEN :sort = 'TIME_ASC' THEN e.occurredAtText END ASC,
          CASE WHEN :sort = 'TIME_DESC' OR :sort = '' THEN e.occurredAtText END DESC,
          e.eventId ASC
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
        excludeReconciledRefunds: Boolean,
        sort: String,
    ): Flow<List<EventWithProvenance>>

    /** 与 [reconciledTransactionsFlow] 完全相同的筛选，返回全库匹配条数（不受 LIMIT 影响）。 */
    @Query(
        """
        SELECT COUNT(*)
        FROM normalized_events e
        LEFT JOIN raw_records r ON r.rawId = e.rawId
        LEFT JOIN source_documents d ON d.documentId = COALESCE(e.documentId, r.documentId)
        LEFT JOIN event_categories m ON m.eventId = e.eventId
        LEFT JOIN event_transfers t ON t.eventId = e.eventId
        LEFT JOIN event_links sl ON sl.kind = 'SAME_TRANSACTION' AND sl.primaryEventId = e.eventId
        LEFT JOIN normalized_events fp ON fp.eventId = sl.secondaryEventId
        WHERE NOT EXISTS (
                  SELECT 1 FROM event_links sh
                  WHERE sh.kind = 'SAME_TRANSACTION' AND sh.secondaryEventId = e.eventId)
          AND (:providerId IS NULL OR :providerId = '' OR e.providerId = :providerId
               OR EXISTS (
                   SELECT 1 FROM event_links pl
                   JOIN normalized_events pn ON pn.eventId = pl.secondaryEventId
                   WHERE pl.kind = 'SAME_TRANSACTION' AND pl.primaryEventId = e.eventId
                     AND pn.providerId = :providerId))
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
                         COALESCE(d.fileName, '') || ' ' ||
                         COALESCE(fp.merchant, '') || ' ' || COALESCE(fp.product, '') || ' ' ||
                         COALESCE(fp.note, '') || ' ' || COALESCE(fp.paymentMethod, '') || ' ' ||
                         COALESCE(fp.providerId, '')),
                   lower(:search)) > 0)
          AND (:merchant IS NULL OR :merchant = '' OR
               instr(lower(COALESCE(e.merchant, '')), lower(:merchant)) > 0)
          AND (:direction IS NULL OR :direction = '' OR e.direction = :direction)
          AND (:dateFrom IS NULL OR :dateFrom = '' OR
               CASE
                   WHEN e.occurredAtText GLOB '[0-9][0-9][0-9][0-9][0-9][0-9][0-9][0-9]*'
                        AND substr(e.occurredAtText, 5, 1) <> '-'
                   THEN substr(e.occurredAtText, 1, 4) || '-' || substr(e.occurredAtText, 5, 2) || '-' || substr(e.occurredAtText, 7, 2)
                   ELSE substr(replace(replace(replace(e.occurredAtText, '/', '-'), '年', '-'), '月', '-'), 1, 10)
               END >= :dateFrom)
          AND (:dateTo IS NULL OR :dateTo = '' OR
               CASE
                   WHEN e.occurredAtText GLOB '[0-9][0-9][0-9][0-9][0-9][0-9][0-9][0-9]*'
                        AND substr(e.occurredAtText, 5, 1) <> '-'
                   THEN substr(e.occurredAtText, 1, 4) || '-' || substr(e.occurredAtText, 5, 2) || '-' || substr(e.occurredAtText, 7, 2)
                   ELSE substr(replace(replace(replace(e.occurredAtText, '/', '-'), '年', '-'), '月', '-'), 1, 10)
               END <= :dateTo)
           AND (
                :excludeReconciledRefunds = 0 OR NOT EXISTS (
                    SELECT 1 FROM event_links rr
                    WHERE rr.kind = 'REFUND' AND rr.isFullRefund = 1
                      AND (rr.primaryEventId = e.eventId OR e.eventId IN (
                        SELECT el2.secondaryEventId FROM event_links el2
                        WHERE el2.kind = 'REFUND' AND el2.primaryEventId = rr.primaryEventId
                      ))
                )
           )
           AND (
                :selfTransferOnly = 0 OR COALESCE(t.decision, '') = 'SELF' OR
                (COALESCE(t.decision, '') = '' AND (
                    instr(e.transactionType, '朝朝宝转入') > 0 OR instr(e.transactionType, '转入朝朝宝') > 0 OR
                    instr(e.transactionType, '朝朝宝转出') > 0 OR instr(e.transactionType, '转出朝朝宝') > 0 OR
                    instr(e.product, '朝朝宝转入') > 0 OR instr(e.product, '转入朝朝宝') > 0 OR
                    instr(e.product, '朝朝宝转出') > 0 OR instr(e.product, '转出朝朝宝') > 0 OR
                    (instr(e.product, '朝朝宝') > 0 AND (instr(e.transactionType, '转入') > 0 OR instr(e.transactionType, '转出') > 0)) OR
                    ((instr(lower(COALESCE(e.merchant, '')), '蚂蚁财富') > 0 OR instr(lower(COALESCE(e.merchant, '')), '蚂蚁基金') > 0) AND
                     (instr(e.merchant, '购买基金') > 0 OR instr(e.merchant, '基金申购') > 0 OR instr(e.product, '购买基金') > 0 OR
                      instr(e.product, '基金申购') > 0 OR instr(e.transactionType, '购买基金') > 0 OR instr(e.transactionType, '基金申购') > 0 OR
                      instr(e.transactionType, '申购基金') > 0 OR instr(e.transactionType, '基金认购') > 0 OR instr(e.transactionType, '认购基金') > 0 OR
                      instr(e.transactionType, '买入基金') > 0))
                ))
           )
           AND (
                :excludeSelfTransfers = 0 OR NOT (
                    COALESCE(t.decision, '') = 'SELF' OR
                    (COALESCE(t.decision, '') = '' AND (
                        instr(e.transactionType, '朝朝宝转入') > 0 OR instr(e.transactionType, '转入朝朝宝') > 0 OR
                        instr(e.transactionType, '朝朝宝转出') > 0 OR instr(e.transactionType, '转出朝朝宝') > 0 OR
                        instr(e.product, '朝朝宝转入') > 0 OR instr(e.product, '转入朝朝宝') > 0 OR
                        instr(e.product, '朝朝宝转出') > 0 OR instr(e.product, '转出朝朝宝') > 0 OR
                        (instr(e.product, '朝朝宝') > 0 AND (instr(e.transactionType, '转入') > 0 OR instr(e.transactionType, '转出') > 0)) OR
                        ((instr(lower(COALESCE(e.merchant, '')), '蚂蚁财富') > 0 OR instr(lower(COALESCE(e.merchant, '')), '蚂蚁基金') > 0) AND
                         (instr(e.merchant, '购买基金') > 0 OR instr(e.merchant, '基金申购') > 0 OR instr(e.product, '购买基金') > 0 OR
                          instr(e.product, '基金申购') > 0 OR instr(e.transactionType, '购买基金') > 0 OR instr(e.transactionType, '基金申购') > 0 OR
                          instr(e.transactionType, '申购基金') > 0 OR instr(e.transactionType, '基金认购') > 0 OR instr(e.transactionType, '认购基金') > 0 OR
                          instr(e.transactionType, '买入基金') > 0))
                    ))
                )
           )
           AND (:excludeSelfTransfers = 0 OR NOT (
                COALESCE(t.decision, '') = '' AND
                instr(lower(COALESCE(e.merchant, '') || ' ' || COALESCE(e.product, '') || ' ' || COALESCE(e.note, '') || ' ' || COALESCE(e.paymentMethod, '') || ' ' || COALESCE(e.transactionType, '') || ' ' || COALESCE(e.sourceCategory, '')), '基金') > 0 AND
                (instr(lower(COALESCE(e.merchant, '') || ' ' || COALESCE(e.product, '') || ' ' || COALESCE(e.note, '') || ' ' || COALESCE(e.paymentMethod, '') || ' ' || COALESCE(e.transactionType, '') || ' ' || COALESCE(e.sourceCategory, '')), '购买') > 0 OR instr(lower(COALESCE(e.merchant, '') || ' ' || COALESCE(e.product, '') || ' ' || COALESCE(e.note, '') || ' ' || COALESCE(e.paymentMethod, '') || ' ' || COALESCE(e.transactionType, '') || ' ' || COALESCE(e.sourceCategory, '')), '申购') > 0 OR instr(lower(COALESCE(e.merchant, '') || ' ' || COALESCE(e.product, '') || ' ' || COALESCE(e.note, '') || ' ' || COALESCE(e.paymentMethod, '') || ' ' || COALESCE(e.transactionType, '') || ' ' || COALESCE(e.sourceCategory, '')), '认购') > 0 OR
                 instr(lower(COALESCE(e.merchant, '') || ' ' || COALESCE(e.product, '') || ' ' || COALESCE(e.note, '') || ' ' || COALESCE(e.paymentMethod, '') || ' ' || COALESCE(e.transactionType, '') || ' ' || COALESCE(e.sourceCategory, '')), '买入') > 0 OR instr(lower(COALESCE(e.merchant, '') || ' ' || COALESCE(e.product, '') || ' ' || COALESCE(e.note, '') || ' ' || COALESCE(e.paymentMethod, '') || ' ' || COALESCE(e.transactionType, '') || ' ' || COALESCE(e.sourceCategory, '')), '定投') > 0 OR instr(lower(COALESCE(e.merchant, '') || ' ' || COALESCE(e.product, '') || ' ' || COALESCE(e.note, '') || ' ' || COALESCE(e.paymentMethod, '') || ' ' || COALESCE(e.transactionType, '') || ' ' || COALESCE(e.sourceCategory, '')), '赎回') > 0 OR
                 instr(lower(COALESCE(e.merchant, '') || ' ' || COALESCE(e.product, '') || ' ' || COALESCE(e.note, '') || ' ' || COALESCE(e.paymentMethod, '') || ' ' || COALESCE(e.transactionType, '') || ' ' || COALESCE(e.sourceCategory, '')), '卖出') > 0 OR instr(lower(COALESCE(e.merchant, '') || ' ' || COALESCE(e.product, '') || ' ' || COALESCE(e.note, '') || ' ' || COALESCE(e.paymentMethod, '') || ' ' || COALESCE(e.transactionType, '') || ' ' || COALESCE(e.sourceCategory, '')), '转换') > 0) AND
                instr(lower(COALESCE(e.merchant, '') || ' ' || COALESCE(e.product, '') || ' ' || COALESCE(e.note, '') || ' ' || COALESCE(e.paymentMethod, '') || ' ' || COALESCE(e.transactionType, '') || ' ' || COALESCE(e.sourceCategory, '')), '收益') = 0 AND instr(lower(COALESCE(e.merchant, '') || ' ' || COALESCE(e.product, '') || ' ' || COALESCE(e.note, '') || ' ' || COALESCE(e.paymentMethod, '') || ' ' || COALESCE(e.transactionType, '') || ' ' || COALESCE(e.sourceCategory, '')), '分红') = 0 AND instr(lower(COALESCE(e.merchant, '') || ' ' || COALESCE(e.product, '') || ' ' || COALESCE(e.note, '') || ' ' || COALESCE(e.paymentMethod, '') || ' ' || COALESCE(e.transactionType, '') || ' ' || COALESCE(e.sourceCategory, '')), '利息') = 0
           ))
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
        excludeReconciledRefunds: Boolean,
    ): Flow<Int>

    /**
     * 账本里出现过的月份（`yyyy-MM`，倒序）。
     * 兼容 `yyyy-MM-dd`、`yyyy/MM/dd`、`yyyy年MM月dd日` 与紧凑 `yyyyMMdd` 写法；
     * 无法识别成月份的原文不会出现在结果里。
     */
    @Query(
        """
        SELECT DISTINCT monthKey FROM (
            SELECT CASE
                       WHEN e.occurredAtText GLOB '[0-9][0-9][0-9][0-9][0-9][0-9][0-9][0-9]*'
                            AND substr(e.occurredAtText, 5, 1) <> '-'
                       THEN substr(e.occurredAtText, 1, 4) || '-' || substr(e.occurredAtText, 5, 2)
                       ELSE substr(replace(replace(replace(e.occurredAtText, '/', '-'), '年', '-'), '月', '-'), 1, 7)
                   END AS monthKey
            FROM normalized_events e
        )
        WHERE monthKey GLOB '[0-9][0-9][0-9][0-9]-[0-9][0-9]'
          AND substr(monthKey, 1, 4) BETWEEN '1990' AND '2100'
          AND substr(monthKey, 6, 2) BETWEEN '01' AND '12'
        ORDER BY monthKey DESC
        """,
    )
    fun availableMonthsFlow(): Flow<List<String>>

    /**
     * v0.5 汇总投影：筛选语义与 [reconciledTransactionsFlow] **逐字相同**（同样去掉银行影子），
     * 但不带 LIMIT，因此覆盖全部匹配记录。
     *
     * 只取判定与累加需要的紧凑字段；退款抵扣在仓库里用 BigDecimal 精确计算，
     * 并且**不受当前月份筛选影响**（跨月退款也能拿到，抵扣额归原消费月份）。
     */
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
        LEFT JOIN event_links sl ON sl.kind = 'SAME_TRANSACTION' AND sl.primaryEventId = e.eventId
        LEFT JOIN normalized_events fp ON fp.eventId = sl.secondaryEventId
        WHERE NOT EXISTS (
                  SELECT 1 FROM event_links sh
                  WHERE sh.kind = 'SAME_TRANSACTION' AND sh.secondaryEventId = e.eventId)
          AND (:providerId IS NULL OR :providerId = '' OR e.providerId = :providerId
               OR EXISTS (
                   SELECT 1 FROM event_links pl
                   JOIN normalized_events pn ON pn.eventId = pl.secondaryEventId
                   WHERE pl.kind = 'SAME_TRANSACTION' AND pl.primaryEventId = e.eventId
                     AND pn.providerId = :providerId))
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
                         COALESCE(d.fileName, '') || ' ' ||
                         COALESCE(fp.merchant, '') || ' ' || COALESCE(fp.product, '') || ' ' ||
                         COALESCE(fp.note, '') || ' ' || COALESCE(fp.paymentMethod, '') || ' ' ||
                         COALESCE(fp.providerId, '')),
                   lower(:search)) > 0)
          AND (:merchant IS NULL OR :merchant = '' OR
               instr(lower(COALESCE(e.merchant, '')), lower(:merchant)) > 0)
          AND (:direction IS NULL OR :direction = '' OR e.direction = :direction)
          AND (:dateFrom IS NULL OR :dateFrom = '' OR
               CASE
                   WHEN e.occurredAtText GLOB '[0-9][0-9][0-9][0-9][0-9][0-9][0-9][0-9]*'
                        AND substr(e.occurredAtText, 5, 1) <> '-'
                   THEN substr(e.occurredAtText, 1, 4) || '-' || substr(e.occurredAtText, 5, 2) || '-' || substr(e.occurredAtText, 7, 2)
                   ELSE substr(replace(replace(replace(e.occurredAtText, '/', '-'), '年', '-'), '月', '-'), 1, 10)
               END >= :dateFrom)
          AND (:dateTo IS NULL OR :dateTo = '' OR
               CASE
                   WHEN e.occurredAtText GLOB '[0-9][0-9][0-9][0-9][0-9][0-9][0-9][0-9]*'
                        AND substr(e.occurredAtText, 5, 1) <> '-'
                   THEN substr(e.occurredAtText, 1, 4) || '-' || substr(e.occurredAtText, 5, 2) || '-' || substr(e.occurredAtText, 7, 2)
                   ELSE substr(replace(replace(replace(e.occurredAtText, '/', '-'), '年', '-'), '月', '-'), 1, 10)
               END <= :dateTo)
           AND (
                :excludeReconciledRefunds = 0 OR NOT EXISTS (
                    SELECT 1 FROM event_links rr
                    WHERE rr.kind = 'REFUND' AND rr.isFullRefund = 1
                      AND (rr.primaryEventId = e.eventId OR e.eventId IN (
                        SELECT el2.secondaryEventId FROM event_links el2
                        WHERE el2.kind = 'REFUND' AND el2.primaryEventId = rr.primaryEventId
                      ))
                )
           )
           AND (
                :selfTransferOnly = 0 OR COALESCE(t.decision, '') = 'SELF' OR
                (COALESCE(t.decision, '') = '' AND (
                    instr(e.transactionType, '朝朝宝转入') > 0 OR instr(e.transactionType, '转入朝朝宝') > 0 OR
                    instr(e.transactionType, '朝朝宝转出') > 0 OR instr(e.transactionType, '转出朝朝宝') > 0 OR
                    instr(e.product, '朝朝宝转入') > 0 OR instr(e.product, '转入朝朝宝') > 0 OR
                    instr(e.product, '朝朝宝转出') > 0 OR instr(e.product, '转出朝朝宝') > 0 OR
                    (instr(e.product, '朝朝宝') > 0 AND (instr(e.transactionType, '转入') > 0 OR instr(e.transactionType, '转出') > 0)) OR
                    ((instr(lower(COALESCE(e.merchant, '')), '蚂蚁财富') > 0 OR instr(lower(COALESCE(e.merchant, '')), '蚂蚁基金') > 0) AND
                     (instr(e.merchant, '购买基金') > 0 OR instr(e.merchant, '基金申购') > 0 OR instr(e.product, '购买基金') > 0 OR
                      instr(e.product, '基金申购') > 0 OR instr(e.transactionType, '购买基金') > 0 OR instr(e.transactionType, '基金申购') > 0 OR
                      instr(e.transactionType, '申购基金') > 0 OR instr(e.transactionType, '基金认购') > 0 OR instr(e.transactionType, '认购基金') > 0 OR
                      instr(e.transactionType, '买入基金') > 0))
                ))
           )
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
        excludeReconciledRefunds: Boolean = false,
    ): Flow<List<TransactionSummaryRow>>

    /**
     * v0.5 独立参考计数：当前筛选范围里被省去的银行影子记录数。
     *
     * 影子自己的月份/分类不算数（口径以钱包规范记录为准），因此条件作用在 primary 上；
     * 这个计数**不进入** `matchingCount` 的恒等式。
     */
    @Query(
        """
        SELECT COUNT(*)
        FROM event_links sh
        JOIN normalized_events c ON c.eventId = sh.primaryEventId
        LEFT JOIN raw_records r ON r.rawId = c.rawId
        LEFT JOIN source_documents d ON d.documentId = COALESCE(c.documentId, r.documentId)
        LEFT JOIN event_categories m ON m.eventId = c.eventId
        LEFT JOIN event_transfers t ON t.eventId = c.eventId
        LEFT JOIN event_links sl ON sl.kind = 'SAME_TRANSACTION' AND sl.primaryEventId = c.eventId
        LEFT JOIN normalized_events fp ON fp.eventId = sl.secondaryEventId
        WHERE sh.kind = 'SAME_TRANSACTION'
          AND (:providerId IS NULL OR :providerId = '' OR c.providerId = :providerId
               OR EXISTS (
                   SELECT 1 FROM event_links pl
                   JOIN normalized_events pn ON pn.eventId = pl.secondaryEventId
                   WHERE pl.kind = 'SAME_TRANSACTION' AND pl.primaryEventId = c.eventId
                     AND pn.providerId = :providerId))
          AND (:categoryId IS NULL OR :categoryId = ''
               OR COALESCE(m.categoryId, c.suggestedCategory) = :categoryId)
          AND (:month IS NULL OR :month = '' OR
               CASE
                   WHEN c.occurredAtText GLOB '[0-9][0-9][0-9][0-9][0-9][0-9][0-9][0-9]*'
                        AND substr(c.occurredAtText, 5, 1) <> '-'
                   THEN substr(c.occurredAtText, 1, 4) || '-' || substr(c.occurredAtText, 5, 2)
                   ELSE substr(replace(replace(replace(c.occurredAtText, '/', '-'), '年', '-'), '月', '-'), 1, 7)
               END = :month)
          AND (:search = '' OR instr(
                   lower(c.merchant || ' ' || c.product || ' ' || c.note || ' ' ||
                         c.paymentMethod || ' ' || c.transactionType || ' ' || c.sourceCategory || ' ' ||
                         c.eventType || ' ' || c.status || ' ' || c.providerId || ' ' ||
                         c.amountDecimal || ' ' || COALESCE(c.nativeId, '') || ' ' ||
                         COALESCE(d.fileName, '') || ' ' ||
                         COALESCE(fp.merchant, '') || ' ' || COALESCE(fp.product, '') || ' ' ||
                         COALESCE(fp.note, '') || ' ' || COALESCE(fp.paymentMethod, '') || ' ' ||
                         COALESCE(fp.providerId, '')),
                   lower(:search)) > 0)
          AND (:merchant IS NULL OR :merchant = '' OR
               instr(lower(COALESCE(c.merchant, '')), lower(:merchant)) > 0)
          AND (:direction IS NULL OR :direction = '' OR c.direction = :direction)
          AND (:dateFrom IS NULL OR :dateFrom = '' OR
               CASE
                   WHEN c.occurredAtText GLOB '[0-9][0-9][0-9][0-9][0-9][0-9][0-9][0-9]*'
                        AND substr(c.occurredAtText, 5, 1) <> '-'
                   THEN substr(c.occurredAtText, 1, 4) || '-' || substr(c.occurredAtText, 5, 2) || '-' || substr(c.occurredAtText, 7, 2)
                   ELSE substr(replace(replace(replace(c.occurredAtText, '/', '-'), '年', '-'), '月', '-'), 1, 10)
               END >= :dateFrom)
          AND (:dateTo IS NULL OR :dateTo = '' OR
               CASE
                   WHEN c.occurredAtText GLOB '[0-9][0-9][0-9][0-9][0-9][0-9][0-9][0-9]*'
                        AND substr(c.occurredAtText, 5, 1) <> '-'
                   THEN substr(c.occurredAtText, 1, 4) || '-' || substr(c.occurredAtText, 5, 2) || '-' || substr(c.occurredAtText, 7, 2)
                   ELSE substr(replace(replace(replace(c.occurredAtText, '/', '-'), '年', '-'), '月', '-'), 1, 10)
               END <= :dateTo)
           AND (
                :excludeReconciledRefunds = 0 OR NOT EXISTS (
                    SELECT 1 FROM event_links rr
                    WHERE rr.kind = 'REFUND'
                      AND (rr.primaryEventId = c.eventId OR rr.secondaryEventId = c.eventId)
                )
           )
           AND (
                :selfTransferOnly = 0 OR COALESCE(t.decision, '') = 'SELF' OR
                (COALESCE(t.decision, '') = '' AND (
                    instr(c.transactionType, '朝朝宝转入') > 0 OR instr(c.transactionType, '转入朝朝宝') > 0 OR
                    instr(c.transactionType, '朝朝宝转出') > 0 OR instr(c.transactionType, '转出朝朝宝') > 0 OR
                    instr(c.product, '朝朝宝转入') > 0 OR instr(c.product, '转入朝朝宝') > 0 OR
                    instr(c.product, '朝朝宝转出') > 0 OR instr(c.product, '转出朝朝宝') > 0 OR
                    (instr(c.product, '朝朝宝') > 0 AND (instr(c.transactionType, '转入') > 0 OR instr(c.transactionType, '转出') > 0)) OR
                    ((instr(lower(COALESCE(c.merchant, '')), '蚂蚁财富') > 0 OR instr(lower(COALESCE(c.merchant, '')), '蚂蚁基金') > 0) AND
                     (instr(c.merchant, '购买基金') > 0 OR instr(c.merchant, '基金申购') > 0 OR instr(c.product, '购买基金') > 0 OR
                      instr(c.product, '基金申购') > 0 OR instr(c.transactionType, '购买基金') > 0 OR instr(c.transactionType, '基金申购') > 0 OR
                      instr(c.transactionType, '申购基金') > 0 OR instr(c.transactionType, '基金认购') > 0 OR instr(c.transactionType, '认购基金') > 0 OR
                      instr(c.transactionType, '买入基金') > 0))
                ))
           )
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
        excludeReconciledRefunds: Boolean = false,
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

    @Query("SELECT e.eventId FROM normalized_events e LEFT JOIN event_categories c ON c.eventId = e.eventId WHERE COALESCE(c.categoryId, e.suggestedCategory) = :category ORDER BY e.eventId ASC")
    suspend fun eventIdsByEffectiveCategory(category: String): List<String>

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
    @Query("UPDATE normalized_events SET occurredAtText = :occurredAtText WHERE eventId = :eventId")
    suspend fun updateEventOccurredAt(eventId: String, occurredAtText: String): Int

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

    /** 紧凑关联投影（不读创建时间），供候选过滤与占用判断。 */
    @Query(
        """
        SELECT linkId AS linkId, kind AS kind, primaryEventId AS primaryEventId,
               secondaryEventId AS secondaryEventId
        FROM event_links
        """,
    )
    suspend fun allEventLinks(): List<EventLinkRow>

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
                   lower(e.merchant || ' ' || e.product || ' ' || e.note || ' ' || e.paymentMethod),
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

    /** 按 ID 删除一条导入审计记录（用于删除未成功/无文档的导入记录）。 */
    @Query("DELETE FROM import_attempts WHERE attemptId = :attemptId")
    suspend fun deleteAttempt(attemptId: String): Int

    /** 与该 sha256 关联的剩余源文档数（用于判断原始文件是否仍被其他账单引用，决定是否删除文件）。 */
    @Query("SELECT COUNT(*) FROM source_documents WHERE sha256 = :sha256")
    suspend fun documentCountBySha(sha256: String): Int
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
    ],
    version = 6,
    exportSchema = true,
)
abstract class FinanceDatabase : RoomDatabase() {
    abstract fun dao(): FinanceDao

    companion object {
        const val MAIN_DATABASE_NAME = "finance_hub.db"

        @Volatile private var instance: FinanceDatabase? = null

        /** 生产库：唯一的用户账本库，绝不允许破坏性迁移。 */
        fun get(context: Context): FinanceDatabase = instance ?: synchronized(this) {
            instance ?: open(context, MAIN_DATABASE_NAME).also { instance = it }
        }

        fun open(context: Context, databaseName: String): FinanceDatabase =
            Room.databaseBuilder(context.applicationContext, FinanceDatabase::class.java, databaseName)
                .addMigrations(MIGRATION_1_2, MIGRATION_2_3, MIGRATION_3_4, MIGRATION_4_5, MIGRATION_5_6)
                .build()

        /** 仅供 JVM/Robolectric 测试使用；不涉及真实用户数据。 */
        fun inMemory(context: Context): FinanceDatabase =
            Room.inMemoryDatabaseBuilder(context.applicationContext, FinanceDatabase::class.java)
                .addMigrations(MIGRATION_1_2, MIGRATION_2_3, MIGRATION_3_4, MIGRATION_4_5, MIGRATION_5_6)
                .allowMainThreadQueries()
                .build()
    }
}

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
