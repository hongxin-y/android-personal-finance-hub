package com.relos.personalfinance

import android.app.Application
import android.database.sqlite.SQLiteDatabase
import com.relos.personalfinance.data.DeterminationOrigin
import com.relos.personalfinance.data.FinanceDatabase
import com.relos.personalfinance.data.HiddenVisibility
import com.relos.personalfinance.data.InvalidTransactionDecision
import com.relos.personalfinance.data.RefundVisibility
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
 * v11 -> v12 迁移测试（规格 v0.15「列表可见性」）。
 *
 * 按**导出的 v11 schema** 建真实 SQLite 文件（v9 全表 + v10 的 `origin`/重复来源表 + v11 的
 * `ruleVersion`），再让 Room 走真实的 [com.relos.personalfinance.data.MIGRATION_11_12]，验证：
 * 1. 旧库一行不丢，决定/关联/分类原样保留；
 * 2. 升级后**没有任何交易被隐藏**（默认保持旧版列表行为，不能升级后突然少记录）；
 * 3. 新表能正常写入与回读，列表三态（全部 / 排除 / 只看）与统计口径互不影响。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class MigrationV11ToV12Test {
    private lateinit var context: Application
    private lateinit var databaseName: String
    private lateinit var databaseFile: File

    @Before
    fun setUp() {
        context = RuntimeEnvironment.getApplication()
        databaseName = "migration-v11-${System.nanoTime()}.db"
        databaseFile = context.getDatabasePath(databaseName)
        databaseFile.parentFile?.mkdirs()
    }

    @After
    fun tearDown() {
        context.deleteDatabase(databaseName)
    }

    @Test
    fun upgradeKeepsEverythingVisibleAndAddsTheFlagTable() = runBlocking {
        createV11Database()

        val db = FinanceDatabase.open(context, databaseName)
        try {
            val dao = db.dao()
            assertEquals("历史事件不能被迁移丢掉", 3, dao.eventCount())

            // 升级默认：一条都不隐藏 —— 否则用户升级后会发现记录凭空消失。
            assertTrue("迁移后不能有任何交易被隐藏", dao.hiddenEventIds().isEmpty())
            assertEquals(0, dao.hiddenEventCountFlow().first())
            assertNull(dao.eventDisplayFlag("evt-v11-hide"))

            // 旧决定原样保留（升级不动任何账务语义）。
            val validity = dao.eventValidity("evt-v11-hide")
            assertNotNull(validity)
            assertEquals(InvalidTransactionDecision.VALID.name, validity!!.decision)
            assertEquals(DeterminationOrigin.MANUAL.name, validity.origin)

            // 迁移后能正常隐藏 / 恢复，并且只影响列表。
            val repository = TransactionRepository(db)
            assertEquals(false, repository.setHidden("evt-v11-hide", true))
            assertTrue(dao.hiddenEventIds().contains("evt-v11-hide"))

            val defaultList = list(db, HiddenVisibility.HIDE_HIDDEN)
            assertEquals("默认列表不再显示被隐藏的那笔", 2, defaultList.size)
            assertTrue(defaultList.none { it.eventId == "evt-v11-hide" })

            val allList = list(db, HiddenVisibility.SHOW_ALL)
            assertEquals(3, allList.size)

            val onlyHidden = list(db, HiddenVisibility.ONLY_HIDDEN)
            assertEquals(1, onlyHidden.size)
            assertEquals("evt-v11-hide", onlyHidden.single().eventId)

            assertEquals("统计口径不受隐藏影响", 3, summaryCount(db))
            assertEquals("有效性没被隐藏改写", InvalidTransactionDecision.VALID.name, dao.eventValidity("evt-v11-hide")!!.decision)

            assertTrue("恢复显示要返回隐藏前状态", repository.setHidden("evt-v11-hide", false))
            assertTrue("恢复后不再隐藏", dao.hiddenEventIds().isEmpty())
        } finally {
            db.close()
        }
    }

    private suspend fun list(db: FinanceDatabase, visibility: HiddenVisibility) = db.dao().reconciledTransactionsFlow(
        null, null, null, "", 200, null, null, null, null,
        false, false, RefundVisibility.RAW_ALL.sqlMode, "TIME_DESC",
        0, visibility.sqlMode, "",
    ).first()

    private suspend fun summaryCount(db: FinanceDatabase) = db.dao().reconciledSummaryRowsFlow(
        null, null, null, "", null, null, null, null, false, false,
        RefundVisibility.RAW_ALL.sqlMode, 0,
    ).first().size

    /** 按导出的 v11 schema 建表（v9 + v10 origin/重复来源表 + v11 ruleVersion），再走真实迁移。 */
    private fun createV11Database() {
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
            // v10：三张决定表多了 origin；v11：又多了 ruleVersion。
            sqlite.execSQL("""CREATE TABLE IF NOT EXISTS `event_categories` (`eventId` TEXT NOT NULL, `categoryId` TEXT NOT NULL, `updatedAtEpochMs` INTEGER NOT NULL, `origin` TEXT NOT NULL DEFAULT 'LEGACY_UNKNOWN', `ruleVersion` TEXT NOT NULL DEFAULT '', PRIMARY KEY(`eventId`))""")
            sqlite.execSQL("""CREATE TABLE IF NOT EXISTS `event_transfers` (`eventId` TEXT NOT NULL, `decision` TEXT NOT NULL, `updatedAtEpochMs` INTEGER NOT NULL, `origin` TEXT NOT NULL DEFAULT 'LEGACY_UNKNOWN', `ruleVersion` TEXT NOT NULL DEFAULT '', PRIMARY KEY(`eventId`))""")
            sqlite.execSQL("""CREATE TABLE IF NOT EXISTS `event_amount_splits` (`splitId` TEXT NOT NULL, `eventId` TEXT NOT NULL, `categoryId` TEXT NOT NULL, `amountDecimal` TEXT NOT NULL, `note` TEXT NOT NULL, `position` INTEGER NOT NULL, `updatedAtEpochMs` INTEGER NOT NULL, PRIMARY KEY(`splitId`))""")
            sqlite.execSQL("""CREATE INDEX IF NOT EXISTS `index_event_amount_splits_eventId` ON `event_amount_splits` (`eventId`)""")
            sqlite.execSQL("""CREATE UNIQUE INDEX IF NOT EXISTS `index_event_amount_splits_eventId_position` ON `event_amount_splits` (`eventId`, `position`)""")
            sqlite.execSQL("""CREATE TABLE IF NOT EXISTS `event_links` (`linkId` TEXT NOT NULL, `kind` TEXT NOT NULL, `primaryEventId` TEXT NOT NULL, `secondaryEventId` TEXT NOT NULL, `createdAtEpochMs` INTEGER NOT NULL, `isFullRefund` INTEGER NOT NULL DEFAULT 0, `origin` TEXT NOT NULL DEFAULT 'UNKNOWN', PRIMARY KEY(`linkId`))""")
            sqlite.execSQL("""CREATE UNIQUE INDEX IF NOT EXISTS `index_event_links_kind_secondaryEventId` ON `event_links` (`kind`, `secondaryEventId`)""")
            sqlite.execSQL("""CREATE INDEX IF NOT EXISTS `index_event_links_primaryEventId` ON `event_links` (`primaryEventId`)""")
            sqlite.execSQL("""CREATE TABLE IF NOT EXISTS `event_validity` (`eventId` TEXT NOT NULL, `decision` TEXT NOT NULL, `reason` TEXT NOT NULL, `updatedAtEpochMs` INTEGER NOT NULL, `origin` TEXT NOT NULL DEFAULT 'LEGACY_UNKNOWN', `ruleVersion` TEXT NOT NULL DEFAULT '', PRIMARY KEY(`eventId`))""")
            sqlite.execSQL("""CREATE TABLE IF NOT EXISTS `duplicate_source_decisions` (`decisionId` TEXT NOT NULL, `canonicalEventId` TEXT NOT NULL, `duplicateEventId` TEXT NOT NULL, `reason` TEXT NOT NULL DEFAULT '', `origin` TEXT NOT NULL, `createdAtEpochMs` INTEGER NOT NULL, PRIMARY KEY(`decisionId`))""")
            sqlite.execSQL("""CREATE UNIQUE INDEX IF NOT EXISTS `index_duplicate_source_decisions_duplicateEventId` ON `duplicate_source_decisions` (`duplicateEventId`)""")
            sqlite.execSQL("""CREATE INDEX IF NOT EXISTS `index_duplicate_source_decisions_canonicalEventId` ON `duplicate_source_decisions` (`canonicalEventId`)""")
            sqlite.execSQL("""CREATE TABLE IF NOT EXISTS `historical_reanalysis_runs` (`runId` TEXT NOT NULL, `operationId` TEXT NOT NULL, `status` TEXT NOT NULL, `planFingerprint` TEXT NOT NULL, `planJson` TEXT NOT NULL, `undoJson` TEXT NOT NULL, `createdAtEpochMs` INTEGER NOT NULL, `updatedAtEpochMs` INTEGER NOT NULL, PRIMARY KEY(`runId`))""")
            sqlite.execSQL("""CREATE UNIQUE INDEX IF NOT EXISTS `index_historical_reanalysis_runs_operationId` ON `historical_reanalysis_runs` (`operationId`)""")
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
            insertEvent(sqlite, "evt-v11-hide", "fp-v11-1", "31671.23", "2026-08-25 10:00:00", "预约还款")
            insertEvent(sqlite, "evt-v11-grocery", "fp-v11-2", "100.00", "2026-08-26 10:00:00", "示例超市")
            insertEvent(sqlite, "evt-v11-other", "fp-v11-3", "60.00", "2026-08-27 10:00:00", "示例商店")
            sqlite.execSQL(
                "INSERT INTO event_validity (eventId, decision, reason, updatedAtEpochMs, origin, ruleVersion) " +
                    "VALUES ('evt-v11-hide','VALID','用户确认有效',1700000000000,'MANUAL','')",
            )
            sqlite.version = 11
        } finally {
            sqlite.close()
        }
    }

    private fun insertEvent(sqlite: SQLiteDatabase, id: String, fingerprint: String, amount: String, occurredAt: String, merchant: String) {
        sqlite.execSQL(
            "INSERT INTO normalized_events (" +
                "eventId, providerId, accountId, nativeId, eventFingerprint, eventType, direction, " +
                "amountDecimal, currency, occurredAtText, status, quality, rawId, documentId, " +
                "sourceRowNumber, importAttemptId, merchant) " +
                "VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)",
            arrayOf(
                id, "CMB", "acct-v11", null, fingerprint, "PAYMENT", "OUT",
                amount, "CNY", occurredAt, "交易成功", "OK", "raw-$id", null,
                null, null, merchant,
            ),
        )
    }
}
