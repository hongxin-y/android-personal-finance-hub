package com.relos.personalfinance

import androidx.test.core.app.ApplicationProvider
import com.relos.personalfinance.data.CapitalRuleCatalog
import com.relos.personalfinance.data.CapitalRuleCategory
import com.relos.personalfinance.data.CapitalRuleField
import com.relos.personalfinance.data.CapitalRuleSource
import com.relos.personalfinance.data.CapitalTransferRules
import com.relos.personalfinance.data.FinanceDatabase
import com.relos.personalfinance.data.ProviderKey
import com.relos.personalfinance.data.RefundVisibility
import com.relos.personalfinance.data.RuleDiagnosisRepository
import com.relos.personalfinance.data.SelfTransferDecision
import com.relos.personalfinance.data.TransactionRepository
import com.relos.personalfinance.data.TransactionSummaryCalculator
import com.relos.personalfinance.data.ledger.PostingTruth
import com.relos.personalfinance.importer.ConfirmOutcome
import com.relos.personalfinance.importer.ImportRepository
import com.relos.personalfinance.importer.PrepareOutcome
import com.relos.personalfinance.importer.StatementInput
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * v0.16（规格 §B/§C）：资金性质规则的可枚举元数据必须与真正执行的规则是同一份。
 *
 * 这里不做「UI 抄一份关键词再比对字符串」的自证循环，而是直接拿目录里的每条关键词
 * 构造输入、走生产引擎 `CapitalTransferRules.diagnose`，验证命中的就是目录里那条规则。
 * 这样一旦有人把 UI 展示和引擎执行拆成两份，测试立刻失败。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w411dp-h891dp-notnight")
class V23CapitalRuleCatalogTest {
    private lateinit var database: FinanceDatabase
    private lateinit var repository: TransactionRepository
    private lateinit var imports: ImportRepository

    @Before
    fun setUp() {
        val context = ApplicationProvider.getApplicationContext<android.content.Context>()
        database = FinanceDatabase.inMemory(context)
        repository = TransactionRepository(database)
        imports = ImportRepository(database, java.io.File(context.cacheDir, "v23-imports").apply { mkdirs() })
    }

    @After
    fun tearDown() {
        database.close()
    }

    // ---------------------------------------------------------------- 元数据完整性

    @Test
    fun everyBuiltInRuleHasAStableUniqueIdentifier() {
        val rules = CapitalRuleCatalog.rules
        assertTrue("内置规则不能为空", rules.isNotEmpty())
        val ids = rules.map { it.ruleId }
        assertEquals("规则标识必须唯一", ids.size, ids.toSet().size)
        ids.forEach { id ->
            assertTrue("规则标识必须稳定可引用：$id", id.matches(Regex("capital-[a-z0-9-]+")))
        }
        // 优先级必须严格递增且与列表顺序一致（规格 §B3：展示顺序 == 实际优先级）。
        assertEquals((1..rules.size).toList(), rules.map { it.priority })
        assertEquals(CapitalRuleCatalog.allRuleIds.size, CapitalRuleCatalog.allRuleIds.toSet().size)
        rules.forEach { rule ->
            assertTrue("规则必须有说明：${rule.ruleId}", rule.description.isNotBlank())
            assertTrue("规则必须声明匹配字段：${rule.ruleId}", rule.fields.isNotEmpty())
            assertTrue("规则必须声明关键词：${rule.ruleId}", rule.phrases.isNotEmpty())
            assertEquals(CapitalRuleSource.BUILT_IN, rule.source)
            assertEquals(CapitalRuleCategory.CAPITAL, rule.category)
            assertTrue("规则必须说明对个人消费的影响：${rule.ruleId}", rule.personalExpenseEffect.isNotBlank())
            assertTrue("规则必须说明对现金流的影响：${rule.ruleId}", rule.cashFlowEffect.isNotBlank())
        }
    }

