package com.relos.personalfinance

import android.app.Application
import android.database.sqlite.SQLiteDatabase
import com.relos.personalfinance.data.DeterminationOrigin
import com.relos.personalfinance.data.EventValidityEntity
import com.relos.personalfinance.data.FinanceDatabase
import com.relos.personalfinance.data.InvalidTransactionDecision
import com.relos.personalfinance.data.reanalysis.HistoricalReanalysisRepository
import com.relos.personalfinance.data.reanalysis.ReanalysisModule
import com.relos.personalfinance.data.reanalysis.ReanalysisRequest
import com.relos.personalfinance.data.reanalysis.ReanalysisTier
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
 * v9 -> v11 迁移测试（规格 §5.3「决定来源 + ruleVersion」）。
 *
 * 不用 mock：按**导出的 v9 schema** 建真实 SQLite 文件并写入历史决定，再让 Room 走
 * 真实的 [com.relos.personalfinance.data.MIGRATION_9_10] -> [com.relos.personalfinance.data.MIGRATION_10_11]，
 * 验证：
 * 1. 旧事件一行不丢、决定值不变；
 * 2. 升级前的决定一律 `LEGACY_UNKNOWN` + 空 `ruleVersion`（不知道来源/规则版本 = 默认保护）；
 * 3. 升级后的库能被历史重算正常读取，且不会自动改写受保护的历史决定。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class MigrationV10ToV11Test {
    private lateinit var context: Application
    private lateinit var databaseName: String
    private lateinit var databaseFile: File

    @Before
    fun setUp() {
        context = RuntimeEnvironment.getApplication()
        databaseName = "migration-v9-${System.nanoTime()}.db"
        databaseFile = context.getDatabasePath(databaseName)
        databaseFile.parentFile?.mkdirs()
    }

    @After
    fun tearDown() {
        context.deleteDatabase(databaseName)
    }

    @Test
    fun ruleVersionIsBackfilledAsUnknownAndDecisionsSurvive() = runBlocking {
        createV9Database()

        val db = FinanceDatabase.open(context, databaseName)
        try {
            val dao = db.dao()
            assertEquals("历史事件不能被迁移丢掉", 2, dao.eventCount())

            // 升级前的决定：来源一律 LEGACY_UNKNOWN，规则版本为空串（默认保护）。
            val manual = dao.eventValidity("evt-v10-manual")
            assertNotNull(manual)
            assertEquals(InvalidTransactionDecision.INVALID.name, manual!!.decision)
            assertEquals(DeterminationOrigin.LEGACY_UNKNOWN.name, manual.origin)
            assertEquals("", manual.ruleVersion)

            val legacy = dao.eventValidity("evt-v10-legacy")
            assertEquals(DeterminationOrigin.LEGACY_UNKNOWN.name, legacy!!.origin)
            assertEquals("", legacy.ruleVersion)

            // 新写入的决定可以正常带上来源与规则版本。
            dao.upsertEventValidity(
                EventValidityEntity(
                    eventId = "evt-v10-manual",
                    decision = InvalidTransactionDecision.VALID.name,
                    reason = "测试",
                    updatedAtEpochMs = 1_700_000_100_000L,
                    origin = DeterminationOrigin.AUTO.name,
                    ruleVersion = "invalid-v2",
                ),
            )
            val updated = dao.eventValidity("evt-v10-manual")!!
            assertEquals(DeterminationOrigin.AUTO.name, updated.origin)
            assertEquals("invalid-v2", updated.ruleVersion)

            // 升级后的库能被历史重算读取；受保护的历史决定不会被自动改写。
            val repository = HistoricalReanalysisRepository(context, db, now = { 1_700_000_300_000L })
            val plan = repository.preview(ReanalysisRequest(modules = ReanalysisModule.ALL))
            assertEquals(2, plan.scannedEvents)
            assertTrue("人工/来源不明的历史决定不能被自动改写", plan.safeAutomatic.isEmpty())
        } finally {
            db.close()
        }
    }

    /** 按导出的 v9 schema 建表（列顺序/默认值/索引与 Room 期望逐字一致），再走真实迁移。 */
    private fun createV9Database() {
        val sqlite = SQLiteDatabase.openOrCreateDatabase(databaseFile, null)
        try {
            sqlite.execSQL("""CREATE TABLE IF NOT EXISTS `providers` (`providerId` TEXT NOT NULL, `displayName` TEXT NOT NULL, `capabilitiesJson` TEXT NOT NULL, PRIMARY KEY(`providerId`))""")
            sqlite.execSQL("""CREATE TABLE IF NOT EXISTS `accounts` (`accountId` TEXT NOT NULL, `providerId` TEXT NOT NULL, `maskedRef` TEXT, `currency` TEXT NOT NULL, PRIMARY KEY(`accountId`))""")
            sqlite.execSQL("""CREATE INDEX IF NOT EXISTS `index_accounts_providerId` ON `accounts` (`providerId`)""")
            sqlite.execSQL("""CREATE TABLE IF NOT EXISTS `source_documents` (`documentId` TEXT NOT NULL, `providerId` TEXT NOT NULL, `accountId` TEXT NOT NULL, `fileName` TEXT NOT NULL, `format` TEXT NOT NULL, `sha256` TEXT NOT NULL, `localPath` TEXT NOT NULL, `importedAtEpochMs` INTEGER NOT NULL, `originalRange` TEXT, `quality` TEXT NOT NULL, PRIMARY KEY(`documentId`))""")
            sqlite.execSQL("""CREATE UNIQUE INDEX IF NOT EXISTS `index_source_documents_providerId_accountId_sha256` ON `source_documents` (`providerId`, `accountId`, `sha256`)""")
            sqlite.execSQL("""CREATE TABLE IF NOT EXISTS `raw_records` (`rawId` TEXT NOT NULL, `documentId` TEXT NOT NULL, `rowIndex` INTEGER NOT NULL, `nativeRecordId` TEXT, `rawPayload` TEXT NOT NULL, `parseStatus` TEXT NOT NULL DEFAULT 'PARSED', `parserVersion` INTEGER NOT NULL DEFAULT 1, PRIMARY KEY(`rawId`))""")
            sqlite.execSQL("""CREATE UNIQUE INDEX IF NOT EXISTS `index_raw_records_documentId_rowIndex_parserVersion` ON `raw_records` (`documentId`, `rowIndex`, `parserVersion`)""")
            sqlite.execSQL("""CREATE TABLE IF NOT EXISTS `normalized_events` (`eventId` TEXT NOT NULL, `providerId` TEXT NOT NULL, `accountId` TEXT NOT NULL, `nativeId` TEXT, `eventFingerprint` TEXT NOT NULL, `eventType` TEXT NOT NULL, `direction` TEXT NOT NULL, `amountDecimal` TEXT NOT NULL, `currency` TEXT NOT NULL, `occurredAtText` TEXT NOT NULL, `status` TEXT NOT NULL, `quality` TEXT NOT NULL, `rawId` TEXT NOT NULL, `documentId` TEXT, `sourceRowNumber` INTEGER, `importAttemptId` TEXT, `merchant` TEXT NOT NULL DEFAULT '', `product` TEXT NOT NULL DEFAULT '', `note` TEXT NOT NULL DEFAULT '', `paymentMethod` TEXT NOT NULL DEFAULT '', `transactionType` TEXT NOT NULL DEFAULT '', `sourceCategory` TEXT NOT NULL DEFAULT '', `suggestedCategory` TEXT NOT NULL DEFAULT 'UNCATEGORIZED', `categoryOrigin` TEXT NOT NULL DEFAULT 'NONE', `metadataVersion` INTEGER NOT NULL DEFAULT 0, PRIMARY KEY(`eventId`))""")
            sqlite.execSQL("""CREATE UNIQUE INDEX IF NOT EXISTS `index_normalized_events_eventFingerprint` ON `normalized_events` (`eventFingerprint`)""")
            sqlite.execSQL("""CREATE INDEX IF NOT EXISTS `index_normalized_events_providerId_accountId_nativeId` ON `normalized_events` (`providerId`, `accountId`, `nativeId`)""")
            sqlite.execSQL("""CREATE TABLE IF NOT EXISTS `import_attempts` (`attemptId` TEXT NOT NULL, `providerId` TEXT NOT NULL, `accountId` TEXT NOT NULL, `fileName` TEXT NOT NULL, `format` TEXT NOT NULL, `sha256` TEXT NOT NULL, `localPath` TEXT NOT NULL, `status` TEXT NOT NULL, `createdAtEpochMs` INTEGER NOT NULL, `updatedAtEpochMs` INTEGER NOT NULL, `encoding` TEXT, `delimiterLabel` TEXT, `headerRowIndex` INTEGER, `rawRowCount` INTEGER NOT NULL, `parsedCount` INTEGER NOT NULL, `invalidCount` INTEGER NOT NULL, `duplicateInFileCount` INTEGER NOT NULL, `duplicateExistingCount` INTEGER NOT NULL, `crossFileCandidateCount` INTEGER NOT NULL, `committedEventCount` INTEGER NOT NULL, `warningsText` TEXT, `errorMessage` TEXT, `documentId` TEXT, PRIMARY KEY(`attemptId`))""")
            sqlite.execSQL("""CREATE INDEX IF NOT EXISTS `index_import_attempts_createdAtEpochMs` ON `import_attempts` (`createdAtEpochMs`)""")
            sqlite.execSQL("""CREATE INDEX IF NOT EXISTS `index_import_attempts_providerId_accountId` ON `import_attempts` (`providerId`, `accountId`)""")
            sqlite.execSQL("""CREATE TABLE IF NOT EXISTS `sync_runs` (`runId` TEXT NOT NULL, `providerId` TEXT NOT NULL, `accountId` TEXT NOT NULL, `mode` TEXT NOT NULL, `status` TEXT NOT NULL, `startedAtEpochMs` INTEGER NOT NULL, `endedAtEpochMs` INTEGER, `lastError` TEXT, PRIMARY KEY(`runId`))""")
            sqlite.execSQL("""CREATE INDEX IF NOT EXISTS `index_sync_runs_providerId_accountId` ON `sync_runs` (`providerId`, `accountId`)""")
            sqlite.execSQL("""CREATE TABLE IF NOT EXISTS `coverage_intervals` (`coverageId` TEXT NOT NULL, `providerId` TEXT NOT NULL, `accountId` TEXT NOT NULL, `dataKind` TEXT NOT NULL, `startText` TEXT NOT NULL, `endText` TEXT NOT NULL, `quality` TEXT NOT NULL, `evidenceId` TEXT NOT NULL, PRIMARY KEY(`coverageId`))""")
            sqlite.execSQL("""CREATE TABLE IF NOT EXISTS `provider_authorizations` (`authorizationId` TEXT NOT NULL, `providerId` TEXT NOT NULL, `accountId` TEXT NOT NULL, `method` TEXT NOT NULL, `scopes` TEXT NOT NULL, `issuedAtEpochMs` INTEGER NOT NULL, `expiresAtEpochMs` INTEGER, `revokedAtEpochMs` INTEGER, `externalSubjectMasked` TEXT, PRIMARY KEY(`authorizationId`))""")
            sqlite.execSQL("""CREATE TABLE IF NOT EXISTS `event_categories` (`eventId` TEXT NOT NULL, `categoryId` TEXT NOT NULL, `updatedAtEpochMs` INTEGER NOT NULL, PRIMARY KEY(`eventId`))""")
            sqlite.execSQL("""CREATE TABLE IF NOT EXISTS `event_transfers` (`eventId` TEXT NOT NULL, `decision` TEXT NOT NULL, `updatedAtEpochMs` INTEGER NOT NULL, PRIMARY KEY(`eventId`))""")
            sqlite.execSQL("""CREATE TABLE IF NOT EXISTS `event_amount_splits` (`splitId` TEXT NOT NULL, `eventId` TEXT NOT NULL, `categoryId` TEXT NOT NULL, `amountDecimal` TEXT NOT NULL, `note` TEXT NOT NULL, `position` INTEGER NOT NULL, `updatedAtEpochMs` INTEGER NOT NULL, PRIMARY KEY(`splitId`))""")
            sqlite.execSQL("""CREATE INDEX IF NOT EXISTS `index_event_amount_splits_eventId` ON `event_amount_splits` (`eventId`)""")
            sqlite.execSQL("""CREATE UNIQUE INDEX IF NOT EXISTS `index_event_amount_splits_eventId_position` ON `event_amount_splits` (`eventId`, `position`)""")
            sqlite.execSQL("""CREATE TABLE IF NOT EXISTS `event_links` (`linkId` TEXT NOT NULL, `kind` TEXT NOT NULL, `primaryEventId` TEXT NOT NULL, `secondaryEventId` TEXT NOT NULL, `createdAtEpochMs` INTEGER NOT NULL, `isFullRefund` INTEGER NOT NULL DEFAULT 0, `origin` TEXT NOT NULL DEFAULT 'UNKNOWN', PRIMARY KEY(`linkId`))""")
            sqlite.execSQL("""CREATE UNIQUE INDEX IF NOT EXISTS `index_event_links_kind_secondaryEventId` ON `event_links` (`kind`, `secondaryEventId`)""")
            sqlite.execSQL("""CREATE INDEX IF NOT EXISTS `index_event_links_primaryEventId` ON `event_links` (`primaryEventId`)""")
            sqlite.execSQL("""CREATE TABLE IF NOT EXISTS `event_validity` (`eventId` TEXT NOT NULL, `decision` TEXT NOT NULL, `reason` TEXT NOT NULL, `updatedAtEpochMs` INTEGER NOT NULL, PRIMARY KEY(`eventId`))""")
            sqlite.execSQL("""CREATE TABLE IF NOT EXISTS `ledger_accounts_v2` (`id` TEXT NOT NULL, `providerId` TEXT NOT NULL, `accountType` TEXT NOT NULL, `cardLast4` TEXT, `displayName` TEXT NOT NULL, `ownership` TEXT NOT NULL, `verifiedByUser` INTEGER NOT NULL, `stableKey` TEXT NOT NULL, `createdAtMs` INTEGER NOT NULL, `updatedAtMs` INTEGER NOT NULL, PRIMARY KEY(`id`))""")
            sqlite.execSQL("""CREATE INDEX IF NOT EXISTS `index_ledger_accounts_v2_providerId_accountType_cardLast4` ON `ledger_accounts_v2` (`providerId`, `accountType`, `cardLast4`)""")
            sqlite.execSQL("""CREATE UNIQUE INDEX IF NOT EXISTS `index_ledger_accounts_v2_stableKey` ON `ledger_accounts_v2` (`stableKey`)""")
            sqlite.execSQL("""CREATE TABLE IF NOT EXISTS `ledger_coverage_v2` (`id` TEXT NOT NULL, `accountId` TEXT NOT NULL, `dataKind` TEXT NOT NULL, `dateStart` TEXT NOT NULL, `dateEnd` TEXT NOT NULL, `certainty` TEXT NOT NULL, `sourceDocumentId` TEXT, `gapNote` TEXT, PRIMARY KEY(`id`))""")
            sqlite.execSQL("""CREATE INDEX IF NOT EXISTS `index_ledger_coverage_v2_accountId_dataKind_dateStart_dateEnd` ON `ledger_coverage_v2` (`accountId`, `dataKind`, `dateStart`, `dateEnd`)""")
            sqlite.execSQL("""CREATE TABLE IF NOT EXISTS `ledger_events_v2` (`id` TEXT NOT NULL, `kind` TEXT NOT NULL, `currency` TEXT NOT NULL, `amountMinor` INTEGER NOT NULL, `occurredDate` TEXT, `postingTruth` TEXT NOT NULL, `orderStatus` TEXT NOT NULL, `reviewState` TEXT NOT NULL, `createdAtMs` INTEGER NOT NULL, `updatedAtMs` INTEGER NOT NULL, PRIMARY KEY(`id`))""")
            sqlite.execSQL("""CREATE INDEX IF NOT EXISTS `index_ledger_events_v2_kind_occurredDate` ON `ledger_events_v2` (`kind`, `occurredDate`)""")
            sqlite.execSQL("""CREATE TABLE IF NOT EXISTS `ledger_record_allocations_v2` (`id` TEXT NOT NULL, `rawEventId` TEXT NOT NULL, `economicEventId` TEXT NOT NULL, `accountId` TEXT, `role` TEXT NOT NULL, `allocatedMinor` INTEGER NOT NULL, `origin` TEXT NOT NULL, `evidenceJson` TEXT NOT NULL, `ruleVersion` TEXT NOT NULL, `createdAtMs` INTEGER NOT NULL, PRIMARY KEY(`id`))""")
            sqlite.execSQL("""CREATE INDEX IF NOT EXISTS `index_ledger_record_allocations_v2_rawEventId` ON `ledger_record_allocations_v2` (`rawEventId`)""")
            sqlite.execSQL("""CREATE INDEX IF NOT EXISTS `index_ledger_record_allocations_v2_economicEventId` ON `ledger_record_allocations_v2` (`economicEventId`)""")
            sqlite.execSQL("""CREATE UNIQUE INDEX IF NOT EXISTS `index_ledger_record_allocations_v2_rawEventId_economicEventId_role` ON `ledger_record_allocations_v2` (`rawEventId`, `economicEventId`, `role`)""")
            sqlite.execSQL("""CREATE TABLE IF NOT EXISTS `ledger_refund_allocations_v2` (`id` TEXT NOT NULL, `refundEventId` TEXT NOT NULL, `purchaseEventId` TEXT NOT NULL, `currency` TEXT NOT NULL, `allocatedMinor` INTEGER NOT NULL, `origin` TEXT NOT NULL, `updatedAtMs` INTEGER NOT NULL, PRIMARY KEY(`id`))""")
            sqlite.execSQL("""CREATE INDEX IF NOT EXISTS `index_ledger_refund_allocations_v2_purchaseEventId` ON `ledger_refund_allocations_v2` (`purchaseEventId`)""")
            sqlite.execSQL("""CREATE UNIQUE INDEX IF NOT EXISTS `index_ledger_refund_allocations_v2_refundEventId_purchaseEventId` ON `ledger_refund_allocations_v2` (`refundEventId`, `purchaseEventId`)""")
            sqlite.execSQL("""CREATE TABLE IF NOT EXISTS `ledger_transfer_legs_v2` (`id` TEXT NOT NULL, `economicEventId` TEXT NOT NULL, `accountId` TEXT NOT NULL, `role` TEXT NOT NULL, `direction` TEXT NOT NULL, `amountMinor` INTEGER NOT NULL, `currency` TEXT NOT NULL, `rawEventId` TEXT, `coverageState` TEXT NOT NULL, `origin` TEXT NOT NULL, PRIMARY KEY(`id`))""")
            sqlite.execSQL("""CREATE INDEX IF NOT EXISTS `index_ledger_transfer_legs_v2_economicEventId` ON `ledger_transfer_legs_v2` (`economicEventId`)""")
            sqlite.execSQL("""CREATE INDEX IF NOT EXISTS `index_ledger_transfer_legs_v2_accountId` ON `ledger_transfer_legs_v2` (`accountId`)""")
            sqlite.execSQL("""CREATE TABLE IF NOT EXISTS `ledger_decisions_v2` (`id` TEXT NOT NULL, `subjectType` TEXT NOT NULL, `subjectId` TEXT NOT NULL, `decisionKey` TEXT NOT NULL, `decisionValue` TEXT NOT NULL, `origin` TEXT NOT NULL, `reasonJson` TEXT NOT NULL, `active` INTEGER NOT NULL, `supersedesId` TEXT, `createdAtMs` INTEGER NOT NULL, PRIMARY KEY(`id`))""")
            sqlite.execSQL("""CREATE INDEX IF NOT EXISTS `index_ledger_decisions_v2_subjectType_subjectId_decisionKey_active` ON `ledger_decisions_v2` (`subjectType`, `subjectId`, `decisionKey`, `active`)""")
            sqlite.execSQL("""CREATE TABLE IF NOT EXISTS `ledger_operations_v2` (`operationId` TEXT NOT NULL, `operationKind` TEXT NOT NULL, `createdAtMs` INTEGER NOT NULL, `origin` TEXT NOT NULL, `beforeJson` TEXT NOT NULL, `afterJson` TEXT NOT NULL, `ruleVersion` TEXT NOT NULL, `status` TEXT NOT NULL, PRIMARY KEY(`operationId`))""")
            sqlite.execSQL("""CREATE INDEX IF NOT EXISTS `index_ledger_operations_v2_createdAtMs` ON `ledger_operations_v2` (`createdAtMs`)""")
            sqlite.execSQL(
                "INSERT INTO normalized_events (" +
                    "eventId, providerId, accountId, nativeId, eventFingerprint, eventType, direction, " +
                    "amountDecimal, currency, occurredAtText, status, quality, rawId, documentId, " +
                    "sourceRowNumber, importAttemptId, merchant) " +
                    "VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)",
                arrayOf(
                    "evt-v10-manual", "WECHAT", "acct-v10", null, "fp-1", "PAYMENT", "OUT",
                    "32.00", "CNY", "2026-10-01 09:00:00", "支付成功", "OK", "raw-1", null,
                    null, null, "示例小馆",
                ),
            )
            sqlite.execSQL(
                "INSERT INTO normalized_events (" +
                    "eventId, providerId, accountId, nativeId, eventFingerprint, eventType, direction, " +
                    "amountDecimal, currency, occurredAtText, status, quality, rawId, documentId, " +
                    "sourceRowNumber, importAttemptId, merchant) " +
                    "VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)",
                arrayOf(
                    "evt-v10-legacy", "WECHAT", "acct-v10", null, "fp-2", "PAYMENT", "OUT",
                    "8.50", "CNY", "2026-10-02 10:00:00", "交易关闭", "OK", "raw-2", null,
                    null, null, "示例便利店",
                ),
            )
            // v9 的 event_validity 还没有 origin 列。
            sqlite.execSQL(
                "INSERT INTO event_validity VALUES " +
                    "('evt-v10-manual','INVALID','旧版一键识别',1700000000000)",
            )
            sqlite.execSQL(
                "INSERT INTO event_validity VALUES " +
                    "('evt-v10-legacy','INVALID','旧版一键识别',1700000000000)",
            )
            sqlite.version = 9
        } finally {
            sqlite.close()
        }
    }
}
