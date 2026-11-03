package com.relos.personalfinance

import android.app.Application
import com.relos.personalfinance.data.DeterminationOrigin
import com.relos.personalfinance.data.EventAmountSplitEntity
import com.relos.personalfinance.data.EventCategoryEntity
import com.relos.personalfinance.data.EventLinkEntity
import com.relos.personalfinance.data.EventTransferEntity
import com.relos.personalfinance.data.EventValidityEntity
import com.relos.personalfinance.data.FinanceDatabase
import com.relos.personalfinance.data.InvalidTransactionDecision
import com.relos.personalfinance.data.LinkKind
import com.relos.personalfinance.data.LinkOrigin
import com.relos.personalfinance.data.PostingFactResolver
import com.relos.personalfinance.data.ProviderKey
import com.relos.personalfinance.data.SelfTransferDecision
import com.relos.personalfinance.data.TransactionSummaryCalculator
import com.relos.personalfinance.data.ledger.PostingTruth
import com.relos.personalfinance.data.reanalysis.HistoricalReanalysisRepository
import com.relos.personalfinance.data.reanalysis.ReanalysisException
import com.relos.personalfinance.data.reanalysis.ReanalysisModule
import com.relos.personalfinance.data.reanalysis.ReanalysisRequest
import com.relos.personalfinance.importer.ConfirmOutcome
import com.relos.personalfinance.importer.ImportRepository
import com.relos.personalfinance.importer.PrepareOutcome
import com.relos.personalfinance.importer.StatementInput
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
import java.math.BigDecimal

