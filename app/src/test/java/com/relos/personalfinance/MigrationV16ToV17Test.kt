package com.relos.personalfinance

import android.app.Application
import android.database.sqlite.SQLiteDatabase
import com.relos.personalfinance.data.FinanceDatabase
import com.relos.personalfinance.data.RefundVisibility
import com.relos.personalfinance.data.TransactionRepository
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.File

/**
 * v16 -> v17 迁移与自动历史数据回填测试：
 * 按导出的 16.json 建立真实 v16 SQLite 库并写入多种历史日期格式，
 * 升级后验证 SQL 迁移一次性回填常规日期 + 首次启动回填函数自动补刷非常规单数月/日，
 * 且索引按月与日期区间筛选完全准确、不丢历史数据。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class MigrationV16ToV17Test {
    private companion object {
        const val TABLE_NAME_PLACEHOLDER = "\${TABLE_NAME}"

        fun render(sql: String, table: String): String = sql
            .replace("`$TABLE_NAME_PLACEHOLDER`", "`$table`")
            .replace(TABLE_NAME_PLACEHOLDER, "`$table`")
    }

    private lateinit var context: Application
    private lateinit var databaseName: String
    private lateinit var databaseFile: File

    @Before
    fun setUp() {
        context = RuntimeEnvironment.getApplication()
        databaseName = "migration-v16-${System.nanoTime()}.db"
        databaseFile = context.getDatabasePath(databaseName)
        databaseFile.parentFile?.mkdirs()
    }

    @After
    fun tearDown() {
        context.deleteDatabase(databaseName)
    }

    @Test
    fun upgradeBackfillsAllHistoricalDateFormatsAndSupportsIndexedDateQueries() = runBlocking {
        createV16Database()

        val db = FinanceDatabase.open(context, databaseName)
        try {
            val dao = db.dao()
            assertEquals("升级不能丢掉任何历史事件", 6, dao.eventCount())

            // 1) 常规 4 种格式已在 MIGRATION_16_17 事务内瞬间回填完毕。
            val afterSql = dao.eventsOnce(20).associateBy { it.eventId }
            assertEquals("2026-04-15", afterSql["e-iso"]!!.occurredDateIso)
            assertEquals("2026-04-18", afterSql["e-slash"]!!.occurredDateIso)
            assertEquals("2026-03-20", afterSql["e-compact"]!!.occurredDateIso)
            assertEquals("2026-05-01", afterSql["e-cn-padded"]!!.occurredDateIso)
            assertEquals("", afterSql["e-cn-single"]!!.occurredDateIso)
            assertEquals("", afterSql["e-invalid"]!!.occurredDateIso)

            // 2) 首次启动自动补刷函数会补齐单位数月/日（幂等，二次调用返回 0）。
            val repo = TransactionRepository(db)
            assertEquals(1, repo.backfillOccurredDateIsoIfNeeded())
            assertEquals(0, repo.backfillOccurredDateIsoIfNeeded())

            val afterBackfill = dao.eventsOnce(20).associateBy { it.eventId }
            assertEquals("2026-04-05", afterBackfill["e-cn-single"]!!.occurredDateIso)
            assertEquals("", afterBackfill["e-invalid"]!!.occurredDateIso)

            // 3) 索引化的可用月份、按月筛选与起止日期区间筛选准确无误。
            assertEquals(listOf("2026-05", "2026-04", "2026-03"), dao.availableMonthsFlow().first())

            val aprilRows = dao.reconciledSummaryRowsNoSearchFlow(
                providerId = null, categoryId = null, month = "2026-04",
                merchant = null, direction = null, dateFrom = null, dateTo = null,
                selfTransferOnly = false, excludeSelfTransfers = false,
                refundVisibility = RefundVisibility.RAW_ALL.sqlMode, excludeInvalid = 0,
            ).first()
            assertEquals(setOf("e-iso", "e-slash", "e-cn-single"), aprilRows.map { it.eventId }.toSet())

            val rangeRows = dao.reconciledSummaryRowsNoSearchFlow(
                providerId = null, categoryId = null, month = null,
                merchant = null, direction = null, dateFrom = "2026-04-05", dateTo = "2026-04-16",
                selfTransferOnly = false, excludeSelfTransfers = false,
                refundVisibility = RefundVisibility.RAW_ALL.sqlMode, excludeInvalid = 0,
            ).first()
            assertEquals(setOf("e-iso", "e-cn-single"), rangeRows.map { it.eventId }.toSet())
        } finally {
            db.close()
        }
    }

    private fun createV16Database() {
        val schemaFile = listOf(
            File("schemas/com.relos.personalfinance.data.FinanceDatabase/16.json"),
            File("app/schemas/com.relos.personalfinance.data.FinanceDatabase/16.json"),
        ).firstOrNull { it.isFile } ?: error("找不到 16.json")
        val schema = JSONObject(schemaFile.readText()).getJSONObject("database")
        SQLiteDatabase.openOrCreateDatabase(databaseFile, null).use { db ->
            val entities = schema.getJSONArray("entities")
            for (i in 0 until entities.length()) {
                val entity = entities.getJSONObject(i)
                val table = entity.getString("tableName")
                db.execSQL(render(entity.getString("createSql"), table))
                val indices = entity.getJSONArray("indices")
                for (j in 0 until indices.length()) {
                    db.execSQL(render(indices.getJSONObject(j).getString("createSql"), table))
                }
            }
            val setup = schema.getJSONArray("setupQueries")
            for (i in 0 until setup.length()) db.execSQL(setup.getString(i))

            val samples = listOf(
                Triple("e-iso", "ALIPAY", "2026-04-15 12:34:56"),
                Triple("e-slash", "WECHAT", "2026/04/18 09:05"),
                Triple("e-compact", "CMB", "20260320"),
                Triple("e-cn-padded", "ALIPAY", "2026年05月01日"),
                Triple("e-cn-single", "ALIPAY", "2026年4月5日 8:30"),
                Triple("e-invalid", "ALIPAY", "无法识别日期"),
            )
            for ((id, provider, occurredAt) in samples) {
                db.execSQL(
                    """
                    INSERT INTO normalized_events (
                        eventId, providerId, accountId, nativeId, eventFingerprint, eventType,
                        direction, amountDecimal, currency, occurredAtText, status, quality, rawId,
                        merchant, product, note, paymentMethod, transactionType, sourceCategory,
                        suggestedCategory, categoryOrigin, metadataVersion
                    ) VALUES (?, ?, 'acct-1', ?, ?, 'PAYMENT', 'OUT', '10.00', 'CNY', ?, '支付成功',
                        'AUTHORITATIVE_UNRECONCILED', ?, '示例商户', '', '', '', '', '', 'OTHER', 'RULE', 1)
                    """.trimIndent(),
                    arrayOf(id, provider, "nat-$id", "fp-$id", occurredAt, "raw-$id"),
                )
            }
            db.version = 16
        }
    }
}
