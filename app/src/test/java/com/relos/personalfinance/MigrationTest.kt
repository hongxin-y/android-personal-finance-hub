package com.relos.personalfinance

import android.app.Application
import android.database.sqlite.SQLiteDatabase
import com.relos.personalfinance.data.DataQuality
import com.relos.personalfinance.data.FinanceDatabase
import com.relos.personalfinance.data.ImportStatus
import com.relos.personalfinance.data.ProviderKey
import com.relos.personalfinance.data.SourceDocumentEntity
import com.relos.personalfinance.importer.ConfirmOutcome
import com.relos.personalfinance.importer.ImportRepository
import com.relos.personalfinance.importer.PrepareOutcome
import com.relos.personalfinance.importer.StatementInput
import com.relos.personalfinance.importer.StatementParser
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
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
 * v1 -> v2 迁移测试（真实 SQLite，非 mock）。
 *
 * v1 没有导出 schema（`exportSchema = false`），因此这里按 v1 实体定义手写等价的建表语句
 * 并写入真实行，再让 Room v2 走 [com.relos.personalfinance.data.MIGRATION_1_2]。
 * Room 在迁移后校验 v2 表结构；该 fixture 依据 v1 源码构造，尚非真机旧库回放。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class MigrationTest {
    private lateinit var context: Application
    private lateinit var databaseName: String
    private lateinit var databaseFile: File
    private lateinit var sourceDirectory: File
    private var now = 1_700_000_000_000L

    private val legacyCsv = "交易日期,摘要,交易对方,借方金额,贷方金额,流水号\n" +
        "2026-09-01,消费,示例商户A,12.50,,LEGACY-1\n" +
        "2026-09-02,消费,示例咖啡,8.80,,\n"

    @Before
    fun setUp() {
        context = RuntimeEnvironment.getApplication()
        databaseName = "migration-${System.nanoTime()}.db"
        databaseFile = context.getDatabasePath(databaseName)
        databaseFile.parentFile?.mkdirs()
        sourceDirectory = File(context.cacheDir, "migration-source-${System.nanoTime()}").apply { mkdirs() }
    }

    @After
    fun tearDown() {
        context.deleteDatabase(databaseName)
        sourceDirectory.deleteRecursively()
    }

    @Test
    fun migrationPreservesLegacyRowsAndKeepsNativeIdIdempotent() = runBlocking {
        val legacyBytes = legacyCsv.toByteArray()
        val legacySha = StatementParser.sha256(legacyBytes)
        createLegacyV1Database(legacySha)

        val db = FinanceDatabase.open(context, databaseName)
        try {
            val dao = db.dao()
            // 旧数据全部保留：ID、哈希、指纹原样不动。
            assertEquals(2, dao.eventCount())
            assertEquals(1, dao.documentCount())
            assertEquals(2, dao.rawRecordCount())
            val legacyDocument = dao.documentById("doc-legacy")!!
            assertEquals(legacySha, legacyDocument.sha256)
            assertEquals("cmb_legacy.csv", legacyDocument.fileName)
            val legacyNative = dao.eventsOnce(10).first { it.eventId == "evt-legacy-native" }
            assertEquals("N|CMB|default-cmb|LEGACY-1", legacyNative.eventFingerprint)
            assertEquals("LEGACY-1", legacyNative.nativeId)
            // 迁移用 raw_records 把来源补回到旧事件上，旧 ID 不变。
            assertEquals("doc-legacy", legacyNative.documentId)
            assertEquals(2, legacyNative.sourceRowNumber)
            val legacyUnnumbered = dao.eventsOnce(10).first { it.eventId == "evt-legacy-unnumbered-0" }
            assertEquals("R|CMB|default-cmb|$legacySha|3", legacyUnnumbered.eventFingerprint)
            assertEquals(3, legacyUnnumbered.sourceRowNumber)
            // 新表可用且为空。
            assertEquals(0, dao.attemptCount())

            // 唯一键已改为 (providerId, accountId, sha256)。
            val sameAccount = dao.insertDocument(
                SourceDocumentEntity(
                    documentId = "doc-duplicate",
                    providerId = "CMB",
                    accountId = "default-cmb",
                    fileName = "again.csv",
                    format = "csv",
                    sha256 = legacySha,
                    localPath = "/tmp/again.csv",
                    importedAtEpochMs = now,
                ),
            )
            assertEquals(-1L, sameAccount)
            val otherProvider = dao.insertDocument(
                SourceDocumentEntity(
                    documentId = "doc-other-provider",
                    providerId = "ALIPAY",
                    accountId = "default-alipay",
                    fileName = "same-bytes.csv",
                    format = "csv",
                    sha256 = legacySha,
                    localPath = "/tmp/same.csv",
                    importedAtEpochMs = now,
                ),
            )
            assertNotEquals(-1L, otherProvider)
            assertEquals(2, dao.documentCount())

            // 升级后重新导入同一份文件：v1 事件必须仍然幂等。
            val repository = ImportRepository(db, sourceDirectory) { now }
            val preview = (repository.prepare(
                ProviderKey.CMB,
                StatementInput("cmb_legacy.csv", legacyBytes),
            ) as PrepareOutcome.Ready).preview
            assertEquals(2, preview.duplicateExistingCount)
            val committed = repository.confirm(preview.attemptId) as ConfirmOutcome.Committed
            assertEquals(0, committed.insertedEvents)
            assertEquals(2, committed.skippedExisting)
            assertEquals(2, dao.eventCount())
            // 旧源文档 ID 保持不变，不会因为升级产生新文档。
            assertEquals("doc-legacy", committed.documentId)
            assertEquals("doc-legacy", dao.documentBySha("CMB", "default-cmb", legacySha)?.documentId)
            assertEquals(ImportStatus.COMPLETED.name, dao.attempt(preview.attemptId)!!.status)
        } finally {
            db.close()
        }
    }

    @Test
    fun migrationKeepsVariantOfLegacyNativeIdAsNeedsReview() = runBlocking {
        val legacyBytes = legacyCsv.toByteArray()
        val legacySha = StatementParser.sha256(legacyBytes)
        createLegacyV1Database(legacySha)

        val db = FinanceDatabase.open(context, databaseName)
        try {
            val dao = db.dao()
            // 同一订单号但金额不同：必须新增一条候选，并把旧事件也标记为待复核。
            val variantCsv = "交易日期,摘要,交易对方,借方金额,贷方金额,流水号\n" +
                "2026-09-01,消费,示例商户A,13.50,,LEGACY-1\n"
            val repository = ImportRepository(db, sourceDirectory) { now }
            val preview = (repository.prepare(
                ProviderKey.CMB,
                StatementInput("cmb_variant.csv", variantCsv.toByteArray()),
            ) as PrepareOutcome.Ready).preview
            val committed = repository.confirm(preview.attemptId) as ConfirmOutcome.Committed

            assertEquals(1, committed.insertedEvents)
            assertEquals(1, committed.needsReviewEvents)
            assertEquals(3, dao.eventCount())
            val legacyNative = dao.eventsOnce(10).first { it.eventId == "evt-legacy-native" }
            assertEquals(DataQuality.NEEDS_REVIEW.name, legacyNative.quality)
            val variant = dao.eventsOnce(10).first { it.amountDecimal == "13.50" }
            assertEquals(DataQuality.NEEDS_REVIEW.name, variant.quality)
            assertEquals("LEGACY-1", variant.nativeId)
            assertNotNull(variant.documentId)
        } finally {
            db.close()
        }
    }

    /**
     * v0.1 的行号是「去掉空行后的序号」，v0.2 改为真实物理行号。
     * 含空行的无订单号文件升级后重导时指纹会漂移，必须靠语义元组多重集匹配保持幂等，
     * 且不能把两笔同金额交易合并成一笔。
     */
    @Test
    fun legacyUnnumberedRowsWithBlankLinesStayIdempotent() = runBlocking {
        val legacyBytes = (
            "交易日期,摘要,交易对方,借方金额,贷方金额,流水号\n" +
                "\n" +
                "2026-09-01,消费,示例商户A,12.50,,\n" +
                "2026-09-01,消费,示例商户A,12.50,,\n"
            ).toByteArray()
        val legacySha = StatementParser.sha256(legacyBytes)
        // v1 的 sourceRowNumber：空行被过滤后，两条数据行是第 2、3 行（v2 物理行号是 3、4）。
        createLegacyV1Database(
            legacySha = legacySha,
            includeNative = false,
            unnumberedRows = listOf(
                LegacyRow(rowIndex = 2, amount = "12.50", occurredAt = "2026-09-01"),
                LegacyRow(rowIndex = 3, amount = "12.50", occurredAt = "2026-09-01"),
            ),
        )

        val db = FinanceDatabase.open(context, databaseName)
        try {
            val dao = db.dao()
            assertEquals(2, dao.eventCount())
            // 物理行号下两条数据的指纹是 |3 和 |4，与旧指纹 |2 / |3 不同。
            val repository = ImportRepository(db, sourceDirectory) { now }
            val preview = (repository.prepare(
                ProviderKey.CMB,
                StatementInput("cmb_blank_lines.csv", legacyBytes),
            ) as PrepareOutcome.Ready).preview
            assertEquals(2, preview.duplicateExistingCount)

            val committed = repository.confirm(preview.attemptId) as ConfirmOutcome.Committed
            assertEquals("升级后重导不能新增事件", 0, committed.insertedEvents)
            assertEquals(2, committed.skippedExisting)
            assertEquals(2, dao.eventCount())
            // 两笔同金额交易仍然各算一笔，没有被合并。
            assertEquals(2, dao.eventsOnce(10).count { it.amountDecimal == "12.50" })

            // 再来一次，仍然幂等。
            val again = (repository.prepare(
                ProviderKey.CMB,
                StatementInput("cmb_blank_lines.csv", legacyBytes),
            ) as PrepareOutcome.Ready).preview
            val recommitted = repository.confirm(again.attemptId) as ConfirmOutcome.Committed
            assertEquals(0, recommitted.insertedEvents)
            assertEquals(2, dao.eventCount())
        } finally {
            db.close()
        }
    }

    /**
     * 旧事件必须按「语义元组多重集」逐条消费：
     * 旧库只有 1 条同金额记录、文件里有 2 条时，只能跳过 1 条、新增 1 条，不能整类跳过。
     */
    @Test
    fun legacyMultisetMatchingPreservesRowMultiplicity() = runBlocking {
        val legacyBytes = (
            "交易日期,摘要,交易对方,借方金额,贷方金额,流水号\n" +
                "\n" +
                "2026-09-01,消费,示例商户A,12.50,,\n" +
                "2026-09-01,消费,示例商户A,12.50,,\n"
            ).toByteArray()
        val legacySha = StatementParser.sha256(legacyBytes)
        createLegacyV1Database(
            legacySha = legacySha,
            includeNative = false,
            unnumberedRows = listOf(LegacyRow(rowIndex = 2, amount = "12.50", occurredAt = "2026-09-01")),
        )

        val db = FinanceDatabase.open(context, databaseName)
        try {
            val dao = db.dao()
            assertEquals(1, dao.eventCount())
            val repository = ImportRepository(db, sourceDirectory) { now }
            val preview = (repository.prepare(
                ProviderKey.CMB,
                StatementInput("cmb_blank_lines.csv", legacyBytes),
            ) as PrepareOutcome.Ready).preview
            assertEquals(1, preview.duplicateExistingCount)

            val committed = repository.confirm(preview.attemptId) as ConfirmOutcome.Committed
            assertEquals(1, committed.insertedEvents)
            assertEquals(1, committed.skippedExisting)
            assertEquals(2, dao.eventCount())
        } finally {
            db.close()
        }
    }

    @Test
    fun legacyShiftedRowsWithDifferentAmountsDoNotConsumeEachOther() = runBlocking {
        val bytes = (
            "交易日期,摘要,交易对方,借方金额,贷方金额,流水号\n\n" +
                "2026-09-01,消费,示例商户A,12.50,,\n" +
                "2026-09-02,消费,示例商户B,8.80,,\n"
            ).toByteArray()
        createLegacyV1Database(
            StatementParser.sha256(bytes),
            includeNative = false,
            unnumberedRows = listOf(LegacyRow(2, "12.50", "2026-09-01"), LegacyRow(3, "8.80", "2026-09-02")),
        )
        val db = FinanceDatabase.open(context, databaseName)
        try {
            val repository = ImportRepository(db, sourceDirectory) { now }
            val preview = (repository.prepare(ProviderKey.CMB, StatementInput("shifted.csv", bytes)) as PrepareOutcome.Ready).preview
            assertEquals("新物理行3不能误消费旧逻辑行3的另一笔交易", 2, preview.duplicateExistingCount)
            val result = repository.confirm(preview.attemptId) as ConfirmOutcome.Committed
            assertEquals(0, result.insertedEvents)
            assertEquals(2, db.dao().eventCount())
            val rows = db.dao().rawRecordsOf("doc-legacy")
            assertEquals(2, rows.count { it.parserVersion == 1 })
            val physicalRows = rows.filter { it.parserVersion == 2 }.associateBy { it.rowIndex }
            assertEquals(setOf(3, 4), physicalRows.keys)
            assertTrue(physicalRows.getValue(3).rawPayload.contains("12.50"))
            assertTrue(physicalRows.getValue(4).rawPayload.contains("8.80"))
        } finally {
            db.close()
        }
    }

    @Test
    fun recoveredRowDoesNotCollideWithLegacyFingerprintOrProvenance() = runBlocking {
        val bytes = (
            "交易日期,摘要,交易对方,借方金额,贷方金额,流水号\n\n" +
                "2026-09-01,消费,示例商户A,12.50,,\n" +
                "2026-09-02,消费,示例商户B,8.80,,\n"
            ).toByteArray()
        createLegacyV1Database(
            StatementParser.sha256(bytes),
            includeNative = false,
            unnumberedRows = listOf(LegacyRow(3, "8.80", "2026-09-02")),
        )
        val db = FinanceDatabase.open(context, databaseName)
        try {
            val repository = ImportRepository(db, sourceDirectory) { now }
            val preview = (repository.prepare(ProviderKey.CMB, StatementInput("recover.csv", bytes)) as PrepareOutcome.Ready).preview
            assertEquals(1, preview.duplicateExistingCount)
            val result = repository.confirm(preview.attemptId) as ConfirmOutcome.Committed
            assertEquals(1, result.insertedEvents)
            val events = db.dao().eventsOnce(10)
            assertEquals(2, events.size)
            val newEvent = events.first { it.amountDecimal == "12.50" }
            assertTrue(newEvent.eventFingerprint.startsWith("R2|"))
            val raw = db.dao().rawRecordsOf("doc-legacy").first { it.rawId == newEvent.rawId }
            assertEquals(2, raw.parserVersion)
            assertEquals(3, raw.rowIndex)
            assertTrue(raw.rawPayload.contains("12.50"))
            val again = (repository.prepare(ProviderKey.CMB, StatementInput("recover.csv", bytes)) as PrepareOutcome.Ready).preview
            assertEquals(2, again.duplicateExistingCount)
            assertEquals(0, (repository.confirm(again.attemptId) as ConfirmOutcome.Committed).insertedEvents)
        } finally {
            db.close()
        }
    }

    private data class LegacyRow(val rowIndex: Int, val amount: String, val occurredAt: String)

    /**
     * 按 v1 实体定义手写等价 DDL 与数据行，并设置 user_version = 1。
     * 不写 room_master_table：Room 会把它当作「v1 老库」并执行 1->2 迁移。
     */
    private fun createLegacyV1Database(
        legacySha: String,
        unnumberedRows: List<LegacyRow> = listOf(LegacyRow(3, "8.80", "2026-09-02")),
        includeNative: Boolean = true,
    ) {
        val database = SQLiteDatabase.openOrCreateDatabase(databaseFile, null)
        try {
            createLegacyTables(database)
            database.execSQL("INSERT INTO `providers` VALUES ('CMB', '招商银行', 'FILE_IMPORT')")
            database.execSQL("INSERT INTO `accounts` VALUES ('default-cmb', 'CMB', NULL, 'CNY')")
            database.execSQL(
                "INSERT INTO `source_documents` VALUES ('doc-legacy', 'CMB', 'default-cmb', 'cmb_legacy.csv', " +
                    "'csv', '$legacySha', '/legacy/cmb_legacy.csv', 1700000000000, NULL, " +
                    "'AUTHORITATIVE_UNRECONCILED')",
            )
            if (includeNative) {
                database.execSQL(
                    "INSERT INTO `raw_records` VALUES ('doc-legacy-row-2', 'doc-legacy', 2, 'LEGACY-1', " +
                        "'2026-09-01\t消费\t示例商户A\t12.50\t\tLEGACY-1')",
                )
                database.execSQL(
                    "INSERT INTO `normalized_events` VALUES ('evt-legacy-native', 'CMB', 'default-cmb', 'LEGACY-1', " +
                        "'N|CMB|default-cmb|LEGACY-1', 'TRANSACTION', 'OUT', '12.50', 'CNY', '2026-09-01', " +
                        "'未知', 'AUTHORITATIVE_UNRECONCILED', 'doc-legacy-row-2')",
                )
            }
            unnumberedRows.forEachIndexed { index, row ->
                val eventId = "evt-legacy-unnumbered-$index"
                val rawId = "doc-legacy-row-${row.rowIndex}"
                database.execSQL(
                    "INSERT INTO `raw_records` VALUES ('$rawId', 'doc-legacy', ${row.rowIndex}, NULL, " +
                        "'${row.occurredAt}\t消费\t示例商户\t${row.amount}\t\t')",
                )
                database.execSQL(
                    "INSERT INTO `normalized_events` VALUES ('$eventId', 'CMB', 'default-cmb', NULL, " +
                        "'R|CMB|default-cmb|$legacySha|${row.rowIndex}', 'TRANSACTION', 'OUT', " +
                        "'${row.amount}', 'CNY', '${row.occurredAt}', '未知', " +
                        "'AUTHORITATIVE_UNRECONCILED', '$rawId')",
                )
            }
            database.version = 1
        } finally {
            database.close()
        }
        assertTrue(databaseFile.isFile)
    }

    private fun createLegacyTables(database: SQLiteDatabase) {
        database.execSQL(
            "CREATE TABLE IF NOT EXISTS `providers` (`providerId` TEXT NOT NULL, " +
                "`displayName` TEXT NOT NULL, `capabilitiesJson` TEXT NOT NULL, PRIMARY KEY(`providerId`))",
        )
        database.execSQL(
            "CREATE TABLE IF NOT EXISTS `accounts` (`accountId` TEXT NOT NULL, `providerId` TEXT NOT NULL, " +
                "`maskedRef` TEXT, `currency` TEXT NOT NULL, PRIMARY KEY(`accountId`))",
        )
        database.execSQL("CREATE INDEX IF NOT EXISTS `index_accounts_providerId` ON `accounts` (`providerId`)")
        database.execSQL(
            "CREATE TABLE IF NOT EXISTS `source_documents` (`documentId` TEXT NOT NULL, " +
                "`providerId` TEXT NOT NULL, `accountId` TEXT NOT NULL, `fileName` TEXT NOT NULL, " +
                "`format` TEXT NOT NULL, `sha256` TEXT NOT NULL, `localPath` TEXT NOT NULL, " +
                "`importedAtEpochMs` INTEGER NOT NULL, `originalRange` TEXT, `quality` TEXT NOT NULL, " +
                "PRIMARY KEY(`documentId`))",
        )
        database.execSQL(
            "CREATE UNIQUE INDEX IF NOT EXISTS `index_source_documents_sha256` ON `source_documents` (`sha256`)",
        )
        database.execSQL(
            "CREATE TABLE IF NOT EXISTS `raw_records` (`rawId` TEXT NOT NULL, `documentId` TEXT NOT NULL, " +
                "`rowIndex` INTEGER NOT NULL, `nativeRecordId` TEXT, `rawPayload` TEXT NOT NULL, " +
                "PRIMARY KEY(`rawId`))",
        )
        database.execSQL(
            "CREATE UNIQUE INDEX IF NOT EXISTS `index_raw_records_documentId_rowIndex` " +
                "ON `raw_records` (`documentId`, `rowIndex`)",
        )
        database.execSQL(
            "CREATE TABLE IF NOT EXISTS `normalized_events` (`eventId` TEXT NOT NULL, " +
                "`providerId` TEXT NOT NULL, `accountId` TEXT NOT NULL, `nativeId` TEXT, " +
                "`eventFingerprint` TEXT NOT NULL, `eventType` TEXT NOT NULL, `direction` TEXT NOT NULL, " +
                "`amountDecimal` TEXT NOT NULL, `currency` TEXT NOT NULL, `occurredAtText` TEXT NOT NULL, " +
                "`status` TEXT NOT NULL, `quality` TEXT NOT NULL, `rawId` TEXT NOT NULL, " +
                "PRIMARY KEY(`eventId`))",
        )
        database.execSQL(
            "CREATE UNIQUE INDEX IF NOT EXISTS `index_normalized_events_eventFingerprint` " +
                "ON `normalized_events` (`eventFingerprint`)",
        )
        database.execSQL(
            "CREATE TABLE IF NOT EXISTS `sync_runs` (`runId` TEXT NOT NULL, `providerId` TEXT NOT NULL, " +
                "`accountId` TEXT NOT NULL, `mode` TEXT NOT NULL, `status` TEXT NOT NULL, " +
                "`startedAtEpochMs` INTEGER NOT NULL, `endedAtEpochMs` INTEGER, `lastError` TEXT, " +
                "PRIMARY KEY(`runId`))",
        )
        database.execSQL(
            "CREATE INDEX IF NOT EXISTS `index_sync_runs_providerId_accountId` " +
                "ON `sync_runs` (`providerId`, `accountId`)",
        )
        database.execSQL(
            "CREATE TABLE IF NOT EXISTS `coverage_intervals` (`coverageId` TEXT NOT NULL, " +
                "`providerId` TEXT NOT NULL, `accountId` TEXT NOT NULL, `dataKind` TEXT NOT NULL, " +
                "`startText` TEXT NOT NULL, `endText` TEXT NOT NULL, `quality` TEXT NOT NULL, " +
                "`evidenceId` TEXT NOT NULL, PRIMARY KEY(`coverageId`))",
        )
        database.execSQL(
            "CREATE TABLE IF NOT EXISTS `provider_authorizations` (`authorizationId` TEXT NOT NULL, " +
                "`providerId` TEXT NOT NULL, `accountId` TEXT NOT NULL, `method` TEXT NOT NULL, " +
                "`scopes` TEXT NOT NULL, `issuedAtEpochMs` INTEGER NOT NULL, `expiresAtEpochMs` INTEGER, " +
                "`revokedAtEpochMs` INTEGER, `externalSubjectMasked` TEXT, PRIMARY KEY(`authorizationId`))",
        )
    }
}
