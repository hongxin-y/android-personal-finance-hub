package com.relos.personalfinance

import android.app.Application
import android.database.sqlite.SQLiteDatabase
import com.relos.personalfinance.data.FinanceDatabase
import com.relos.personalfinance.data.HiddenVisibility
import com.relos.personalfinance.data.RefundVisibility
import com.relos.personalfinance.data.TransactionRepository
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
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
 * v12 -> v13 迁移测试（规格 v0.15 第 8 条：重新导入后人工隐藏要尽量保留）。
 *
 * 起因：v0.15.0 的隐藏标记只按 `eventId` 存，而 `eventId` 在「删掉来源文档再重新导入」
 * 时会重新生成 —— 用户的隐藏决定会静默失效。v0.15.1 增加 `nativeKey = providerId|nativeId`，
 * 可见性判定同时认两个身份。
 *
 * 这里按**导出的 v12 schema** 建真实 SQLite 文件（含一条已隐藏标记），再让 Room 走真实的
 * `MIGRATION_12_13`，验证：
 * 1. 迁移后旧标记还在，并且 `nativeKey` 被正确回填；
 * 2. 事件 id 变化（模拟重新导入）后，隐藏仍然生效 —— 列表默认看不到它，统计口径不变；
 * 3. 恢复显示会同时清掉「按业务身份」匹配到的旧标记，不留悬挂行。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class MigrationV12ToV13Test {
    private companion object {
        const val TABLE_NAME_PLACEHOLDER = "\${TABLE_NAME}"

        /** 导出的 schema 里表名写成 `` `${TABLE_NAME}` ``；索引语句可能不带反引号，两种都替换。 */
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
        databaseName = "migration-v12-${System.nanoTime()}.db"
        databaseFile = context.getDatabasePath(databaseName)
        databaseFile.parentFile?.mkdirs()
    }

    @After
    fun tearDown() {
        context.deleteDatabase(databaseName)
    }

    @Test
    fun upgradeBackfillsTheBusinessIdentitySoHidingSurvivesReimport() = runBlocking {
        createV12Database()

        val db = FinanceDatabase.open(context, databaseName)
        try {
            val dao = db.dao()
            assertEquals("历史事件不能被迁移丢掉", 2, dao.eventCount())

            // 1) 旧隐藏标记必须保留，并被回填出业务身份。
            val flag = dao.eventDisplayFlag("evt-v12-hidden")
            assertNotNull("升级不能丢掉已隐藏标记", flag)
            assertTrue(flag!!.hidden)
            assertEquals("nativeKey 必须回填成 providerId|nativeId", "CMB|v12-order-1", flag.nativeKey)
            assertTrue(dao.hiddenEventIds().contains("evt-v12-hidden"))
            assertEquals(1, dao.hiddenEventCountFlow().first())

            // 2) 模拟重新导入：事件 id 重新生成，单号不变。
            db.openHelper.writableDatabase.execSQL(
                "UPDATE normalized_events SET eventId = 'evt-v12-reimported' WHERE eventId = 'evt-v12-hidden'",
            )
            assertTrue(
                "重新导入后隐藏必须仍然生效（靠业务身份命中）",
                dao.hiddenEventIds().contains("evt-v12-reimported"),
            )
            assertEquals("隐藏条数按当前事件算，不能因为悬挂标记虚高", 1, dao.hiddenEventCountFlow().first())
            val defaultList = list(db, HiddenVisibility.HIDE_HIDDEN)
            assertEquals("默认列表仍然只有一笔（隐藏的那笔不显示）", 1, defaultList.size)
            assertTrue(defaultList.none { it.eventId == "evt-v12-reimported" })
            assertEquals("显示全部时两笔都在", 2, list(db, HiddenVisibility.SHOW_ALL).size)
            assertEquals("只看隐藏命中重新导入后的那一笔", 1, list(db, HiddenVisibility.ONLY_HIDDEN).size)
            assertEquals("统计口径不受隐藏影响", 2, summaryCount(db))

            // 3) 恢复显示要连业务身份匹配到的旧标记一起清掉。
            val repository = TransactionRepository(db)
            assertTrue("恢复显示要返回隐藏前状态", repository.setHidden("evt-v12-reimported", false))
            assertTrue("恢复后不再有隐藏", dao.hiddenEventIds().isEmpty())
            assertTrue("不能留下悬挂标记", dao.allEventDisplayFlags().isEmpty())
            assertEquals("恢复后默认列表两笔", 2, list(db, HiddenVisibility.HIDE_HIDDEN).size)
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

    /** 按导出的 v12 schema 建库（`app/schemas/.../12.json` 的 createSql），再写一条隐藏标记。 */
    private fun createV12Database() {
        val schema = File("schemas/com.relos.personalfinance.data.FinanceDatabase/12.json")
        assertTrue("找不到导出的 v12 schema：${schema.absolutePath}", schema.isFile)
        val json = JSONObject(schema.readText())
        val database = json.getJSONObject("database")
        assertEquals("测试要建的是 v12 库", 12, database.getInt("version"))
        val entities = database.getJSONArray("entities")
        // 导出的 schema 用 `${TABLE_NAME}` 占位，必须逐表替换成真实表名，否则会建出一张名叫 ${TABLE_NAME} 的表。
        val createSql = buildList {
            for (index in 0 until entities.length()) {
                val entity = entities.getJSONObject(index)
                val table = entity.getString("tableName")
                add(render(entity.getString("createSql"), table))
                val indices = entity.optJSONArray("indices") ?: continue
                for (i in 0 until indices.length()) {
                    add(render(indices.getJSONObject(i).getString("createSql"), table))
                }
            }
        }

        val sqlite = SQLiteDatabase.openOrCreateDatabase(databaseFile, null)
        try {
            for (sql in createSql) {
                sqlite.execSQL(sql)
            }
            insertEvent(sqlite, "evt-v12-hidden", "fp-v12-1", "v12-order-1", "31671.23", "2026-08-25 10:00:00")
            insertEvent(sqlite, "evt-v12-grocery", "fp-v12-2", "v12-order-2", "100.00", "2026-08-26 10:00:00")
            sqlite.execSQL(
                "INSERT INTO event_display_flags (eventId, hidden, hiddenAtEpochMs, origin) " +
                    "VALUES ('evt-v12-hidden', 1, 1700000000000, 'MANUAL')",
            )
            sqlite.version = 12
        } finally {
            sqlite.close()
        }
    }

    private fun insertEvent(        sqlite: SQLiteDatabase,
        id: String,
        fingerprint: String,
        nativeId: String,
        amount: String,
        occurredAt: String,
    ) {
        sqlite.execSQL(
            "INSERT INTO normalized_events (" +
                "eventId, providerId, accountId, nativeId, eventFingerprint, eventType, direction, " +
                "amountDecimal, currency, occurredAtText, status, quality, rawId, documentId, " +
                "sourceRowNumber, importAttemptId, merchant) " +
                "VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)",
            arrayOf(
                id, "CMB", "acct-v12", nativeId, fingerprint, "PAYMENT", "OUT",
                amount, "CNY", occurredAt, "交易成功", "OK", "raw-$id", null,
                null, null, "预约还款",
            ),
        )
    }
}