    @Test
    fun displayedPhrasesAreExactlyTheOnesTheEngineMatches() {
        // 对每条规则的每个关键词：只要它出现在该规则声明的字段里，引擎就必须能命中；
        // 命中结果允许是更靠前的规则（优先级更高），但绝不能是更靠后的规则。
        CapitalRuleCatalog.rules.forEach { rule ->
            rule.phrases.forEach { phrase ->
                val hit = when {
                    CapitalRuleField.MERCHANT in rule.fields ->
                        CapitalTransferRules.diagnose(merchant = phrase, transactionType = "", product = "").hit
                    else ->
                        CapitalTransferRules.diagnose(merchant = "", transactionType = "", product = phrase).hit
                            ?: CapitalTransferRules.diagnose(
                                merchant = "", transactionType = phrase, product = "",
                            ).hit
                }
                assertNotNull("关键词「$phrase」必须能被引擎命中（规则 ${rule.ruleId}）", hit)
                assertTrue(
                    "关键词「$phrase」命中的规则优先级不能低于它所属的 ${rule.ruleId}",
                    hit!!.priority <= rule.priority,
                )
            }
        }
    }

    @Test
    fun ruleOrderInTheCatalogIsTheEnginePriority() {
        // 为每条规则找一个「只有它认」的关键词：不出现在任何更靠前规则里，也不触发保护条件。
        CapitalRuleCatalog.rules.forEach { rule ->
            val earlier = CapitalRuleCatalog.rules.filter { it.priority < rule.priority }.flatMap { it.phrases }
            val phrase = rule.phrases.firstOrNull { candidate ->
                earlier.none { it.contains(candidate) } &&
                    CapitalRuleCatalog.FEE_WORDS.none { candidate.contains(it) } &&
                    CapitalRuleCatalog.INCOME_WORDS.none { candidate.contains(it) }
            } ?: return@forEach
            val hit = CapitalTransferRules.diagnose(
                merchant = if (CapitalRuleField.MERCHANT in rule.fields) phrase else "",
                transactionType = "",
                product = if (CapitalRuleField.MERCHANT in rule.fields) "" else phrase,
            ).hit
            assertEquals("「$phrase」必须命中 ${rule.ruleId}", rule.ruleId, hit?.ruleId)
            assertEquals("命中优先级必须等于目录优先级", rule.priority, hit?.priority)
        }
    }

    @Test
    fun splitRuleIsReportedAsACompoundConditionInsteadOfASimpleKeyword() {
        // 规格 §B3：产品名 + 动作词的组合条件不能伪装成单个关键词。
        // 真实账单里的形态：商品「余额宝」+ 摘要「转入」——两列分开看都只是普通词，
        // 合起来才是本金动作，所以引擎必须把它报成 COMBINATION 而不是某条关键词规则。
        val product = CapitalRuleCatalog.splitRule.products.first { it == "余额宝" }
        val action = CapitalRuleCatalog.splitRule.actions.first { it == "转入" }
        val diagnosis = CapitalTransferRules.diagnose(
            merchant = "",
            transactionType = action,
            product = product,
        )
        assertEquals(CapitalRuleCatalog.splitRule.ruleId, diagnosis.hit?.ruleId)
        assertEquals(CapitalRuleField.COMBINATION, diagnosis.hit?.field)
        assertEquals(CapitalRuleCatalog.rules.size + 1, diagnosis.hit?.priority)
        assertTrue(diagnosis.isCapitalTransfer)
        // 单独一个产品名、单独一个动作词都不构成本金（否则收益/手续费也会被排掉）。
        assertFalse(CapitalTransferRules.diagnose("", "", product).isCapitalTransfer)
        assertFalse(CapitalTransferRules.diagnose("", action, "").isCapitalTransfer)
        // 目录里能查到它，并且明确写了是组合条件。
        assertTrue(
            "组合规则的 ruleId 必须可被目录判定",
            CapitalRuleCatalog.containsRuleId(CapitalRuleCatalog.splitRule.ruleId),
        )
        assertTrue(
            "组合规则必须声明它是「产品名 + 动作词」",
            CapitalRuleCatalog.splitRule.description.contains("动作"),
        )
    }

