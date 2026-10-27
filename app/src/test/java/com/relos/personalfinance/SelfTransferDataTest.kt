package com.relos.personalfinance

import android.app.Application
import com.relos.personalfinance.data.CategoryOrigin
import com.relos.personalfinance.data.DataQuality
import com.relos.personalfinance.data.EventWithProvenance
import com.relos.personalfinance.data.FinanceDatabase
import com.relos.personalfinance.data.ProviderKey
import com.relos.personalfinance.data.SelfTransferDecision
import com.relos.personalfinance.data.SelfTransferRules
import com.relos.personalfinance.data.TransactionCategory
import com.relos.personalfinance.data.TransactionRepository
import com.relos.personalfinance.importer.ConfirmOutcome
import com.relos.personalfinance.importer.ImportRepository
import com.relos.personalfinance.importer.PrepareOutcome
import com.relos.personalfinance.importer.StatementInput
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
 * v0.4「本人账户互转」数据契约测试（真实 SQLite / Robolectric API 34）。
 *
 * 覆盖：手动决定 SELF / NOT_SELF / 清除的持久化、两条列表投影都带出决定、
 * 决定与用途分类互不影响、重复导入 / 元数据补齐 / 重开数据库后仍然保留、
 * 保守提示规则只认明确的本人账户线索，且提示本身绝不写库、绝不排除统计。
 *
 * 全部账单样本为**虚构**合成数据（"本人账户 示例用户" 这类占位文本），
 * 不代表任何真实账户或银行接口验证。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class SelfTransferDataTest {
    private lateinit var context: Application
    private lateinit var db: FinanceDatabase
    private lateinit var sourceDirectory: File
    private lateinit var importer: ImportRepository
    private lateinit var transactions: TransactionRepository
    private var now = 1_700_000_000_000L

    @Before
    fun setUp() {
        context = RuntimeEnvironment.getApplication()
        db = FinanceDatabase.inMemory(context)
        sourceDirectory = File(context.cacheDir, "v04-self-${System.nanoTime()}").apply { mkdirs() }
        importer = ImportRepository(db, sourceDirectory) { now }
        transactions = TransactionRepository(db)
    }

    @After
    fun tearDown() {
        db.close()
        sourceDirectory.deleteRecursively()
    }

    // ------------------------------------------------- 手动决定：写入 / 清除

    @Test
    fun selfDecisionIsVisibleInBothListProjectionsAndCanBeCleared() = runBlocking {
        importCsv(wechatCsv(defaultRows))
        val target = events().single { it.merchant == "本人账户 示例用户" }
        assertNull("新记录必须是未决定", target.selfTransferDecision)

        transactions.setSelfTransfer(target.eventId, SelfTransferDecision.SELF)

        // 两条列表投影（recentEventsWithProvenance / transactionsFlow）都必须带出决定。
        assertEquals(
            SelfTransferDecision.SELF.name,
            db.dao().recentEventsWithProvenance(50).first().single { it.eventId == target.eventId }
                .selfTransferDecision,
        )
        assertEquals(
            SelfTransferDecision.SELF.name,
            events().single { it.eventId == target.eventId }.selfTransferDecision,
        )
        assertEquals(1, db.dao().eventTransferCount())
        assertEquals(SelfTransferDecision.SELF.name, db.dao().eventTransfer(target.eventId)!!.decision)
        // 时间戳由仓库自身的时钟写入（真实毫秒），只校验已写入，不假设测试时钟。
        assertTrue(db.dao().eventTransfer(target.eventId)!!.updatedAtEpochMs > 0)

        // 显式否认：覆盖同一行，不产生第二行。
        transactions.setSelfTransfer(target.eventId, SelfTransferDecision.NOT_SELF)
        assertEquals(SelfTransferDecision.NOT_SELF.name, events().single { it.eventId == target.eventId }.selfTransferDecision)
        assertEquals(1, db.dao().eventTransferCount())

        // 清除：回到未决定。
        transactions.setSelfTransfer(target.eventId, null)
        assertNull(events().single { it.eventId == target.eventId }.selfTransferDecision)
        assertEquals(0, db.dao().eventTransferCount())
    }

    @Test
    fun decisionOnUnknownEventIdCreatesNoRow() = runBlocking {
        importCsv(wechatCsv(defaultRows))

        transactions.setSelfTransfer("does-not-exist", SelfTransferDecision.SELF)

        assertEquals(0, db.dao().eventTransferCount())
        assertEquals(defaultRows.size, db.dao().eventCount())
    }

    @Test
    fun decisionDoesNotTouchPurposeCategoryOrFinancialFields() = runBlocking {
        importCsv(wechatCsv(defaultRows))
        val before = events().single { it.merchant == "本人账户 示例用户" }
        val entityBefore = db.dao().eventsOnce(50).single { it.eventId == before.eventId }

        transactions.setSelfTransfer(before.eventId, SelfTransferDecision.SELF)

        val after = events().single { it.eventId == before.eventId }
        val entityAfter = db.dao().eventsOnce(50).single { it.eventId == before.eventId }

        // 用途/分类：标记前后完全一致（不会把用途改成 TRANSFER，也不改手动分类）。
        assertEquals(before.effectiveCategory, after.effectiveCategory)
        assertEquals(before.effectiveCategoryOrigin, after.effectiveCategoryOrigin)
        assertEquals(before.suggestedCategory, after.suggestedCategory)
        assertEquals(before.manualCategory, after.manualCategory)
        assertEquals(TransactionCategory.TRANSFER.name, after.effectiveCategory)

        // 财务字段与证据关联：一律不动。
        assertEquals(entityBefore.eventFingerprint, entityAfter.eventFingerprint)
        assertEquals(entityBefore.amountDecimal, entityAfter.amountDecimal)
        assertEquals(entityBefore.occurredAtText, entityAfter.occurredAtText)
        assertEquals(entityBefore.direction, entityAfter.direction)
        assertEquals(entityBefore.currency, entityAfter.currency)
        assertEquals(entityBefore.status, entityAfter.status)
        assertEquals(entityBefore.rawId, entityAfter.rawId)
        assertEquals(entityBefore.documentId, entityAfter.documentId)
        assertEquals(entityBefore.sourceRowNumber, entityAfter.sourceRowNumber)
        assertEquals(entityBefore.metadataVersion, entityAfter.metadataVersion)
    }

    @Test
    fun manualCategoryChangeDoesNotClearDecision() = runBlocking {
        importCsv(wechatCsv(defaultRows))
        val target = events().single { it.merchant == "本人账户 示例用户" }
        transactions.setSelfTransfer(target.eventId, SelfTransferDecision.SELF)

        transactions.setCategory(target.eventId, TransactionCategory.INVESTMENT)

        val after = events().single { it.eventId == target.eventId }
        assertEquals(SelfTransferDecision.SELF.name, after.selfTransferDecision)
        assertEquals(TransactionCategory.INVESTMENT.name, after.manualCategory)
        assertEquals(TransactionCategory.INVESTMENT.name, after.effectiveCategory)
        assertEquals(CategoryOrigin.MANUAL, after.effectiveCategoryOrigin)
    }

    @Test
    fun bulkCategoryAndSelfTransferApplyOnlyToExactMerchantAndCanBeCleared() = runBlocking {
        val rows = defaultRows + Row("2026-10-04 12:00:00", "示例面馆", "18.00", "wx-food-2", transactionType = "商户消费", status = "支付成功")
        importCsv(wechatCsv(rows))

        transactions.setCategoryForMerchant("示例面馆", TransactionCategory.SHOPPING)
        val foodRows = events().filter { it.merchant == "示例面馆" }
        assertEquals(2, foodRows.size)
        assertTrue(foodRows.all { it.effectiveCategory == TransactionCategory.SHOPPING.name })
        assertEquals(2, db.dao().eventCategoryCount())
        assertEquals(TransactionCategory.TRANSFER.name, events().single { it.merchant == "本人账户 示例用户" }.effectiveCategory)

        transactions.setSelfTransferForMerchant("示例面馆", SelfTransferDecision.NOT_SELF)
        assertEquals(2, events().count { it.merchant == "示例面馆" && it.selfTransferDecision == SelfTransferDecision.NOT_SELF.name })
        assertEquals(2, db.dao().eventTransferCount())

        transactions.setCategoryForMerchant("示例面馆", null)
        transactions.setSelfTransferForMerchant("示例面馆", null)
        assertTrue(events().filter { it.merchant == "示例面馆" }.all { it.manualCategory == null && it.selfTransferDecision == null })
        assertEquals(0, db.dao().eventCategoryCount())
        assertEquals(0, db.dao().eventTransferCount())
    }

    @Test
    fun decisionSurvivesReimportMetadataBackfillAndDatabaseReopen() = runBlocking {
        val name = "self-transfer-${System.nanoTime()}.db"
        val fileDb = FinanceDatabase.open(context, name)
        try {
            val fileImporter = ImportRepository(fileDb, sourceDirectory) { now }
            val fileTransactions = TransactionRepository(fileDb)
            val prepared = fileImporter.prepare(
                ProviderKey.WECHAT,
                StatementInput("self_v04.csv", wechatCsv(defaultRows)),
            ) as PrepareOutcome.Ready
            assertTrue(fileImporter.confirm(prepared.preview.attemptId) is ConfirmOutcome.Committed)
            val target = fileDb.dao().transactionsFlow(null, null, null, "", 50).first()
                .single { it.merchant == "本人账户 示例用户" }
            fileTransactions.setSelfTransfer(target.eventId, SelfTransferDecision.SELF)

            // 1) 重复导入同一份文件：不新增事件，也不清除决定。
            val again = fileImporter.prepare(
                ProviderKey.WECHAT,
                StatementInput("self_v04.csv", wechatCsv(defaultRows)),
            ) as PrepareOutcome.Ready
            fileImporter.confirm(again.preview.attemptId)
            assertEquals(defaultRows.size, fileDb.dao().eventCount())
            assertEquals(1, fileDb.dao().eventTransferCount())

            // 2) 模拟 v0.3 升级上来的行，再跑元数据补齐：只写展示字段，决定保留。
            fileDb.openHelper.writableDatabase.execSQL(
                "UPDATE normalized_events SET merchant = '', product = '', note = '', paymentMethod = '', " +
                    "transactionType = '', sourceCategory = '', suggestedCategory = 'UNCATEGORIZED', " +
                    "categoryOrigin = 'NONE', metadataVersion = 0",
            )
            assertEquals(defaultRows.size, fileTransactions.enrichStoredTransactions().updatedEvents)
            assertEquals(1, fileDb.dao().eventTransferCount())
        } finally {
            fileDb.close()
        }

        // 3) 重新打开数据库（进程重启等价）：决定仍在。
        val reopened = FinanceDatabase.open(context, name)
        try {
            val event = reopened.dao().transactionsFlow(null, null, null, "", 50).first()
                .single { it.merchant == "本人账户 示例用户" }
            assertEquals(SelfTransferDecision.SELF.name, event.selfTransferDecision)
            assertEquals(1, reopened.dao().eventTransferCount())
            // 补齐后用途分类仍是账单/规则给的值，不被标记影响。
            assertEquals(TransactionCategory.TRANSFER.name, event.effectiveCategory)
        } finally {
            reopened.close()
        }
    }

    // --------------------------------------------------------- 提示规则（保守）

    @Test
    fun suggestionOnlyForExplicitOwnAccountHints() = runBlocking {
        importCsv(wechatCsv(defaultRows))
        val undecided = events().associateBy { it.merchant }

        // 明确线索：给出简短中文理由（提示，不是决定），且只描述原文、要求用户确认归属。
        val own = undecided.getValue("本人账户 示例用户")
        assertEquals("账单提到本人账户，需确认账户归属", SelfTransferRules.suggestion(own))
        assertEquals("账单提到同名账户，需确认账户归属", SelfTransferRules.suggestionForText("同名账户"))
        assertEquals("账单包含「转给自己」，需确认账户归属", SelfTransferRules.suggestionForText("转账", "转给自己"))
        assertEquals("账单包含零钱提现，需确认账户归属", SelfTransferRules.suggestionForText("零钱提现"))
        assertEquals("账单包含零钱充值，需确认账户归属", SelfTransferRules.suggestionForText("零钱充值"))
        assertEquals("账单包含余额宝转入/转出，需确认账户归属", SelfTransferRules.suggestionForText("转入余额宝"))
        assertEquals("账单包含余额宝转入/转出，需确认账户归属", SelfTransferRules.suggestionForText("余额宝转出"))

        // 理由不得把线索说成已验证的账户归属：每条都必须要求用户确认。
        listOf("本人账户", "同名账户", "转给自己", "零钱提现", "零钱充值", "余额宝转入").forEach { text ->
            val reason = SelfTransferRules.suggestionForText(text)!!
            assertTrue("理由应要求确认归属：$reason", reason.contains("需确认账户归属"))
            assertTrue("理由不应断言已是本人银行卡：$reason", !reason.contains("本人银行卡"))
        }

        // 不是证据：普通转账、支付宝扣款、话费充值、单纯相同金额/时间/商户名。
        assertNull(SelfTransferRules.suggestionForText("转账"))
        assertNull(SelfTransferRules.suggestionForText("支付宝扣款"))
        assertNull(SelfTransferRules.suggestionForText("话费充值"))
        assertNull(SelfTransferRules.suggestionForText("提现"))
        assertNull(SelfTransferRules.suggestionForText("充值"))
        assertNull(SelfTransferRules.suggestionForText("示例用户"))
        assertNull(SelfTransferRules.suggestionForText(""))
        // 账单里的普通转账（交易对方是他人）没有提示。
        assertNull(SelfTransferRules.suggestion(undecided.getValue("张三")))
    }

    @Test
    fun suggestionIsSuppressedOnceUserDecided() = runBlocking {
        importCsv(wechatCsv(defaultRows))
        val target = events().single { it.merchant == "本人账户 示例用户" }
        assertNotNull(SelfTransferRules.suggestion(target))

        // 用户明确否认：不再提示。
        transactions.setSelfTransfer(target.eventId, SelfTransferDecision.NOT_SELF)
        assertNull(SelfTransferRules.suggestion(events().single { it.eventId == target.eventId }))

        // 清除决定后提示可以再次出现（仍未决定）。
        transactions.setSelfTransfer(target.eventId, null)
        assertNotNull(SelfTransferRules.suggestion(events().single { it.eventId == target.eventId }))

        // 用户确认 SELF：也不再提示。
        transactions.setSelfTransfer(target.eventId, SelfTransferDecision.SELF)
        assertNull(SelfTransferRules.suggestion(events().single { it.eventId == target.eventId }))
    }

    @Test
    fun suggestionNeverWritesDecisionNorExcludesAnything() = runBlocking {
        importCsv(wechatCsv(defaultRows))
        val all = events()
        all.forEach { assertNotNull(it.merchant) }

        // 反复计算提示：不写任何决定行。
        repeat(3) { all.forEach { event -> SelfTransferRules.suggestion(event) } }
        assertEquals(0, db.dao().eventTransferCount())

        val summary = transactions.observeSummary(null, null, null, "", excludeSelfTransfers = true).first()
        // 有提示但没有确认：全部按普通流水计入，不被排除。
        assertEquals(defaultRows.size, summary.matchingCount)
        assertEquals(0, summary.excludedSelfTransferCount)
        assertEquals(defaultRows.size, summary.includedCount)
        assertEquals(0, summary.excludedUncertainCount)
    }

    @Test
    fun decisionIdsAreStableAndUnknownValuesMeanUndecided() {
        assertEquals(SelfTransferDecision.SELF, SelfTransferDecision.fromIdOrNull("SELF"))
        assertEquals(SelfTransferDecision.NOT_SELF, SelfTransferDecision.fromIdOrNull("NOT_SELF"))
        assertNull(SelfTransferDecision.fromIdOrNull(null))
        assertNull(SelfTransferDecision.fromIdOrNull(""))
        assertNull(SelfTransferDecision.fromIdOrNull("TRANSFER"))
        // 决定不是用途分类：不得出现「把 TRANSFER 当本人互转」的隐式映射。
        assertNull(TransactionCategory.entries.firstOrNull { it.name == "SELF_TRANSFER" })
    }

    @Test
    fun undecidedEventKeepsNullDecisionFieldForDemoCompatibility() {
        val sample = EventWithProvenance(
            eventId = "demo", providerId = "WECHAT", occurredAtText = "2026-10-26 16:00:00",
            direction = "OUT", amountDecimal = "15.00", currency = "CNY", status = "支付成功",
            eventType = "TRANSACTION", quality = DataQuality.AUTHORITATIVE_UNRECONCILED.name,
            nativeId = null, documentId = null, sourceRowNumber = null, fileName = null,
            fileSha256 = null, rowParserVersion = null,
        )
        assertNull(sample.selfTransferDecision)
        assertNull(SelfTransferRules.suggestion(sample))
    }

    // --------------------------------------------------------------- 辅助

    private data class Row(
        val time: String,
        val merchant: String,
        val amount: String,
        val orderId: String,
        val transactionType: String = "转账",
        val direction: String = "支出",
        val status: String = "转账成功",
        val product: String = "",
    )

    /**
     * 四行虚构合成账单：
     * - 本人账户转账（明确线索）；
     * - 转给他人的普通转账（同一金额/同一时间也不构成本人互转证据）；
     * - 一笔消费；
     * - 一笔收入。
     */
    private val defaultRows = listOf(
        Row("2026-10-01 09:00:00", "本人账户 示例用户", "100.00", "wx-self-1"),
        Row("2026-10-01 09:00:00", "张三", "100.00", "wx-other-1"),
        Row("2026-10-02 12:00:00", "示例面馆", "32.00", "wx-food-1", transactionType = "商户消费", status = "支付成功"),
        Row(
            "2026-10-03 18:00:00", "示例公司", "5000.00", "wx-income-1",
            transactionType = "转账", direction = "收入", status = "已收钱",
        ),
    )

    private fun wechatCsv(rows: List<Row>): ByteArray {
        val header = "交易时间,交易类型,交易对方,商品,收/支,金额(元),支付方式,当前状态,交易单号,备注"
        return buildString {
            appendLine(header)
            rows.forEach { row ->
                appendLine(
                    "${row.time},${row.transactionType},${row.merchant},${row.product},${row.direction}," +
                        "${row.amount},零钱,${row.status},${row.orderId},",
                )
            }
        }.trimEnd().toByteArray()
    }

    private fun importCsv(bytes: ByteArray): Unit = runBlocking {
        val prepared = importer.prepare(ProviderKey.WECHAT, StatementInput("self_v04.csv", bytes))
        val ready = prepared as PrepareOutcome.Ready
        val confirmed = importer.confirm(ready.preview.attemptId)
        assertTrue("确认导入应成功：$confirmed", confirmed is ConfirmOutcome.Committed)
        now += 1_000
    }

    private suspend fun events(): List<EventWithProvenance> =
        db.dao().transactionsFlow(null, null, null, "", 100).first()
}
