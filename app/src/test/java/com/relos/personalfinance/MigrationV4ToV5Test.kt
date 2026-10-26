package com.relos.personalfinance

import android.app.Application
import android.database.sqlite.SQLiteDatabase
import com.relos.personalfinance.data.DataQuality
import com.relos.personalfinance.data.FinanceDatabase
import com.relos.personalfinance.data.LinkKind
import com.relos.personalfinance.data.ReconciliationRepository
import com.relos.personalfinance.data.SelfTransferDecision
import com.relos.personalfinance.data.TransactionCategory
import com.relos.personalfinance.data.TransactionRepository
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.File

/**
 * v4 -> v5 迁移测试（真实 SQLite / Robolectric API 34）。
 *
 * fixture 依据 `app/schemas/.../4.json` 的建表语句逐条生成（含索引与 identityHash），
 * 写入 5 条**合成**事件 + 1 条本人互转标记 + 1 条手动分类，模拟「手机上已经装过 v0.4」的升级场景：
 *
 * - 升级只新建空的 `event_links` 表（+ 唯一索引与 primaryEventId 索引），不预置任何关联，
 *   也不会自动把任何两笔记录连起来；
 * - 既有事件的 ID、指纹、金额、方向、状态、币种、时间、质量、来源关联、展示元数据一律不变；
 * - 本人互转标记与手动分类保留；统计口径与升级前完全一致；
 * - 升级后可以正常确认/取消关联，并影响净支出与去重计数；重开数据库后事件与标记仍在。
 *
 * 这里验证的是本机 fixture，**不是**真机用户库回放。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class MigrationV4ToV5Test {
    private lateinit var context: Application
    private lateinit var databaseName: String
    private lateinit var databaseFile: File

    @Before
    fun setUp() {
        context = RuntimeEnvironment.getApplication()
        databaseName = "migration-v4-v5-${System.nanoTime()}.db"
        databaseFile = context.getDatabasePath(databaseName)
        databaseFile.parentFile?.mkdirs()
    }

    @After
    fun tearDown() {
        File(context.getDatabasePath(databaseName).absolutePath).delete()
        File("${context.getDatabasePath(databaseName).absolutePath}-shm").delete()
        File("${context.getDatabasePath(databaseName).absolutePath}-wal").delete()
    }

    @Test
    fun migrationAddsEmptyLinkTableAndPreservesV4Data() = runBlocking {
        createV4Fixture()
        val db = FinanceDatabase.open(context, databaseName)
        try {
            val dao = db.dao()
            val transactions = TransactionRepository(db)
            val reconciliation = ReconciliationRepository(db)

            // 1) 新表存在且为空：升级不会预置任何关联。
            assertEquals(0, dao.eventLinkCount())
            assertEquals(5, dao.eventCount())
            assertEquals(1, dao.documentCount())
            assertEquals(5, dao.rawRecordCount())
            assertTrue(dao.allEventLinks().isEmpty())

            // 2) 既有事件逐字段保留。
            val stored = dao.eventsOnce(100).associateBy { it.eventId }
            assertEquals(5, stored.size)
            fixtureEvents.forEachIndexed { index, expected ->
                val actual = stored.getValue(expected.eventId)
                assertEquals(expected.amount, actual.amountDecimal)
                assertEquals("CNY", actual.currency)
                assertEquals(expected.direction, actual.direction)
                assertEquals(expected.status, actual.status)
                assertEquals(expected.eventType, actual.eventType)
                assertEquals(expected.occurredAt, actual.occurredAtText)
                assertEquals("R4|${expected.eventId}", actual.eventFingerprint)
                assertEquals(DOCUMENT_ID, actual.documentId)
                assertEquals(DataQuality.AUTHORITATIVE_UNRECONCILED.name, actual.quality)
                assertEquals("示例商户", actual.merchant)
            }

            // 3) 本人互转标记与手动分类保留。
            assertEquals(1, dao.eventTransferCount())
            assertEquals(SelfTransferDecision.SELF.name, dao.eventTransfer("evt-v4-self")?.decision)
            assertEquals(TransactionCategory.FOOD.name, dao.eventCategoryOf("evt-v4-food")?.categoryId)

            // 4) 统计口径与升级前一致：没有关联、没有退款抵扣、没有去重。
            val before = transactions.observeSummary(null, null, null, "", excludeSelfTransfers = false).first()
            assertEquals(5, before.matchingCount)
            // v0.6：未匹配但明确退款线索的入账（50.00 退款成功）进 pendingRefund，不再当收入。
            assertEquals(4, before.includedCount)
            assertEquals(1, before.pendingRefundCount)
            assertEquals(0, before.excludedCapitalTransferCount)
            assertEquals(0, before.excludedReconciledCount)
            assertEquals(0, before.deduplicatedSourceCount)
            assertEquals("0.00", before.currencies.single().refundOffsetDecimal)
            // 100.00 + 100.00（本人互转标记仍然计入）+ 32.00 = 232.00 支出；20.00 收入。
            assertEquals("232.00", before.currencies.single().expenseDecimal)
            assertEquals("20.00", before.currencies.single().incomeDecimal)
            assertEquals("50.00", before.currencies.single().pendingRefundDecimal)
            assertEquals(5, transactions.observeTransactions(null, null, null, "", 50).first().size)
            assertEquals(5, transactions.observeMatchingCount(null, null, null, "").first())
            assertTrue(
                transactions.observeTransactions(null, null, null, "", 50).first()
                    .all { it.refundTotalDecimal == "0.00" && it.netExpenseDecimal == null },
            )

            // 5) 升级后关联生效：退款抵扣 + 取消还原。
            val linkId = reconciliation.confirm(LinkKind.REFUND, "evt-v4-out", "evt-v4-refund")
            val after = transactions.observeSummary(null, null, null, "", excludeSelfTransfers = false).first()
            assertEquals(5, after.matchingCount)
            assertEquals(4, after.includedCount)
            assertEquals(1, after.excludedReconciledCount)
            assertEquals("182.00", after.currencies.single().expenseDecimal)
            assertEquals("20.00", after.currencies.single().incomeDecimal)
            assertEquals("50.00", after.currencies.single().refundOffsetDecimal)
            reconciliation.unlink(linkId)
            assertEquals(
                before,
                transactions.observeSummary(null, null, null, "", excludeSelfTransfers = false).first(),
            )
        } finally {
            db.close()
        }

        // 6) 重开数据库：关联已取消，事件与标记仍在。
        val reopened = FinanceDatabase.open(context, databaseName)
        try {
            assertEquals(0, reopened.dao().eventLinkCount())
            assertEquals(5, reopened.dao().eventCount())
            assertEquals(1, reopened.dao().eventTransferCount())
            assertNotNull(reopened.dao().eventCategoryOf("evt-v4-food"))
            assertNull(reopened.dao().eventLink("不存在的关联"))
        } finally {
            reopened.close()
        }
    }

    /** 建一个真正的 v4 库：4.json 建表语句 + 索引 + room_master_table identityHash。 */
    private fun createV4Fixture() {
        val database = SQLiteDatabase.openOrCreateDatabase(databaseFile, null)
        try {
            createV4Tables(database)
            database.execSQL("INSERT INTO `providers` VALUES ('WECHAT', '微信支付', 'FILE_IMPORT')")
            database.execSQL("INSERT INTO `accounts` VALUES ('$ACCOUNT_ID', 'WECHAT', NULL, 'CNY')")
            database.execSQL(
                "INSERT INTO `source_documents` VALUES ('$DOCUMENT_ID', 'WECHAT', '$ACCOUNT_ID', " +
                    "'wechat_v4_5.csv', 'csv', '$SHA', '/tmp/wechat_v4_5.csv', 1700000000000, NULL, " +
                    "'AUTHORITATIVE_UNRECONCILED')",
            )
            fixtureEvents.forEachIndexed { index, expected ->
                val rawId = "$DOCUMENT_ID-row-${index + 1}"
                database.execSQL(
                    "INSERT INTO `raw_records` VALUES ('$rawId', '$DOCUMENT_ID', ${index + 1}, NULL, " +
                        "'raw payload', 'PARSED', 2)",
                )
                database.execSQL(
                    "INSERT INTO `normalized_events` VALUES ('${expected.eventId}', 'WECHAT', '$ACCOUNT_ID', " +
                        "NULL, 'R4|${expected.eventId}', '${expected.eventType}', '${expected.direction}', " +
                        "'${expected.amount}', 'CNY', '${expected.occurredAt}', '${expected.status}', " +
                        "'AUTHORITATIVE_UNRECONCILED', '$rawId', '$DOCUMENT_ID', ${index + 1}, NULL, " +
                        "'示例商户', '', '', '零钱', '商户消费', '其他', 'UNCATEGORIZED', 'NONE', 1)",
                )
            }
            database.execSQL("INSERT INTO `event_transfers` VALUES ('evt-v4-self', 'SELF', 1700000000000)")
            database.execSQL("INSERT INTO `event_categories` VALUES ('evt-v4-food', 'FOOD', 1700000000000)")
            database.version = 4
            database.execSQL(
                "CREATE TABLE IF NOT EXISTS room_master_table (id INTEGER PRIMARY KEY, identity_hash TEXT)",
            )
            database.execSQL(
                "INSERT OR REPLACE INTO room_master_table (id, identity_hash) " +
                    "VALUES (42, '$V4_IDENTITY_HASH')",
            )
        } finally {
            database.close()
        }
    }

    private fun createV4Tables(db: SQLiteDatabase) {
        db.execSQL("CREATE TABLE IF NOT EXISTS `providers` (`providerId` TEXT NOT NULL, `displayName` TEXT NOT NULL, `capabilitiesJson` TEXT NOT NULL, PRIMARY KEY(`providerId`))")
        db.execSQL("CREATE TABLE IF NOT EXISTS `accounts` (`accountId` TEXT NOT NULL, `providerId` TEXT NOT NULL, `maskedRef` TEXT, `currency` TEXT NOT NULL, PRIMARY KEY(`accountId`))")
        db.execSQL("CREATE INDEX IF NOT EXISTS `index_accounts_providerId` ON `accounts` (`providerId`)")
        db.execSQL("CREATE TABLE IF NOT EXISTS `source_documents` (`documentId` TEXT NOT NULL, `providerId` TEXT NOT NULL, `accountId` TEXT NOT NULL, `fileName` TEXT NOT NULL, `format` TEXT NOT NULL, `sha256` TEXT NOT NULL, `localPath` TEXT NOT NULL, `importedAtEpochMs` INTEGER NOT NULL, `originalRange` TEXT, `quality` TEXT NOT NULL, PRIMARY KEY(`documentId`))")
        db.execSQL("CREATE UNIQUE INDEX IF NOT EXISTS `index_source_documents_providerId_accountId_sha256` ON `source_documents` (`providerId`, `accountId`, `sha256`)")
        db.execSQL("CREATE TABLE IF NOT EXISTS `raw_records` (`rawId` TEXT NOT NULL, `documentId` TEXT NOT NULL, `rowIndex` INTEGER NOT NULL, `nativeRecordId` TEXT, `rawPayload` TEXT NOT NULL, `parseStatus` TEXT NOT NULL DEFAULT 'PARSED', `parserVersion` INTEGER NOT NULL DEFAULT 1, PRIMARY KEY(`rawId`))")
        db.execSQL("CREATE UNIQUE INDEX IF NOT EXISTS `index_raw_records_documentId_rowIndex_parserVersion` ON `raw_records` (`documentId`, `rowIndex`, `parserVersion`)")
        db.execSQL("CREATE TABLE IF NOT EXISTS `normalized_events` (`eventId` TEXT NOT NULL, `providerId` TEXT NOT NULL, `accountId` TEXT NOT NULL, `nativeId` TEXT, `eventFingerprint` TEXT NOT NULL, `eventType` TEXT NOT NULL, `direction` TEXT NOT NULL, `amountDecimal` TEXT NOT NULL, `currency` TEXT NOT NULL, `occurredAtText` TEXT NOT NULL, `status` TEXT NOT NULL, `quality` TEXT NOT NULL, `rawId` TEXT NOT NULL, `documentId` TEXT, `sourceRowNumber` INTEGER, `importAttemptId` TEXT, `merchant` TEXT NOT NULL DEFAULT '', `product` TEXT NOT NULL DEFAULT '', `note` TEXT NOT NULL DEFAULT '', `paymentMethod` TEXT NOT NULL DEFAULT '', `transactionType` TEXT NOT NULL DEFAULT '', `sourceCategory` TEXT NOT NULL DEFAULT '', `suggestedCategory` TEXT NOT NULL DEFAULT 'UNCATEGORIZED', `categoryOrigin` TEXT NOT NULL DEFAULT 'NONE', `metadataVersion` INTEGER NOT NULL DEFAULT 0, PRIMARY KEY(`eventId`))")
        db.execSQL("CREATE UNIQUE INDEX IF NOT EXISTS `index_normalized_events_eventFingerprint` ON `normalized_events` (`eventFingerprint`)")
        db.execSQL("CREATE INDEX IF NOT EXISTS `index_normalized_events_providerId_accountId_nativeId` ON `normalized_events` (`providerId`, `accountId`, `nativeId`)")
        db.execSQL("CREATE TABLE IF NOT EXISTS `import_attempts` (`attemptId` TEXT NOT NULL, `providerId` TEXT NOT NULL, `accountId` TEXT NOT NULL, `fileName` TEXT NOT NULL, `format` TEXT NOT NULL, `sha256` TEXT NOT NULL, `localPath` TEXT NOT NULL, `status` TEXT NOT NULL, `createdAtEpochMs` INTEGER NOT NULL, `updatedAtEpochMs` INTEGER NOT NULL, `encoding` TEXT, `delimiterLabel` TEXT, `headerRowIndex` INTEGER, `rawRowCount` INTEGER NOT NULL, `parsedCount` INTEGER NOT NULL, `invalidCount` INTEGER NOT NULL, `duplicateInFileCount` INTEGER NOT NULL, `duplicateExistingCount` INTEGER NOT NULL, `crossFileCandidateCount` INTEGER NOT NULL, `committedEventCount` INTEGER NOT NULL, `warningsText` TEXT, `errorMessage` TEXT, `documentId` TEXT, PRIMARY KEY(`attemptId`))")
        db.execSQL("CREATE INDEX IF NOT EXISTS `index_import_attempts_createdAtEpochMs` ON `import_attempts` (`createdAtEpochMs`)")
        db.execSQL("CREATE INDEX IF NOT EXISTS `index_import_attempts_providerId_accountId` ON `import_attempts` (`providerId`, `accountId`)")
        db.execSQL("CREATE TABLE IF NOT EXISTS `sync_runs` (`runId` TEXT NOT NULL, `providerId` TEXT NOT NULL, `accountId` TEXT NOT NULL, `mode` TEXT NOT NULL, `status` TEXT NOT NULL, `startedAtEpochMs` INTEGER NOT NULL, `endedAtEpochMs` INTEGER, `lastError` TEXT, PRIMARY KEY(`runId`))")
        db.execSQL("CREATE INDEX IF NOT EXISTS `index_sync_runs_providerId_accountId` ON `sync_runs` (`providerId`, `accountId`)")
        db.execSQL("CREATE TABLE IF NOT EXISTS `coverage_intervals` (`coverageId` TEXT NOT NULL, `providerId` TEXT NOT NULL, `accountId` TEXT NOT NULL, `dataKind` TEXT NOT NULL, `startText` TEXT NOT NULL, `endText` TEXT NOT NULL, `quality` TEXT NOT NULL, `evidenceId` TEXT NOT NULL, PRIMARY KEY(`coverageId`))")
        db.execSQL("CREATE TABLE IF NOT EXISTS `provider_authorizations` (`authorizationId` TEXT NOT NULL, `providerId` TEXT NOT NULL, `accountId` TEXT NOT NULL, `method` TEXT NOT NULL, `scopes` TEXT NOT NULL, `issuedAtEpochMs` INTEGER NOT NULL, `expiresAtEpochMs` INTEGER, `revokedAtEpochMs` INTEGER, `externalSubjectMasked` TEXT, PRIMARY KEY(`authorizationId`))")
        db.execSQL("CREATE TABLE IF NOT EXISTS `event_categories` (`eventId` TEXT NOT NULL, `categoryId` TEXT NOT NULL, `updatedAtEpochMs` INTEGER NOT NULL, PRIMARY KEY(`eventId`))")
        db.execSQL("CREATE TABLE IF NOT EXISTS `event_transfers` (`eventId` TEXT NOT NULL, `decision` TEXT NOT NULL, `updatedAtEpochMs` INTEGER NOT NULL, PRIMARY KEY(`eventId`))")
    }

    private data class FixtureEvent(
        val eventId: String,
        val amount: String,
        val direction: String,
        val status: String,
        val eventType: String,
        val occurredAt: String,
    )

    private companion object {
        const val ACCOUNT_ID = "default-wechat"
        const val DOCUMENT_ID = "doc-v4-001"
        const val SHA = "b1946ac92492d2347c6235b4d2611184"

        /** v0.4 导出 schema（4.json）里的 identityHash：fixture 必须是真正的 v4 库。 */
        const val V4_IDENTITY_HASH = "2be66fd81486d9082db8248d49ef32f5"

        val fixtureEvents = listOf(
            FixtureEvent("evt-v4-out", "100.00", "OUT", "支付成功", "TRANSACTION", "2026-10-04 12:00:00"),
            FixtureEvent("evt-v4-refund", "50.00", "IN", "退款成功", "REFUND", "2026-10-06 12:00:00"),
            FixtureEvent("evt-v4-self", "100.00", "OUT", "转账成功", "TRANSACTION", "2026-10-07 09:00:00"),
            FixtureEvent("evt-v4-food", "32.00", "OUT", "支付成功", "TRANSACTION", "2026-10-08 12:30:00"),
            FixtureEvent("evt-v4-review", "20.00", "IN", "已收钱", "TRANSACTION", "2026-10-09 18:00:00"),
        )
    }
}