    @Test
    fun guardsAreExposedAndReallyShortCircuitTheRules() {
        assertTrue("保护条件必须可枚举", CapitalRuleCatalog.guards.isNotEmpty())
        // 手续费语义不能被当成本金搬运（规格 §C 测试 3）。
        val fee = CapitalTransferRules.diagnose(
            merchant = "",
            transactionType = "",
            product = "基金赎回手续费（含税）",
        )
        assertNull("带手续费语义的记录不能命中本金规则", fee.hit)
        assertNotNull("必须能说明是被保护条件挡住的", fee.guard)
        assertEquals("guard-fee", fee.guard?.guardId)
        assertNull(fee.reason)
        // 收益语义同理。
        val income = CapitalTransferRules.diagnose(
            merchant = "",
            transactionType = "",
            product = "余额宝收益到账",
        )
        assertEquals("guard-income", income.guard?.guardId)
        assertNull(income.reason)
        CapitalRuleCatalog.guards.forEach { guard ->
            assertTrue("保护条件必须有说明：${guard.guardId}", guard.description.isNotBlank())
            assertTrue("保护条件必须声明关键词：${guard.guardId}", guard.phrases.isNotEmpty())
            assertTrue("保护条件必须声明影响：${guard.guardId}", guard.effect.isNotBlank())
        }
    }

    // ---------------------------------------------------------------- 重点交易（¥200.20）

    @Test
    fun creditRepaymentIsDiagnosedAsCapitalWithZeroPersonalExpense() {
        val diagnosis = CapitalTransferRules.diagnose(
            merchant = "支付宝信贷业务待还款账户",
            transactionType = "快捷支付",
            product = "支付宝信贷业务待还款账户",
        )
        assertEquals("capital-credit-repayment", diagnosis.hit?.ruleId)
        assertEquals("信贷业务待还款", diagnosis.hit?.phrase)
        assertEquals(CapitalRuleSource.BUILT_IN, diagnosis.hit?.source)
        assertTrue(diagnosis.isCapitalTransfer)
        assertNotNull(diagnosis.reason)
    }

    @Test
    fun ordinaryConsumptionIsNeverMistakenForPrincipalRepayment() {
        // 规格 §C 测试 2：孤立出现「信用」「还款」等字眼不能误判。
        listOf(
            Triple("超市", "商户消费", "日用百货"),
            Triple("信用超市", "商户消费", "购物"),
            Triple("还款提醒服务", "商户消费", "会员费"),
            Triple("餐饮", "扫码支付", "午饭"),
        ).forEach { (merchant, type, product) ->
            val diagnosis = CapitalTransferRules.diagnose(merchant = merchant, transactionType = type, product = product)
            assertFalse("「$merchant / $product」不能本金化：${diagnosis.hit}", diagnosis.isCapitalTransfer)
        }
    }

