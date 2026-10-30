package com.relos.personalfinance

import android.app.Application
import android.database.sqlite.SQLiteDatabase
import com.relos.personalfinance.data.EventAmountSplitEntity
import com.relos.personalfinance.data.EventLinkEntity
import com.relos.personalfinance.data.FinanceDatabase
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.File

/**
 * v5(原始) -> v6 迁移回归测试（真实 SQLite / Robolectric API 34）。
 *
 * 背景：v0.5（升级前的旧版本）在其 MIGRATION_4_5 中创建的 `event_links` 表**没有**
 * `isFullRefund` 列，而 `EventLinkEntity` 声明了该列（默认 0）。升级到 v6 只运行
 * MIGRATION_5_6（只新建 `event_amount_splits`），如果不补加该列，Room 会在打开 /
 * 首次查询时做 schema 校验并抛 `IllegalStateException: Migration didn't properly
 * handle: event_links(... isFullRefund ...)`，从而闪退（用户症状：进入「账单」明细
 * 列表时崩溃）。
 *
 * 本 fixture 依据 `app/schemas/.../5.json` 逐条建出**真正的原始 v5 库**（含
 * event_links 且无 isFullRefund，identityHash=752c…），再从 v5 升级，验证：
 * - MIGRATION_5_6 幂等地补加 isFullRefund 到 event_links；
 * - 升级后 DB 正常打开、查询、插入 event_links（含 isFullRefund）与 event_amount_splits；
 * - 重开数据库后 schema 稳定、不再抛错。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class MigrationV5ToV6Test {
    private lateinit var context: Application
    private lateinit var databaseName: String
    private lateinit var databaseFile: File

    @Before
    fun setUp() {
        context = RuntimeEnvironment.getApplication()
        databaseName = "migration-v5-v6-${System.nanoTime()}.db"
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
    fun originalV5WithoutIsFullRefundMigratesCleanlyToV6() = runBlocking {
        createOriginalV5Fixture()

        // 两次打开：首次跑迁移，重开验证 schema 已固化、不再抛错。
        var first: FinanceDatabase? = null
        try {
            first = FinanceDatabase.open(context, databaseName)
            val dao = first.dao()

            // 升级不丢原有数据：事件、互转标记、手动分类都在。
            assertEquals(5, dao.eventCount())
            assertEquals(1, dao.eventTransferCount())
            assertEquals("SELF", dao.eventTransfer("evt-v5-self")?.decision)
            assertEquals("FOOD", dao.eventCategoryOf("evt-v5-food")?.categoryId)

            // event_links 补加了 isFullRefund：能插入并回读该列（旧 schema 会因缺列插入失败）。
            val linkId = "link-full"
            dao.insertEventLink(
                EventLinkEntity(
                    linkId = linkId,
                    kind = "REFUND",
                    primaryEventId = "evt-v5-out",
                    secondaryEventId = "evt-v5-refund",
                    createdAtEpochMs = 1700000000000L,
                    isFullRefund = true,
                ),
            )
            val link = dao.eventLink(linkId)
            assertNotNull(link)
            assertEquals(true, link!!.isFullRefund)

            // event_amount_splits 表可用。
            dao.upsertSplits(
                listOf(
                    EventAmountSplitEntity(
                        splitId = "sp-1",
                        eventId = "evt-v5-food",
                        categoryId = "FOOD",
                        amountDecimal = "20.00",
                        note = "",
                        position = 0,
                        updatedAtEpochMs = 1700000000000L,
                    ),
                ),
            )
            assertEquals(1, dao.observeSplitsFlow("evt-v5-food").first().size)
        } finally {
            first?.close()
        }

        // 重开：schema 已固化，打开成功、数据仍在、不再触发迁移崩溃。
        val reopened = FinanceDatabase.open(context, databaseName)
        try {
            assertEquals(5, reopened.dao().eventCount())
            assertEquals(1, reopened.dao().eventLinkCount())
            assertEquals(1, reopened.dao().observeSplitsFlow("evt-v5-food").first().size)
            // 幂等：重开不新增事件。
            assertEquals(5, reopened.dao().eventCount())
        } finally {
            reopened.close()
        }
    }

    /** 建真正的原始 v5 库：v4 全部表 + event_links（无 isFullRefund，等同旧 MIGRATION_4_5）。
     *  identityHash 取自 5.json。 */
    private fun createOriginalV5Fixture() {
        val database = SQLiteDatabase.openOrCreateDatabase(databaseFile, null)
        try {
            createV4TablesWithoutLinks(database)
            // 原始 v5 的 event_links：无 isFullRefund 列。
            database.execSQL(
                "CREATE TABLE IF NOT EXISTS `event_links` (`linkId` TEXT NOT NULL, " +
                    "`kind` TEXT NOT NULL, `primaryEventId` TEXT NOT NULL, `secondaryEventId` TEXT NOT NULL, " +
                    "`createdAtEpochMs` INTEGER NOT NULL, PRIMARY KEY(`linkId`))",
            )
            database.execSQL(
                "CREATE UNIQUE INDEX IF NOT EXISTS `index_event_links_kind_secondaryEventId` " +
                    "ON `event_links` (`kind`, `secondaryEventId`)",
            )
            database.execSQL(
                "CREATE INDEX IF NOT EXISTS `index_event_links_primaryEventId` " +
                    "ON `event_links` (`primaryEventId`)",
            )

            database.execSQL("INSERT INTO `providers` VALUES ('WECHAT', '微信支付', 'FILE_IMPORT')")
            database.execSQL("INSERT INTO `accounts` VALUES ('$ACCOUNT_ID', 'WECHAT', NULL, 'CNY')")
            database.execSQL(
                "INSERT INTO `source_documents` VALUES ('$DOCUMENT_ID', 'WECHAT', '$ACCOUNT_ID', " +
                    "'wechat_v5_6.csv', 'csv', '$SHA', '/tmp/wechat_v5_6.csv', 1700000000000, NULL, " +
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
                        "NULL, 'R5|${expected.eventId}', '${expected.eventType}', '${expected.direction}', " +
                        "'${expected.amount}', 'CNY', '${expected.occurredAt}', '${expected.status}', " +
                        "'AUTHORITATIVE_UNRECONCILED', '$rawId', '$DOCUMENT_ID', ${index + 1}, NULL, " +
                        "'示例商户', '', '', '零钱', '商户消费', '其他', 'UNCATEGORIZED', 'NONE', 1)",
                )
            }
            database.execSQL("INSERT INTO `event_transfers` VALUES ('evt-v5-self', 'SELF', 1700000000000)")
            database.execSQL("INSERT INTO `event_categories` VALUES ('evt-v5-food', 'FOOD', 1700000000000)")
            database.version = 5
            database.execSQL(
                "CREATE TABLE IF NOT EXISTS room_master_table (id INTEGER PRIMARY KEY, identity_hash TEXT)",
            )
            database.execSQL(
                "INSERT OR REPLACE INTO room_master_table (id, identity_hash) " +
                    "VALUES (42, '$V5_IDENTITY_HASH')",
            )
        } finally {
            database.close()
        }
    }

    private fun createV4TablesWithoutLinks(db: SQLiteDatabase) {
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
        const val DOCUMENT_ID = "doc-v5-001"
        const val SHA = "b1946ac92492d2347c6235b4d2611184"

        /** v0.5 导出 schema（5.json）里的 identityHash：fixture 必须是真正的原始 v5 库。 */
        const val V5_IDENTITY_HASH = "752c43119923b9d3315671c7ac3b5a16"

        val fixtureEvents = listOf(
            FixtureEvent("evt-v5-out", "100.00", "OUT", "支付成功", "TRANSACTION", "2026-10-04 12:00:00"),
            FixtureEvent("evt-v5-refund", "50.00", "IN", "退款成功", "REFUND", "2026-10-06 12:00:00"),
            FixtureEvent("evt-v5-self", "100.00", "OUT", "转账成功", "TRANSACTION", "2026-10-07 09:00:00"),
            FixtureEvent("evt-v5-food", "32.00", "OUT", "支付成功", "TRANSACTION", "2026-10-08 12:30:00"),
            FixtureEvent("evt-v5-review", "20.00", "IN", "已收钱", "TRANSACTION", "2026-10-09 18:00:00"),
        )
    }
}