/**
 * v0.14.2 / 规格 S7：**严格财务一致性**验收。
 *
 * 与 V14–V17 的「功能能跑通」不同，这里锁住的是「钱一分不差、撤销一字不差」：
 * - S7.2 真实美团夹具：支付宝「交易关闭」2596.52 + 招行实际扣款 2581.52，净支出必须是 2581.52；
 * - S7.3 撤销必须原样恢复关联的 `createdAtEpochMs` / `isFullRefund`，冲突时不得半恢复，
 *   预览不得永久改库，备份必须与当前库逐行一致；
 * - S7.4 预览金额与实际应用结果必须对「无勾选 / 单选 / 全选」三种组合都一致。
 *
 * 所有账单均为**虚构合成数据**（商户名、金额、单号都不是真实用户的）。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class V18StrictFinancialConsistencyTest {
    private lateinit var context: Application
    private lateinit var db: FinanceDatabase
    private lateinit var sourceDirectory: File
    private lateinit var importer: ImportRepository
    private lateinit var repository: HistoricalReanalysisRepository
    private var now = 1_700_000_000_000L

    @Before
    fun setUp() {
        context = RuntimeEnvironment.getApplication()
        db = FinanceDatabase.inMemory(context)
        sourceDirectory = File(context.cacheDir, "v18-source-${System.nanoTime()}").apply { mkdirs() }
        importer = ImportRepository(db, sourceDirectory) { now }
        repository = HistoricalReanalysisRepository(context, db, now = { now })
    }

    @After
    fun tearDown() {
        db.close()
        sourceDirectory.deleteRecursively()
    }

    /**
     * S7.2：真实美团场景（模式 B）。
     *
     * 支付宝侧那笔 2596.52 是「交易关闭」（用户确实没付出去），招行侧 2581.52 才是真扣款；
     * 旧库里这条招行记录被旧规则标成了「本人互转」，还和支付宝那条建立了自动「同一笔交易」关联。
     * 修复后：支付宝那条保持无效、招行那条计入支出 2581.52、旧关联必须消失。
     */
    @Test
    fun meituanCancelledPaymentAndBankChargeSettleToTheBankAmount() = runBlocking {
        importAlipay(
            listOf(
                AlipayRow(
                    time = "2026-05-01 13:10:32",
                    category = "信用借还",
                    merchant = "美团金融",
                    product = "美团订单-【美团月付】主动还款2026年5月账单",
                    amount = "2596.52",
                    direction = "支出",
                    status = "交易关闭",
                    orderId = "s7-meituan-a",
                ),
            ),
        )
        importCmb(
            listOf(
                CmbRow(
                    date = "2026-05-01",
                    summary = "支付宝支付 招商银行储蓄卡9805",
                    merchant = "（特约）美团",
                    amount = "2581.52",
                    serial = "s7-meituan-b",
                ),
            ),
        )

        val alipay = eventOf("s7-meituan-a")
        val bank = eventOf("s7-meituan-b")

        // 旧库状态：支付宝那条已被用户确认「无效」，招行那条被旧规则标成本人互转，两者还自动关联着。
        db.dao().upsertEventValidity(
            EventValidityEntity(
                eventId = alipay.eventId,
                decision = InvalidTransactionDecision.INVALID.name,
                reason = "用户确认取消支付",
                updatedAtEpochMs = now - 10_000,
                origin = DeterminationOrigin.MANUAL.name,
            ),
        )
        db.dao().upsertEventTransfers(
            listOf(
                EventTransferEntity(
                    eventId = bank.eventId,
                    decision = SelfTransferDecision.SELF.name,
                    updatedAtEpochMs = now - 9_000,
                    origin = DeterminationOrigin.LEGACY_UNKNOWN.name,
                ),
            ),
        )
        db.dao().upsertEventCategories(
            listOf(
                EventCategoryEntity(
                    eventId = alipay.eventId,
                    categoryId = "CREDIT_REPAYMENT",
                    updatedAtEpochMs = now - 8_000,
                    origin = DeterminationOrigin.MANUAL.name,
                ),
            ),
        )
        // 历史拆分：修复时必须保留（只是不计入消费统计）。
        db.dao().upsertSplits(
            listOf(
                EventAmountSplitEntity(
                    splitId = "s7-split-1",
                    eventId = alipay.eventId,
                    categoryId = "CREDIT_REPAYMENT",
                    amountDecimal = "2596.52",
                    note = "历史拆分",
                    position = 0,
                    updatedAtEpochMs = now - 7_500,
                ),
            ),
        )
        val legacyLinkCreatedAt = now - 7_000
        db.dao().insertEventLink(
            EventLinkEntity(
                linkId = "s7-legacy-same",
                kind = LinkKind.SAME_TRANSACTION.name,
                primaryEventId = alipay.eventId,
                secondaryEventId = bank.eventId,
                createdAtEpochMs = legacyLinkCreatedAt,
                isFullRefund = true,
                origin = LinkOrigin.AUTO.name,
            ),
        )
        assertEquals("旧状态下两笔都不计入支出", 0, personalExpense().compareTo(BigDecimal.ZERO))

        val plan = repository.preview(ReanalysisRequest(modules = ReanalysisModule.ALL))
        val transferChange = plan.changes.single { it.changeKind == "SELF_TRANSFER_TO_NOT_SELF" }
        assertEquals(bank.eventId, transferChange.eventIds.single())
        val linkChange = plan.changes.single { it.changeKind == "RECONCILE_CROSS_SOURCE_LINKS" }
        assertTrue(
            "旧关联必须被重算识别为「要删掉的关联」：${linkChange.reasonCodes}",
            linkChange.reasonCodes.any { it.startsWith("CROSS_SOURCE_LINKS_REMOVED=") },
        )

        val applied = repository.apply(plan, setOf(transferChange.changeId, linkChange.changeId))
        assertEquals(2, applied.applied)
        assertEquals(
            "净支出必须是银行真正扣的 2581.52（支付宝那条只是关闭，不重复计入）",
            0,
            personalExpense().compareTo(BigDecimal("2581.52")),
        )
        assertTrue("旧自动关联必须被清掉", db.dao().allEventLinks().isEmpty())
        assertEquals(
            "用户确认的「无效」决定不能被重算覆盖",
            InvalidTransactionDecision.INVALID.name,
            db.dao().eventValidity(alipay.eventId)?.decision,
        )
        assertEquals(
            "用户手动分类不能被重算覆盖",
            "CREDIT_REPAYMENT",
            db.dao().eventsCategoriesOf(listOf(alipay.eventId)).single().categoryId,
        )
        assertEquals(
            "支付宝那条的拆分也必须原样保留（只是不计入消费统计）",
            1,
            db.dao().splitsForEvent(alipay.eventId).size,
        )
        assertEquals(
            "招行这条必须是「已发生 + 不是本人互转」",
            SelfTransferDecision.NOT_SELF.name,
            db.dao().eventTransfersOf(listOf(bank.eventId)).single().decision,
        )
        val bankPosting = PostingFactResolver.resolve(
            db.dao().reconciledSummaryRowsFlow(null, null, null, "", null, null, null, null, false, false, 0, 0)
                .first()
                .single { it.eventId == bank.eventId },
        )
        assertEquals("招行流水「未知」状态即已扣款", PostingTruth.POSTED, bankPosting.truth)

        // S7.2 第 6 条：修好之后再次重算，不能又提出同样的错误建议。
        val again = repository.preview(ReanalysisRequest(modules = ReanalysisModule.ALL))
        assertTrue(
            "修好之后不应再提议把招行改回不是互转：${again.changes.map { it.changeKind }}",
            again.changes.none { it.changeKind == "SELF_TRANSFER_TO_NOT_SELF" },
        )
        assertTrue(
            "修好之后不应再提议删关联：${again.changes.map { it.reasonCodes }}",
            again.changes.none { change ->
                change.changeKind == "RECONCILE_CROSS_SOURCE_LINKS" &&
                    change.reasonCodes.any { it.startsWith("CROSS_SOURCE_LINKS_REMOVED=") }
            },
        )

        // S7.3 第 2 条：撤销必须原样写回创建时间与「全额退款」属性。
        val restored = repository.restore(applied.operationId)
        assertTrue("撤销应成功：${restored.message}", restored.restored >= 2)
        val back = db.dao().allEventLinks().single()
        assertEquals("s7-legacy-same", back.linkId)
        assertEquals(legacyLinkCreatedAt, back.createdAtEpochMs)
        assertTrue("isFullRefund 必须原样恢复，不能固定成 false", back.isFullRefund)
        assertEquals(LinkOrigin.AUTO.name, back.origin)
        assertEquals(
            "撤销后旧决定必须回到 SELF",
            SelfTransferDecision.SELF.name,
            db.dao().eventTransfersOf(listOf(bank.eventId)).single().decision,
        )
        assertEquals(0, personalExpense().compareTo(BigDecimal.ZERO))
    }

    /** S7.3 第 4 条：撤销前若这条经济关系已被人工重新建立，必须整单拒绝，不能半恢复。 */
    @Test
    fun restoreRefusesWhenTheRelationWasManuallyRecreated() = runBlocking {
        importAlipay(
            listOf(
                AlipayRow(
                    time = "2026-05-02 10:00:00",
                    category = "信用借还",
                    merchant = "美团金融",
                    product = "美团订单-【美团月付】主动还款2026年5月账单",
                    amount = "2596.52",
                    direction = "支出",
                    status = "交易关闭",
                    orderId = "s7b-meituan-a",
                ),
            ),
        )
        importCmb(
            listOf(
                CmbRow(
                    date = "2026-05-02",
                    summary = "支付宝支付 招商银行储蓄卡9805",
                    merchant = "（特约）美团",
                    amount = "2581.52",
                    serial = "s7b-meituan-b",
                ),
            ),
        )
        val alipay = eventOf("s7b-meituan-a")
        val bank = eventOf("s7b-meituan-b")
        db.dao().insertEventLink(
            EventLinkEntity(
                linkId = "s7b-legacy-same",
                kind = LinkKind.SAME_TRANSACTION.name,
                primaryEventId = alipay.eventId,
                secondaryEventId = bank.eventId,
                createdAtEpochMs = now - 1_000,
                isFullRefund = false,
                origin = LinkOrigin.AUTO.name,
            ),
        )

        val plan = repository.preview(ReanalysisRequest(modules = ReanalysisModule.ALL))
        val linkChange = plan.changes.single { it.changeKind == "RECONCILE_CROSS_SOURCE_LINKS" }
        val applied = repository.apply(plan, setOf(linkChange.changeId))
        assertEquals(1, applied.applied)
        assertTrue(db.dao().allEventLinks().isEmpty())

        // 修复之后用户又手动把这条关系建了回来。
        db.dao().insertEventLink(
            EventLinkEntity(
                linkId = "s7b-manual-recreated",
                kind = LinkKind.SAME_TRANSACTION.name,
                primaryEventId = alipay.eventId,
                secondaryEventId = bank.eventId,
                createdAtEpochMs = now,
                isFullRefund = false,
                origin = LinkOrigin.MANUAL.name,
            ),
        )

        val error = runCatching { repository.restore(applied.operationId) }.exceptionOrNull()
        assertTrue("必须拒绝撤销：$error", error is ReanalysisException)
        assertEquals("RESTORE_CONFLICT", (error as ReanalysisException).reasonCode)
        assertEquals("冲突时不得半恢复", 1, db.dao().allEventLinks().size)
        assertEquals("s7b-manual-recreated", db.dao().allEventLinks().single().linkId)
    }

    /** S7.3 第 5 条：预览只读，不得留下任何决定或关联。 */
    @Test
    fun previewNeverWritesDecisionsOrLinks() = runBlocking {
        importAlipay(
            listOf(
                AlipayRow(
                    time = "2026-05-03 09:00:00",
                    category = "餐饮美食",
                    merchant = "示例小馆",
                    product = "",
                    amount = "32.00",
                    direction = "支出",
                    status = "交易成功",
                    orderId = "s7c-food",
                ),
                AlipayRow(
                    time = "2026-05-03 12:00:00",
                    category = "餐饮美食",
                    merchant = "示例小馆",
                    product = "",
                    amount = "32.00",
                    direction = "支出",
                    status = "交易成功",
                    orderId = "s7c-food-twin",
                ),
            ),
        )
        val ids = events().map { it.eventId }
        val linksBefore = db.dao().allEventLinks()
        val validityBefore = db.dao().allEventValidity()
        val transfersBefore = db.dao().eventTransfersOf(ids)

        val plan = repository.preview(ReanalysisRequest(modules = ReanalysisModule.ALL))
        assertTrue("这个夹具应当有可预览的改动", plan.changes.isNotEmpty())

        assertEquals("预览不得写关联", linksBefore, db.dao().allEventLinks())
        assertEquals("预览不得写有效性决定", validityBefore, db.dao().allEventValidity())
        assertEquals("预览不得写互转决定", transfersBefore, db.dao().eventTransfersOf(ids))
    }

    /** S7.3 第 7 条：备份必须与当前库逐行一致，否则应用前就要拒绝。 */
    @Test
    fun applyRefusesWhenTheBackupDoesNotMatchTheDatabase() = runBlocking {
        importAlipay(
            listOf(
                AlipayRow(
                    time = "2026-05-04 09:00:00",
                    category = "餐饮美食",
                    merchant = "示例小馆",
                    product = "",
                    amount = "32.00",
                    direction = "支出",
                    status = "交易成功",
                    orderId = "s7d-food",
                ),
                AlipayRow(
                    time = "2026-05-04 10:00:00",
                    category = "信用借还",
                    merchant = "示例便利店",
                    product = "",
                    amount = "8.50",
                    direction = "支出",
                    status = "交易成功",
                    orderId = "s7d-shop",
                ),
            ),
        )
        val food = eventOf("s7d-food")
        val shop = eventOf("s7d-shop")
        // 先造一条人工决定（内容核对要用它），再把「旧规则 SELF」写成待修复项。
        db.dao().upsertEventValidity(
            EventValidityEntity(
                eventId = food.eventId,
                decision = InvalidTransactionDecision.INVALID.name,
                reason = "旧原因",
                updatedAtEpochMs = now - 3_000,
                origin = DeterminationOrigin.MANUAL.name,
            ),
        )
        db.dao().upsertEventTransfers(
            listOf(
                EventTransferEntity(
                    eventId = shop.eventId,
                    decision = SelfTransferDecision.SELF.name,
                    updatedAtEpochMs = now - 2_000,
                    origin = DeterminationOrigin.LEGACY_UNKNOWN.name,
                ),
            ),
        )

        val realBackup = HistoricalReanalysisRepository.FileReanalysisBackup(context, db)
        val staleSnapshot = realBackup.createSnapshot("s7-stale")
        assertTrue("备份必须真的写出来", staleSnapshot.isNotBlank())
        // 备份之后又改了一条决定的「原因」（行数、时间戳都不变 → 库指纹不变，但内容变了）。
        db.dao().upsertEventValidity(
            EventValidityEntity(
                eventId = food.eventId,
                decision = InvalidTransactionDecision.INVALID.name,
                reason = "改过的原因",
                updatedAtEpochMs = now - 3_000,
                origin = DeterminationOrigin.MANUAL.name,
            ),
        )

        val staleRepository = HistoricalReanalysisRepository(
            context,
            db,
            backup = object : HistoricalReanalysisRepository.ReanalysisBackup {
                override suspend fun createSnapshot(planId: String): String = staleSnapshot
                override fun snapshotPath(planId: String): String = staleSnapshot
                override suspend fun verifySnapshot(path: String): String? = realBackup.verifySnapshot(path)
            },
            now = { now },
        )
        val plan = staleRepository.preview(ReanalysisRequest(modules = ReanalysisModule.ALL))
        val transferChange = plan.changes.single { it.changeKind == "SELF_TRANSFER_TO_NOT_SELF" }
        val error = runCatching { staleRepository.apply(plan, setOf(transferChange.changeId)) }.exceptionOrNull()
        assertTrue("备份内容不一致必须拒绝应用：$error", error is ReanalysisException)
        assertEquals("BACKUP_FAILED", (error as ReanalysisException).reasonCode)
        assertTrue(
            "错误信息要说明是内容不一致：${error.message}",
            error.message.orEmpty().contains("不一致"),
        )
        assertEquals(
            "拒绝后不得写入任何决定",
            SelfTransferDecision.SELF.name,
            db.dao().eventTransfersOf(listOf(shop.eventId)).single().decision,
        )
    }

    /** S7.4：预览金额与实际结果对「无勾选 / 单选 / 全选」都必须一致。 */
    @Test
    fun previewSummaryMatchesTheActualResultForEverySelection() = runBlocking {
        importAlipay(
            listOf(
                AlipayRow(
                    time = "2026-05-05 09:00:00",
                    category = "餐饮美食",
                    merchant = "示例小馆",
                    product = "",
                    amount = "32.00",
                    direction = "支出",
                    status = "交易成功",
                    orderId = "s7e-food",
                ),
                AlipayRow(
                    time = "2026-05-05 10:00:00",
                    category = "日用百货",
                    merchant = "示例便利店",
                    product = "",
                    amount = "20.00",
                    direction = "支出",
                    status = "交易成功",
                    orderId = "s7e-shop",
                ),
            ),
        )
        val food = eventOf("s7e-food")
        val shop = eventOf("s7e-shop")
        // 旧库把两笔都误标成「无效」（用户后来其实确认过它们真的发生了）。
        listOf(food, shop).forEach { row ->
            db.dao().upsertEventValidity(
                EventValidityEntity(
                    eventId = row.eventId,
                    decision = InvalidTransactionDecision.INVALID.name,
                    reason = "历史误标",
                    updatedAtEpochMs = now - 1_000,
                    origin = DeterminationOrigin.MANUAL.name,
                ),
            )
        }
        val invalidExpense = personalExpense()
        assertEquals("旧状态（两笔都标无效）应为 0，实际 $invalidExpense", 0, invalidExpense.compareTo(BigDecimal.ZERO))

        val plan = repository.preview(ReanalysisRequest(modules = ReanalysisModule.ALL))
        val foodChange = plan.changes.single { food.eventId in it.eventIds }
        val shopChange = plan.changes.single { shop.eventId in it.eventIds }
        assertEquals(2, plan.changes.count { it.changeKind == "RESTORE_VALID" })

        fun previewOf(vararg ids: String): BigDecimal =
            runBlocking { repository.previewSummary(plan.planId, ids.toSet()) }
                .personalExpenseDecimal
                .let(::BigDecimal)

        assertEquals("无勾选时预览必须等于当前状态", 0, previewOf().compareTo(BigDecimal.ZERO))
        assertEquals("只勾第一笔", 0, previewOf(foodChange.changeId).compareTo(BigDecimal("32.00")))
        assertEquals("只勾第二笔", 0, previewOf(shopChange.changeId).compareTo(BigDecimal("20.00")))
        assertEquals(
            "全选",
            0,
            previewOf(foodChange.changeId, shopChange.changeId).compareTo(BigDecimal("52.00")),
        )

        val applied = repository.apply(plan, setOf(foodChange.changeId))
        assertEquals(1, applied.applied)
        assertEquals(
            "实际应用结果必须与预览完全一致",
            0,
            personalExpense().compareTo(previewOf(foodChange.changeId)),
        )
        assertEquals(0, personalExpense().compareTo(BigDecimal("32.00")))

        val restored = repository.restore(applied.operationId)
        assertTrue("撤销应成功：${restored.message}", restored.restored >= 1)
        assertEquals("撤销后回到旧状态", 0, personalExpense().compareTo(BigDecimal.ZERO))

        val second = repository.preview(ReanalysisRequest(modules = ReanalysisModule.ALL))
        val all = second.changes.filter { it.changeKind == "RESTORE_VALID" }.map { it.changeId }.toSet()
        val expected = repository.previewSummary(second.planId, all).personalExpenseDecimal.let(::BigDecimal)
        val appliedAll = repository.apply(second, all)
        assertEquals(2, appliedAll.applied)
        assertEquals("全选时预览也必须与实际一致", 0, personalExpense().compareTo(expected))
        assertEquals(0, personalExpense().compareTo(BigDecimal("52.00")))
    }

    // ------------------------------------------------------------- 辅助

    private suspend fun personalExpense(): BigDecimal {
        val rows = db.dao().reconciledSummaryRowsFlow(null, null, null, "", null, null, null, null, false, false, 0, 0).first()
        val summary = TransactionSummaryCalculator.calculate(
            rows,
            excludeSelfTransfers = true,
            refunds = db.dao().refundLinkRows(),
        )
        return summary.currencies.firstOrNull { it.currency == "CNY" }?.expenseDecimal?.let(::BigDecimal)
            ?: BigDecimal.ZERO
    }

    private suspend fun events() = db.dao().recentEventsWithProvenance(200).first()

    private suspend fun eventOf(orderId: String) = events().single { it.nativeId == orderId }

    private fun importAlipay(rows: List<AlipayRow>): Unit = runBlocking {
        val header = "交易时间,交易分类,交易对方,商品说明,金额,收/支,交易状态,交易订单号,支付方式,备注"
        val bytes = buildString {
            appendLine(header)
            rows.forEach { row ->
                appendLine(
                    "${row.time},${row.category},${row.merchant},${row.product},${row.amount}," +
                        "${row.direction},${row.status},${row.orderId},余额宝,",
                )
            }
        }.trimEnd().toByteArray()
        confirmImport(ProviderKey.ALIPAY, bytes, "v18-alipay-${System.nanoTime()}.csv")
    }

    private fun importCmb(rows: List<CmbRow>): Unit = runBlocking {
        val header = "交易日期,摘要,交易对方,借方金额,贷方金额,币种,流水号"
        val bytes = buildString {
            appendLine("招商银行虚构回归样例：仅用于严格一致性测试")
            appendLine(header)
            rows.forEach { row ->
                appendLine("${row.date},${row.summary},${row.merchant},${row.amount},,人民币,${row.serial}")
            }
        }.trimEnd().toByteArray()
        confirmImport(ProviderKey.CMB, bytes, "v18-cmb-${System.nanoTime()}.csv")
    }

    private suspend fun confirmImport(provider: ProviderKey, bytes: ByteArray, name: String) {
        val prepared = importer.prepare(provider, StatementInput(name, bytes))
        val ready = prepared as PrepareOutcome.Ready
        val confirmed = importer.confirm(ready.preview.attemptId)
        assertNotNull("确认导入必须有结果", confirmed)
        assertTrue("确认导入应成功：$confirmed", confirmed is ConfirmOutcome.Committed)
        now += 1_000
    }

    private data class AlipayRow(
        val time: String,
        val category: String,
        val merchant: String,
        val product: String,
        val amount: String,
        val direction: String,
        val status: String,
        val orderId: String,
    )

    private data class CmbRow(
        val date: String,
        val summary: String,
        val merchant: String,
        val amount: String,
        val serial: String,
    )
}
