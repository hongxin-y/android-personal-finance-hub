package com.relos.personalfinance

import android.app.Application
import android.database.sqlite.SQLiteDatabase
import com.relos.personalfinance.data.CategoryOrigin
import com.relos.personalfinance.data.FinanceDatabase
import com.relos.personalfinance.data.ProviderKey
import com.relos.personalfinance.data.SelfTransferDecision
import com.relos.personalfinance.data.TransactionCategory
import com.relos.personalfinance.data.TransactionRepository
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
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
 * v3 -> v4 迁移测试（真实 SQLite / Robolectric API 34）。
 *
 * fixture 依据 `app/schemas/.../3.json` 的建表语句手写等价 v3 库（含索引与 identityHash），
 * 写入 6 条**合成**事件 + 1 条手动分类，模拟「手机上已经装过 v0.3」的升级场景：
 *
 * - 升级只新建空的 `event_transfers` 表，不预置任何决定（不会自动排除任何记录）；
 * - 既有事件的 ID、指纹、金额、方向、状态、币种、时间、来源关联、展示元数据一律不变；
 * - 手动分类保留；统计口径与升级前一致；
 * - 升级后可以正常标记/清除本人互转，并影响汇总差额；重开数据库后决定仍在。
 *
 * 这里验证的是本机 fixture，**不是**真机用户库回放。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class MigrationV3ToV4Test {
    private lateinit var context: Application
    private lateinit var databaseName: String
    private lateinit var databaseFile: File

    @Before
    fun setUp() {
        context = RuntimeEnvironment.getApplication()
        databaseName = "migration-v3-v4-${System.nanoTime()}.db"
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
    fun migrationPreservesV3DataAndStartsWithNoDecisions() = runBlocking {
        createV3Fixture()
        val db = FinanceDatabase.open(context, databaseName)
        try {
            val dao = db.dao()
            val transactions = TransactionRepository(db)

            // 1) 新表存在且为空：升级后没有任何记录被自动当成本人互转。
            assertEquals(0, dao.eventTransferCount())
            assertEquals(fixtureEvents.size, dao.eventCount())
            assertEquals(1, dao.documentCount())
            assertEquals(fixtureEvents.size, dao.rawRecordCount())

            // 2) 既有事件逐字段保留。
            val stored = dao.eventsOnce(100).associateBy { it.eventId }
            assertEquals(fixtureEvents.size, stored.size)
            fixtureEvents.forEach { expected ->
                val actual = stored.getValue(expected.eventId)
                assertEquals(expected.providerId, actual.providerId)
                assertEquals(expected.accountId, actual.accountId)
                assertEquals(expected.eventFingerprint, actual.eventFingerprint)
                assertEquals(expected.eventType, actual.eventType)
                assertEquals(expected.direction, actual.direction)
                assertEquals(expected.amountDecimal, actual.amountDecimal)
                assertEquals(expected.currency, actual.currency)
                assertEquals(expected.occurredAtText, actual.occurredAtText)
                assertEquals(expected.status, actual.status)
                assertEquals(expected.quality, actual.quality)
                assertEquals(expected.rawId, actual.rawId)
                assertEquals(DOCUMENT_ID, actual.documentId)
                assertEquals(expected.sourceRowNumber, actual.sourceRowNumber)
                assertEquals(expected.merchant, actual.merchant)
                assertEquals(expected.suggestedCategory, actual.suggestedCategory)
                assertEquals(1, actual.metadataVersion)
            }

            // 3) 手动分类保留（迁移不碰 event_categories）。
            val manual = dao.transactionsFlow(null, null, null, "", 100).first()
                .single { it.eventId == "evt-v3-health" }
            assertEquals(TransactionCategory.HEALTH.name, manual.manualCategory)
            assertEquals(TransactionCategory.HEALTH.name, manual.effectiveCategory)
            assertEquals(CategoryOrigin.MANUAL, manual.effectiveCategoryOrigin)
            // 升级后所有记录都是「未决定」。
            assertTrue(dao.transactionsFlow(null, null, null, "", 100).first().all { it.selfTransferDecision == null })

            // 4) 统计口径与升级前一致：没有任何 SELF 决定，勾选与否结果相同。
            val withoutCheckbox = transactions.observeSummary(null, null, null, "", excludeSelfTransfers = false).first()
            val withCheckbox = transactions.observeSummary(null, null, null, "", excludeSelfTransfers = true).first()
            assertEquals(withoutCheckbox, withCheckbox)
            assertEquals(fixtureEvents.size, withoutCheckbox.matchingCount)
            assertEquals(5, withoutCheckbox.includedCount)
            assertEquals(0, withoutCheckbox.excludedSelfTransferCount)
            assertEquals(1, withoutCheckbox.excludedUncertainCount)
            val cny = withoutCheckbox.currencies.single()
            assertEquals("CNY", cny.currency)
            assertEquals("5000.00", cny.incomeDecimal)
            // 100.00 + 32.00 + 66.00 + 15.00（含招行「未知」那笔的显式例外）
            assertEquals("213.00", cny.expenseDecimal)
            assertEquals(5, cny.includedCount)

            // 5) 升级后标记生效：只有手动确认的那笔被排除，差额精确。
            transactions.setSelfTransfer("evt-v3-self-hint", SelfTransferDecision.SELF)
            val excluded = transactions.observeSummary(null, null, null, "", excludeSelfTransfers = true).first()
            assertEquals(6, excluded.matchingCount)
            assertEquals(4, excluded.includedCount)
            assertEquals(1, excluded.excludedSelfTransferCount)
            assertEquals(1, excluded.excludedUncertainCount)
            assertEquals("113.00", excluded.currencies.single().expenseDecimal)
            // 列表不受勾选影响，仍然 6 条。
            assertEquals(6, dao.transactionsFlow(null, null, null, "", 100).first().size)
        } finally {
            db.close()
        }

        // 6) 重开数据库：决定与全部 v3 数据仍在。
        val reopened = FinanceDatabase.open(context, databaseName)
        try {
            val dao = reopened.dao()
            assertEquals(1, dao.eventTransferCount())
            assertEquals(SelfTransferDecision.SELF.name, dao.eventTransfer("evt-v3-self-hint")!!.decision)
            assertEquals(fixtureEvents.size, dao.eventCount())
            val manual = dao.transactionsFlow(null, null, null, "", 100).first()
                .single { it.eventId == "evt-v3-health" }
            assertEquals(TransactionCategory.HEALTH.name, manual.manualCategory)
            assertEquals(CategoryOrigin.MANUAL, manual.effectiveCategoryOrigin)
            // 清除决定后回到「未决定」。
            TransactionRepository(reopened).setSelfTransfer("evt-v3-self-hint", null)
            assertNull(dao.transactionsFlow(null, null, null, "", 100).first()
                .single { it.eventId == "evt-v3-self-hint" }.selfTransferDecision)
            assertEquals(0, dao.eventTransferCount())
        } finally {
            reopened.close()
        }
    }

    // --------------------------------------------------------------- fixture

    private class FixtureEvent(
        val eventId: String,
        val eventFingerprint: String,
        val eventType: String,
        val direction: String,
        val amountDecimal: String,
        val currency: String,
        val occurredAtText: String,
        val status: String,
        val quality: String,
        val rawId: String,
        val sourceRowNumber: Int,
        val merchant: String,
        val suggestedCategory: String,
        val providerId: String = ProviderKey.WECHAT.name,
        val accountId: String = ACCOUNT_ID,
    )

    /**
     * 6 条合成 v3 事件：
     * 1) 本人账户线索的转账（迁移后**不得**自动标记）、2) 普通消费、3) 收入、
     * 4) 支付失败、5) 招行无状态「未知」、6) 已手动分类为医疗。
     */
    private val fixtureEvents = listOf(
        FixtureEvent(
            eventId = "evt-v3-self-hint",
            eventFingerprint = "R2|WECHAT|$ACCOUNT_ID|$SHA|1",
            eventType = "TRANSFER",
            direction = "OUT",
            amountDecimal = "100.00",
            currency = "CNY",
            occurredAtText = "2026-10-01 09:00:00",
            status = "转账成功",
            quality = "AUTHORITATIVE_UNRECONCILED",
            rawId = "$DOCUMENT_ID-row-1",
            sourceRowNumber = 1,
            merchant = "本人账户 示例用户",
            suggestedCategory = TransactionCategory.TRANSFER.name,
        ),
        FixtureEvent(
            eventId = "evt-v3-food",
            eventFingerprint = "R2|WECHAT|$ACCOUNT_ID|$SHA|2",
            eventType = "TRANSACTION",
            direction = "OUT",
            amountDecimal = "32.00",
            currency = "CNY",
            occurredAtText = "2026-10-02 12:00:00",
            status = "支付成功",
            quality = "AUTHORITATIVE_UNRECONCILED",
            rawId = "$DOCUMENT_ID-row-2",
            sourceRowNumber = 2,
            merchant = "示例面馆",
            suggestedCategory = TransactionCategory.FOOD.name,
        ),
        FixtureEvent(
            eventId = "evt-v3-income",
            eventFingerprint = "R2|WECHAT|$ACCOUNT_ID|$SHA|3",
            eventType = "TRANSFER",
            direction = "IN",
            amountDecimal = "5000.00",
            currency = "CNY",
            occurredAtText = "2026-10-03 18:00:00",
            status = "已收钱",
            quality = "AUTHORITATIVE_UNRECONCILED",
            rawId = "$DOCUMENT_ID-row-3",
            sourceRowNumber = 3,
            merchant = "示例公司",
            suggestedCategory = TransactionCategory.INCOME.name,
        ),
        FixtureEvent(
            eventId = "evt-v3-failed",
            eventFingerprint = "R2|WECHAT|$ACCOUNT_ID|$SHA|4",
            eventType = "TRANSACTION",
            direction = "OUT",
            amountDecimal = "20.00",
            currency = "CNY",
            occurredAtText = "2026-10-04 12:00:00",
            status = "支付失败",
            quality = "AUTHORITATIVE_UNRECONCILED",
            rawId = "$DOCUMENT_ID-row-4",
            sourceRowNumber = 4,
            merchant = "示例商户丙",
            suggestedCategory = TransactionCategory.UNCATEGORIZED.name,
        ),
        FixtureEvent(
            eventId = "evt-v3-cmb",
            eventFingerprint = "R2|CMB|default-cmb|$SHA|5",
            eventType = "TRANSACTION",
            direction = "OUT",
            amountDecimal = "66.00",
            currency = "CNY",
            occurredAtText = "2026-10-05 09:00:00",
            status = "未知",
            quality = "AUTHORITATIVE_UNRECONCILED",
            rawId = "$DOCUMENT_ID-row-5",
            sourceRowNumber = 5,
            merchant = "示例银行扣款",
            suggestedCategory = TransactionCategory.UNCATEGORIZED.name,
            providerId = ProviderKey.CMB.name,
            accountId = "default-cmb",
        ),
        FixtureEvent(
            eventId = "evt-v3-health",
            eventFingerprint = "R2|WECHAT|$ACCOUNT_ID|$SHA|6",
            eventType = "TRANSACTION",
            direction = "OUT",
            amountDecimal = "15.00",
            currency = "CNY",
            occurredAtText = "2026-10-06 10:00:00",
            status = "支付成功",
            quality = "AUTHORITATIVE_UNRECONCILED",
            rawId = "$DOCUMENT_ID-row-6",
            sourceRowNumber = 6,
            merchant = "示例药房",
            suggestedCategory = TransactionCategory.HEALTH.name,
        ),
    )

    /** 建一个真正的 v3 库：v3 建表语句 + 索引 + room_master_table identityHash。 */
    private fun createV3Fixture() {
        val database = SQLiteDatabase.openOrCreateDatabase(databaseFile, null)
        try {
            createV3Tables(database)
            database.execSQL("INSERT INTO `providers` VALUES ('WECHAT', '微信支付', 'FILE_IMPORT')")
            database.execSQL("INSERT INTO `providers` VALUES ('CMB', '招商银行', 'FILE_IMPORT')")
            database.execSQL("INSERT INTO `accounts` VALUES ('$ACCOUNT_ID', 'WECHAT', NULL, 'CNY')")
            database.execSQL("INSERT INTO `accounts` VALUES ('default-cmb', 'CMB', NULL, 'CNY')")
            database.execSQL(
                "INSERT INTO `source_documents` VALUES ('$DOCUMENT_ID', 'WECHAT', '$ACCOUNT_ID', " +
                    "'wechat_v3_6.csv', 'csv', '$SHA', '/tmp/wechat_v3_6.csv', 1700000000000, NULL, " +
                    "'AUTHORITATIVE_UNRECONCILED')",
            )
            fixtureEvents.forEach { event ->
                database.execSQL(
                    "INSERT INTO `raw_records` VALUES ('${event.rawId}', '$DOCUMENT_ID', " +
                        "${event.sourceRowNumber}, NULL, 'raw payload', 'PARSED', 2)",
                )
                database.execSQL(
                    "INSERT INTO `normalized_events` (`eventId`, `providerId`, `accountId`, `nativeId`, " +
                        "`eventFingerprint`, `eventType`, `direction`, `amountDecimal`, `currency`, " +
                        "`occurredAtText`, `status`, `quality`, `rawId`, `documentId`, `sourceRowNumber`, " +
                        "`importAttemptId`, `merchant`, `product`, `note`, `paymentMethod`, " +
                        "`transactionType`, `sourceCategory`, `suggestedCategory`, `categoryOrigin`, " +
                        "`metadataVersion`) VALUES (" +
                        "'${event.eventId}', '${event.providerId}', '${event.accountId}', NULL, " +
                        "'${event.eventFingerprint}', '${event.eventType}', '${event.direction}', " +
                        "'${event.amountDecimal}', '${event.currency}', '${event.occurredAtText}', " +
                        "'${event.status}', '${event.quality}', '${event.rawId}', '$DOCUMENT_ID', " +
                        "${event.sourceRowNumber}, NULL, '${event.merchant}', '', '', '零钱', '', '', " +
                        "'${event.suggestedCategory}', 'RULE', 1)",
                )
            }
            // v3 已存在的手动分类（用户选择必须保留）。
            database.execSQL(
                "INSERT INTO `event_categories` VALUES ('evt-v3-health', " +
                    "'${TransactionCategory.HEALTH.name}', 1700000005000)",
            )
            database.execSQL(
                "CREATE TABLE IF NOT EXISTS room_master_table (id INTEGER PRIMARY KEY, identity_hash TEXT)",
            )
            database.execSQL(
                "INSERT OR REPLACE INTO room_master_table (id, identity_hash) VALUES(42, '$V3_IDENTITY_HASH')",
            )
            database.version = 3
        } finally {
            database.close()
        }
    }

    /** 依据 `3.json` 生成的 v3 建表语句（含索引）。 */
    private fun createV3Tables(db: SQLiteDatabase) {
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
    }

    private companion object {
        const val ACCOUNT_ID = "default-wechat"
        const val DOCUMENT_ID = "doc-v3-001"
        const val SHA = "b1946ac92492d2347c6235b4d2611184"

        /** v0.3 导出 schema（3.json）里的 identityHash：fixture 必须是真正的 v3 库。 */
        const val V3_IDENTITY_HASH = "e9716ac2b46dff42b19f16457897e1ba"
    }
}
