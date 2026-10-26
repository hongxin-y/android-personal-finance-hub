package com.relos.personalfinance

import android.app.Application
import android.database.sqlite.SQLiteDatabase
import com.relos.personalfinance.data.CategoryOrigin
import com.relos.personalfinance.data.FinanceDatabase
import com.relos.personalfinance.data.ProviderKey
import com.relos.personalfinance.data.TransactionCategory
import com.relos.personalfinance.data.TransactionRepository
import com.relos.personalfinance.importer.ConfirmOutcome
import com.relos.personalfinance.importer.ImportRepository
import com.relos.personalfinance.importer.PrepareOutcome
import com.relos.personalfinance.importer.StatementInput
import com.relos.personalfinance.importer.StatementParser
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
 * v2 -> v3 迁移 + 旧数据「原件补全」测试（真实 SQLite，非 mock）。
 *
 * fixture 依据 `app/schemas/.../2.json` 的建表语句手写等价 v2 库，并写入 101 条
 * **合成**微信账单事件（商户/商品均为虚构或公开品牌关键词），用来模拟「手机上已经装过
 * v0.2、导入过一份真实账单」的升级场景：
 *
 * - 升级后 101 条事件的 ID/金额/时间/指纹/来源关联全部原样保留；
 * - 展示元数据默认空、`metadataVersion = 0`；
 * - 不重新导入文件也能用本机保存的原件补齐商户/商品/支付方式，且不产生重复事件；
 * - 手动分类在重复导入与再次补齐后仍然保留。
 *
 * 这里验证的是本机 fixture，**不是**真机用户库回放；真机数据量/格式差异属于已知限制。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class MigrationV2ToV3Test {
    private lateinit var context: Application
    private lateinit var databaseName: String
    private lateinit var databaseFile: File
    private lateinit var sourceDirectory: File
    private var now = 1_700_000_000_000L

    private val accountId = "default-wechat"
    private val documentId = "doc-wechat-v2"

    @Before
    fun setUp() {
        context = RuntimeEnvironment.getApplication()
        databaseName = "migration-v3-${System.nanoTime()}.db"
        databaseFile = context.getDatabasePath(databaseName)
        databaseFile.parentFile?.mkdirs()
        sourceDirectory = File(context.cacheDir, "v3-source-${System.nanoTime()}").apply { mkdirs() }
    }

    @After
    fun tearDown() {
        context.deleteDatabase(databaseName)
        sourceDirectory.deleteRecursively()
    }

    @Test
    fun migrationPreservesAllV2RowsAndAddsEmptyMetadataDefaults() = runBlocking {
        val fixture = createV2Fixture()

        val db = FinanceDatabase.open(context, databaseName)
        try {
            val dao = db.dao()
            // 事件/原始行/文档一个不少，一个不多。
            assertEquals(fixture.events.size, dao.eventCount())
            assertEquals(fixture.events.size, dao.rawRecordCount())
            assertEquals(1, dao.documentCount())

            val stored = dao.eventsOnce(fixture.events.size + 10).associateBy { it.eventId }
            fixture.events.forEach { expected ->
                val actual = stored[expected.eventId]!!
                assertEquals(expected.eventFingerprint, actual.eventFingerprint)
                assertEquals(expected.amountDecimal, actual.amountDecimal)
                assertEquals(expected.occurredAtText, actual.occurredAtText)
                assertEquals(expected.nativeId, actual.nativeId)
                assertEquals(expected.direction, actual.direction)
                assertEquals(expected.status, actual.status)
                assertEquals(expected.quality, actual.quality)
                assertEquals(documentId, actual.documentId)
                assertEquals(expected.sourceRowNumber, actual.sourceRowNumber)
                assertEquals(expected.rawId, actual.rawId)
                // v3 新列的默认值：展示元数据为空、建议分类 UNCATEGORIZED、来源 NONE、版本 0。
                assertEquals("", actual.merchant)
                assertEquals("", actual.product)
                assertEquals("", actual.note)
                assertEquals("", actual.paymentMethod)
                assertEquals("", actual.transactionType)
                assertEquals("", actual.sourceCategory)
                assertEquals(TransactionCategory.UNCATEGORIZED.name, actual.suggestedCategory)
                assertEquals(CategoryOrigin.NONE, actual.categoryOrigin)
                assertEquals(0, actual.metadataVersion)
            }

            // 新表存在且为空；旧库文档信息未被改写。
            assertEquals(0, dao.eventCategoryCount())
            val document = dao.documentById(documentId)!!
            assertEquals(fixture.sha256, document.sha256)
            assertEquals(fixture.localPath, document.localPath)
            assertEquals("wechat_v2_101.csv", document.fileName)

            // 迁移后旧数据可以正常按分类/月份检索。
            assertEquals(fixture.events.size, dao.matchingEventCountFlow(null, null, null, "").first())
            assertEquals(
                fixture.events.size,
                dao.transactionsFlow(null, null, null, "", fixture.events.size + 10).first().size,
            )
            assertTrue(dao.availableMonthsFlow().first().isNotEmpty())
        } finally {
            db.close()
        }
    }

    @Test
    fun enrichmentFillsOldRowsFromSavedOriginalWithoutNewEvents() = runBlocking {
        val fixture = createV2Fixture()
        val db = FinanceDatabase.open(context, databaseName)
        try {
            val dao = db.dao()
            val repository = TransactionRepository(db)

            val result = repository.enrichStoredTransactions()

            assertEquals(fixture.events.size, result.updatedEvents)
            assertEquals(0, result.unresolvedEvents)
            assertEquals(0, result.failedDocuments)
            // 没有新增事件/文档，也没有改写财务字段。
            assertEquals(fixture.events.size, dao.eventCount())
            assertEquals(1, dao.documentCount())
            assertEquals(fixture.events.size, dao.rawRecordCount())

            val enriched = dao.eventsOnce(fixture.events.size + 10).associateBy { it.eventId }
            var food = 0
            var groceries = 0
            var uncategorized = 0
            fixture.events.forEach { expected ->
                val actual = enriched[expected.eventId]!!
                assertEquals(expected.eventFingerprint, actual.eventFingerprint)
                assertEquals(expected.amountDecimal, actual.amountDecimal)
                assertEquals(expected.occurredAtText, actual.occurredAtText)
                assertEquals(1, actual.metadataVersion)
                assertTrue("商户应被补齐：${actual.eventId}", actual.merchant.isNotEmpty())
                when (actual.suggestedCategory) {
                    TransactionCategory.FOOD.name -> food++
                    TransactionCategory.GROCERIES.name -> groceries++
                    TransactionCategory.UNCATEGORIZED.name -> uncategorized++
                }
            }
            assertTrue("餐饮应被识别：$food", food > 0)
            assertTrue("日用应被识别：$groceries", groceries > 0)
            assertTrue("未知商户应保持待分类：$uncategorized", uncategorized > 0)

            // 补齐后再次运行不会重复处理。
            val second = repository.enrichStoredTransactions()
            assertEquals(0, second.updatedEvents)
            assertEquals(0, second.unresolvedEvents)

            // 升级后用同一份原件重导：仍然幂等，不会重复记账。
            val importer = ImportRepository(db, sourceDirectory) { now }
            val prepared = importer.prepare(
                ProviderKey.WECHAT,
                StatementInput("wechat_v2_101.csv", File(fixture.localPath).readBytes()),
            ) as PrepareOutcome.Ready
            assertEquals(fixture.events.size, prepared.preview.duplicateExistingCount)
            val confirmed = importer.confirm(prepared.preview.attemptId) as ConfirmOutcome.Committed
            assertEquals(0, confirmed.insertedEvents)
            assertEquals(fixture.events.size, dao.eventCount())
        } finally {
            db.close()
        }
    }

    @Test
    fun manualCategorySurvivesReopenAndReimportAfterMigration() = runBlocking {
        val fixture = createV2Fixture()
        var db = FinanceDatabase.open(context, databaseName)
        val targetId: String
        try {
            val dao = db.dao()
            val repository = TransactionRepository(db)
            repository.enrichStoredTransactions()
            targetId = dao.transactionsFlow(null, null, null, "", 1).first().single().eventId
            repository.setCategory(targetId, TransactionCategory.HEALTH)
        } finally {
            db.close()
        }

        // 重新打开数据库（进程重启等价）：手动分类仍在。
        db = FinanceDatabase.open(context, databaseName)
        try {
            val dao = db.dao()
            val repository = TransactionRepository(db)
            val reopened = dao.transactionsFlow(null, null, null, "", 1000).first()
                .single { it.eventId == targetId }
            assertEquals(TransactionCategory.HEALTH.name, reopened.manualCategory)
            assertEquals(TransactionCategory.HEALTH.name, reopened.effectiveCategory)
            assertEquals(CategoryOrigin.MANUAL, reopened.effectiveCategoryOrigin)

            // 再次导入原件 + 再次补齐：手动分类不被覆盖。
            val importer = ImportRepository(db, sourceDirectory) { now }
            val prepared = importer.prepare(
                ProviderKey.WECHAT,
                StatementInput("wechat_v2_101.csv", File(fixture.localPath).readBytes()),
            ) as PrepareOutcome.Ready
            importer.confirm(prepared.preview.attemptId)
            repository.enrichStoredTransactions()

            val after = dao.transactionsFlow(null, null, null, "", 1000).first()
                .single { it.eventId == targetId }
            assertEquals(TransactionCategory.HEALTH.name, after.effectiveCategory)
            assertEquals(CategoryOrigin.MANUAL, after.effectiveCategoryOrigin)

            // 清除覆盖后回到建议分类。
            repository.setCategory(targetId, null)
            val cleared = dao.transactionsFlow(null, null, null, "", 1000).first()
                .single { it.eventId == targetId }
            assertNull(cleared.manualCategory)
            assertEquals(cleared.suggestedCategory, cleared.effectiveCategory)
            assertEquals(cleared.categoryOrigin, cleared.effectiveCategoryOrigin)
        } finally {
            db.close()
        }
    }

    // --------------------------------------------------------------- fixture

    private data class FixtureEvent(
        val eventId: String,
        val nativeId: String,
        val eventFingerprint: String,
        val amountDecimal: String,
        val occurredAtText: String,
        val direction: String,
        val status: String,
        val quality: String,
        val rawId: String,
        val sourceRowNumber: Int,
    )

    private data class Fixture(
        val events: List<FixtureEvent>,
        val sha256: String,
        val localPath: String,
    )

    /**
     * 生成 101 条合成微信账单（虚构商户 + 公开品牌关键词），
     * 按 v2 表结构落库，并把「原始文件」真实写入磁盘（模拟 v0.2 保存的原件）。
     */
    private fun createV2Fixture(rowCount: Int = 101): Fixture {
        val csv = syntheticWechatCsv(rowCount)
        val sha = StatementParser.sha256(csv)
        val localFile = File(sourceDirectory, "$sha.csv")
        localFile.writeBytes(csv)
        val parsed = StatementParser.parse(ProviderKey.WECHAT, "wechat_v2_101.csv", csv)
        assertEquals(rowCount, parsed.events.size)

        val events = parsed.events.mapIndexed { index, event ->
            FixtureEvent(
                eventId = "evt-v2-${index.toString().padStart(3, '0')}",
                nativeId = event.nativeId!!,
                // v2 无订单号指纹格式的字面复刻：R2|provider|account|sha|物理行号。
                eventFingerprint = "R2|${ProviderKey.WECHAT.name}|$accountId|$sha|${event.sourceRowNumber}",
                amountDecimal = event.amountDecimal,
                occurredAtText = event.occurredAtText,
                direction = event.direction,
                status = event.status,
                quality = event.quality.name,
                rawId = "$documentId-parser2-row-${event.sourceRowNumber}",
                sourceRowNumber = event.sourceRowNumber,
            )
        }

        val database = SQLiteDatabase.openOrCreateDatabase(databaseFile, null)
        try {
            createV2Tables(database)
            database.execSQL("INSERT INTO `providers` VALUES ('WECHAT', '微信支付', 'FILE_IMPORT')")
            database.execSQL("INSERT INTO `accounts` VALUES ('$accountId', 'WECHAT', NULL, 'CNY')")
            database.execSQL(
                "INSERT INTO `source_documents` VALUES ('$documentId', 'WECHAT', '$accountId', " +
                    "'wechat_v2_101.csv', 'csv', '$sha', '${localFile.absolutePath.replace("'", "''")}', " +
                    "1700000000000, NULL, 'AUTHORITATIVE_UNRECONCILED')",
            )
            parsed.events.forEachIndexed { index, event ->
                val fixtureEvent = events[index]
                val payload = event.rawRow.replace("'", "''")
                database.execSQL(
                    "INSERT INTO `raw_records` VALUES ('${fixtureEvent.rawId}', '$documentId', " +
                        "${fixtureEvent.sourceRowNumber}, '${fixtureEvent.nativeId}', '$payload', 'PARSED', 2)",
                )
                database.execSQL(
                    "INSERT INTO `normalized_events` VALUES ('${fixtureEvent.eventId}', 'WECHAT', " +
                        "'$accountId', '${fixtureEvent.nativeId}', '${fixtureEvent.eventFingerprint}', " +
                        "'${event.eventType}', '${fixtureEvent.direction}', '${fixtureEvent.amountDecimal}', " +
                        "'CNY', '${fixtureEvent.occurredAtText}', '${fixtureEvent.status}', " +
                        "'${fixtureEvent.quality}', '${fixtureEvent.rawId}', '$documentId', " +
                        "${fixtureEvent.sourceRowNumber}, NULL)",
                )
            }
            database.execSQL(
                "CREATE TABLE IF NOT EXISTS room_master_table (id INTEGER PRIMARY KEY, identity_hash TEXT)",
            )
            database.execSQL(
                "INSERT OR REPLACE INTO room_master_table (id, identity_hash) VALUES(42, '$V2_IDENTITY_HASH')",
            )
            database.version = 2
        } finally {
            database.close()
        }
        return Fixture(events, sha, localFile.absolutePath)
    }

    /** 101 行合成微信账单：四类商户循环，保证既有可识别分类也有未知分类。 */
    private fun syntheticWechatCsv(rowCount: Int): ByteArray {
        val merchants = listOf(
            Triple("Manner Coffee", "拿铁", "22.00"),
            Triple("罗森便利店", "咖啡", "13.50"),
            Triple("示例面馆", "牛肉面", "32.00"),
            Triple("示例商户甲", "日常用品", "18.00"),
        )
        return buildString {
            appendLine("交易时间,交易类型,交易对方,商品,收/支,金额(元),支付方式,当前状态,交易单号,商户单号,备注")
            repeat(rowCount) { index ->
                val (merchant, product, amount) = merchants[index % merchants.size]
                val month = if (index % 2 == 0) "10" else "11"
                val day = (index % 28) + 1
                val hour = (index % 24).toString().padStart(2, '0')
                appendLine(
                    "2026-$month-${day.toString().padStart(2, '0')} $hour:05:00,商户消费,$merchant,$product," +
                        "支出,$amount,零钱,支付成功,wx-v2-$index,mch-v2-$index,/",
                )
            }
        }.trimEnd().toByteArray()
    }

    /** 依据 `2.json` 手写的 v2 建表语句（与 v0.2 导出的 schema 一致，含 room_master_table 身份哈希）。 */
    private fun createV2Tables(database: SQLiteDatabase) {
        database.execSQL(
            "CREATE TABLE IF NOT EXISTS `providers` (`providerId` TEXT NOT NULL, `displayName` TEXT NOT NULL, " +
                "`capabilitiesJson` TEXT NOT NULL, PRIMARY KEY(`providerId`))",
        )
        database.execSQL(
            "CREATE TABLE IF NOT EXISTS `accounts` (`accountId` TEXT NOT NULL, `providerId` TEXT NOT NULL, " +
                "`maskedRef` TEXT, `currency` TEXT NOT NULL, PRIMARY KEY(`accountId`))",
        )
        database.execSQL("CREATE INDEX IF NOT EXISTS `index_accounts_providerId` ON `accounts` (`providerId`)")
        database.execSQL(
            "CREATE TABLE IF NOT EXISTS `source_documents` (`documentId` TEXT NOT NULL, `providerId` TEXT NOT NULL, " +
                "`accountId` TEXT NOT NULL, `fileName` TEXT NOT NULL, `format` TEXT NOT NULL, `sha256` TEXT NOT NULL, " +
                "`localPath` TEXT NOT NULL, `importedAtEpochMs` INTEGER NOT NULL, `originalRange` TEXT, " +
                "`quality` TEXT NOT NULL, PRIMARY KEY(`documentId`))",
        )
        database.execSQL(
            "CREATE UNIQUE INDEX IF NOT EXISTS `index_source_documents_providerId_accountId_sha256` " +
                "ON `source_documents` (`providerId`, `accountId`, `sha256`)",
        )
        database.execSQL(
            "CREATE TABLE IF NOT EXISTS `raw_records` (`rawId` TEXT NOT NULL, `documentId` TEXT NOT NULL, " +
                "`rowIndex` INTEGER NOT NULL, `nativeRecordId` TEXT, `rawPayload` TEXT NOT NULL, " +
                "`parseStatus` TEXT NOT NULL DEFAULT 'PARSED', `parserVersion` INTEGER NOT NULL DEFAULT 1, " +
                "PRIMARY KEY(`rawId`))",
        )
        database.execSQL(
            "CREATE UNIQUE INDEX IF NOT EXISTS `index_raw_records_documentId_rowIndex_parserVersion` " +
                "ON `raw_records` (`documentId`, `rowIndex`, `parserVersion`)",
        )
        database.execSQL(
            "CREATE TABLE IF NOT EXISTS `normalized_events` (`eventId` TEXT NOT NULL, `providerId` TEXT NOT NULL, " +
                "`accountId` TEXT NOT NULL, `nativeId` TEXT, `eventFingerprint` TEXT NOT NULL, " +
                "`eventType` TEXT NOT NULL, `direction` TEXT NOT NULL, `amountDecimal` TEXT NOT NULL, " +
                "`currency` TEXT NOT NULL, `occurredAtText` TEXT NOT NULL, `status` TEXT NOT NULL, " +
                "`quality` TEXT NOT NULL, `rawId` TEXT NOT NULL, `documentId` TEXT, `sourceRowNumber` INTEGER, " +
                "`importAttemptId` TEXT, PRIMARY KEY(`eventId`))",
        )
        database.execSQL(
            "CREATE UNIQUE INDEX IF NOT EXISTS `index_normalized_events_eventFingerprint` " +
                "ON `normalized_events` (`eventFingerprint`)",
        )
        database.execSQL(
            "CREATE INDEX IF NOT EXISTS `index_normalized_events_providerId_accountId_nativeId` " +
                "ON `normalized_events` (`providerId`, `accountId`, `nativeId`)",
        )
        database.execSQL(
            "CREATE TABLE IF NOT EXISTS `import_attempts` (`attemptId` TEXT NOT NULL, `providerId` TEXT NOT NULL, " +
                "`accountId` TEXT NOT NULL, `fileName` TEXT NOT NULL, `format` TEXT NOT NULL, " +
                "`sha256` TEXT NOT NULL, `localPath` TEXT NOT NULL, `status` TEXT NOT NULL, " +
                "`createdAtEpochMs` INTEGER NOT NULL, `updatedAtEpochMs` INTEGER NOT NULL, `encoding` TEXT, " +
                "`delimiterLabel` TEXT, `headerRowIndex` INTEGER, `rawRowCount` INTEGER NOT NULL, " +
                "`parsedCount` INTEGER NOT NULL, `invalidCount` INTEGER NOT NULL, " +
                "`duplicateInFileCount` INTEGER NOT NULL, `duplicateExistingCount` INTEGER NOT NULL, " +
                "`crossFileCandidateCount` INTEGER NOT NULL, `committedEventCount` INTEGER NOT NULL, " +
                "`warningsText` TEXT, `errorMessage` TEXT, `documentId` TEXT, PRIMARY KEY(`attemptId`))",
        )
        database.execSQL(
            "CREATE INDEX IF NOT EXISTS `index_import_attempts_createdAtEpochMs` " +
                "ON `import_attempts` (`createdAtEpochMs`)",
        )
        database.execSQL(
            "CREATE INDEX IF NOT EXISTS `index_import_attempts_providerId_accountId` " +
                "ON `import_attempts` (`providerId`, `accountId`)",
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

    private companion object {
        /** v0.2 导出 schema（2.json）里的 identityHash：fixture 必须是真正的 v2 库。 */
        const val V2_IDENTITY_HASH = "e42077e38b72f1b8259743a631b08ceb"
    }
}