    @Test
    fun diagnosingARealRowUsesTheSameContributionAsTheLedgerSummary() = runBlocking {
        importRows(
            listOf(
                // 规格 §C 测试 1 的真实形态：招行侧「信用/消费贷还款」¥200.20。
                Row(time = "2026-06-08 10:00:00", summary = "支付宝信贷业务待还款账户", amount = "200.20", order = "v23-repay"),
                Row(time = "2026-06-09 12:00:00", summary = "超市", amount = "88.00", order = "v23-shop"),
            ),
        )
        val rows = database.dao().reconciledSummaryRowsFlow(
            providerId = null,
            categoryId = null,
            month = null,
            search = "",
            merchant = null,
            direction = null,
            dateFrom = null,
            dateTo = null,
            selfTransferOnly = false,
            excludeSelfTransfers = false,
            refundVisibility = RefundVisibility.RAW_ALL.sqlMode,
            excludeInvalid = 0,
        ).first()
        val repay = rows.first { it.amountDecimal.startsWith("200.2") }
        val summary = TransactionSummaryCalculator.calculate(rows, excludeSelfTransfers = false)
        val cny = summary.currencies.first { it.currency == "CNY" }
        assertEquals("个人支出只算那笔超市消费", "88.00", cny.expenseDecimal)

        val diagnosis = RuleDiagnosisRepository(database).diagnose(repay.eventId)
        assertNotNull("诊断必须能取到这笔交易", diagnosis)
        assertEquals("capital-credit-repayment", diagnosis!!.capitalRuleId)
        assertEquals("信贷业务待还款", diagnosis.capitalPhrase)
        assertEquals(CapitalRuleSource.BUILT_IN.label, diagnosis.capitalSource)
        assertEquals(PostingTruth.POSTED.name, diagnosis.postingTruth)
        assertEquals("本金还款不计入个人消费", 0, diagnosis.personalExpense!!.signum())
        assertEquals("但实际流出的现金要算", "200.20", diagnosis.cashOut!!.toPlainString())
        assertTrue(diagnosis.isCapitalTransfer)
        assertTrue(diagnosis.notCountedReason!!.contains("本金"))
        // 规格 §C 测试 1：本人互转状态不能被自动改写，分类也不能被改。
        assertNull("诊断不能写任何决定", database.dao().eventTransfersOf(listOf(repay.eventId)).firstOrNull())
        assertEquals(
            "诊断是只读的",
            rows.map { it.eventId to it.selfTransferDecision },
            database.dao().reconciledSummaryRowsFlow(
                providerId = null,
                categoryId = null,
                month = null,
                search = "",
                merchant = null,
                direction = null,
                dateFrom = null,
                dateTo = null,
                selfTransferOnly = false,
                excludeSelfTransfers = false,
                refundVisibility = RefundVisibility.RAW_ALL.sqlMode,
                excludeInvalid = 0,
            ).first().map { it.eventId to it.selfTransferDecision },
        )
    }

    @Test
    fun manualDecisionsStillWinOverTheCatalogDiagnosis() = runBlocking {
        importRows(
            listOf(
                Row(time = "2026-06-08 10:00:00", summary = "支付宝信贷业务待还款账户", amount = "200.20", order = "v23-repay-manual"),
            ),
        )
        val row = database.dao().reconciledSummaryRowsFlow(
            providerId = null, categoryId = null, month = null, search = "", merchant = null, direction = null,
            dateFrom = null, dateTo = null, selfTransferOnly = false, excludeSelfTransfers = false,
            refundVisibility = RefundVisibility.RAW_ALL.sqlMode, excludeInvalid = 0,
        ).first().first()
        repository.setSelfTransfer(row.eventId, SelfTransferDecision.SELF)
        repository.setCategoryId(row.eventId, "FOOD")
        val diagnosis = RuleDiagnosisRepository(database).diagnose(row.eventId)
        assertNotNull(diagnosis)
        assertEquals("用户手动标记必须继续生效", SelfTransferDecision.SELF.name, diagnosis!!.selfTransferDecision)
        assertEquals("用户手动分类必须继续生效", "FOOD", database.dao().eventsCategoriesOf(listOf(row.eventId)).firstOrNull()?.categoryId)
        assertEquals("capital-credit-repayment", diagnosis.capitalRuleId)
    }

    // ---------------------------------------------------------------- 夹具

    private data class Row(
        val time: String,
        val summary: String,
        val amount: String,
        val order: String,
    )

    private suspend fun importRows(rows: List<Row>) {
        val csv = buildString {
            appendLine("招商银行交易流水（虚构回归样例）")
            appendLine("交易日期,摘要,交易对方,借方金额,贷方金额,币种,流水号")
            rows.forEach { row ->
                appendLine("${row.time},${row.summary},${row.summary},${row.amount},,CNY,${row.order}")
            }
        }
        val prepared = imports.prepare(ProviderKey.CMB, StatementInput("v23-${System.nanoTime()}.csv", csv.toByteArray(Charsets.UTF_8)))
        val ready = prepared as PrepareOutcome.Ready
        val confirmed = imports.confirm(ready.preview.attemptId)
        assertTrue("确认导入应成功：$confirmed", confirmed is ConfirmOutcome.Committed)
    }
}
