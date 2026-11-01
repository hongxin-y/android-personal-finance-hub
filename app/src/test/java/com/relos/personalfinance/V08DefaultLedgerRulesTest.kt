package com.relos.personalfinance

import com.relos.personalfinance.data.AutoRule
import com.relos.personalfinance.data.AutoRuleAction
import com.relos.personalfinance.data.AutoRuleDefaults
import com.relos.personalfinance.data.AutoRuleRegistry
import com.relos.personalfinance.data.DefaultLedgerRules
import com.relos.personalfinance.data.InvalidTransactionRules
import com.relos.personalfinance.data.ProviderKey
import com.relos.personalfinance.data.RuleFields
import com.relos.personalfinance.data.SelfTransferDecision
import com.relos.personalfinance.data.SelfTransferProjection
import com.relos.personalfinance.data.SelfTransferSource
import com.relos.personalfinance.importer.StatementParser
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * v0.13.19：默认账本口径。
 *
 * 标准（用户原话）：
 * 「理论上所有的外部系统都是要算支出的；花呗的记录会在支付宝里出现，所以不算。」
 *
 * 展开成四条可验收的规则：
 * 1. 外部系统的消费算支出（状态「交易关闭」不能成为丢账理由）；
 * 2. 同一笔钱只算一次 —— 还款不再是新支出；
 * 3. 账户之间搬钱不算收支；
 * 4. 收益是收入。
 */
class V08DefaultLedgerRulesTest {

    @After
    fun tearDown() {
        // 这些用例会改进程内规则快照，跑完必须还原，否则后面的用例会互相污染。
        AutoRuleRegistry.replace(AutoRuleDefaults.rules, useFallback = true)
    }

    // -------------------------------------------------- 第 2 条：还款只算一次

    @Test
    fun repaymentsDoNotCountAsSpending() {
        // 花呗/白条/借呗：消费明细本身就在账单里，下单时已经记过支出，还款只是还债。
        // 注意这里**不含美团月付** —— 美团的消费明细不在支付宝账单里，还款就是那笔
        // 消费唯一的出口，必须是支出（见 meituanMonthlyPaymentRepaymentCountsAsSpending）。
        listOf(
            "花呗还款" to "花呗",
            "花呗自动还款-2026年10月账单" to "支付宝",
            "白条还款" to "京东",
            "借呗还款" to "借呗",
        ).forEach { (text, merchant) ->
            val status = SelfTransferProjection.of(
                transactionType = text,
                product = "",
                manualDecision = null,
                merchant = merchant,
            )
            // 只断言「按本人互转处理」这个结果 —— 来源（source）在默认规则与内置
            // 朝朝宝识别之间怎么排版是实现细节，用户看到的是账单页上的标记。
            assertTrue("「$text」默认应按本人互转处理，不计支出", status.isSelf)
        }
    }

    @Test
    fun meituanMonthlyPaymentRepaymentCountsAsSpending() {
        // 用户原话：「美团月付还款就是支出啊，美团又不在我们系统里。」
        // 美团的消费明细不在支付宝账单里，所以还款后没有别的地方能记这笔钱。
        val status = SelfTransferProjection.of(
            transactionType = "美团订单-【美团月付】主动还款2026年5月账单",
            product = "",
            manualDecision = null,
            merchant = "美团金融",
        )
        assertFalse("美团月付还款必须是支出，不能被本人互转规则吃掉", status.isSelf)
    }

    @Test
    fun meituanRepaymentIsParsedAsAnExpenseAndSurvivesTheInvalidCleanup() {
        // 端到端：解析 → 无效交易判定。
        val csv = """
            交易时间,交易分类,交易对方,对方账号,商品说明,收/支,金额,收/付款方式,交易状态,交易订单号,商家订单号,备注,
            2026-05-01 13:10:32,信用借还,美团金融,meituan***@meituan.com,美团订单-【美团月付】主动还款2026年5月账单,不计收支,2596.52,招商银行信用卡(4995),交易关闭,2026050123001414281412066349,,,
        """.trimIndent()
        val parsed = StatementParser.parse(ProviderKey.ALIPAY, "alipay-meituan.csv", csv.toByteArray())
        val row = parsed.events.single()
        assertEquals("美团月付还款要解析成支出", "OUT", row.direction)
        assertFalse(
            "解析成支出后，它不能再被一键识别当成无效交易清掉",
            InvalidTransactionRules.isCandidate(
                direction = row.direction,
                status = row.status,
                eventType = row.eventType,
                merchant = row.merchant,
                product = row.product,
                transactionType = row.transactionType,
                sourceCategory = row.sourceCategory,
            ),
        )
    }

    @Test
    fun repaymentRuleHitsAreReportedAsUserEditableRules() {
        val status = SelfTransferProjection.of(
            transactionType = "花呗自动还款-2026年10月账单",
            product = "",
            manualDecision = null,
        )
        assertTrue(status.isSelf)
        assertNotNull(status.autoReason)
        assertTrue(
            "理由里要能看出是哪条规则命中的，用户才知道去哪儿改：" + status.autoReason,
            status.autoReason.orEmpty().contains("self-huabei-repay"),
        )
    }

    @Test
    fun everyRepaymentRuleCanBeDisabledByTheUser() {
        // 用户明确表达过「各家看法不同」：把默认规则表当成**可编辑的默认值**，
        // 关掉还款规则后，同一笔记录就回到原始方向（还款 = 支出）。
        val withoutRepayment = AutoRuleDefaults.rules.filter { it.action != AutoRuleAction.SELF_TRANSFER }
        AutoRuleRegistry.replace(withoutRepayment, useFallback = false)

        val status = SelfTransferProjection.of(
            transactionType = "花呗自动还款-2026年10月账单",
            product = "",
            manualDecision = null,
        )
        assertFalse("关掉本人互转规则后，还款不再被自动排除", status.isSelf)
    }

    // -------------------------------------------------- 第 1 条：外部系统算支出

    @Test
    fun closedPaymentWithoutAnyRefundIsStillALedgerRow() {
        // 状态「交易关闭」不能成为把真实付款丢掉的理由 —— 支付宝把「付过款又退回」
        // 的订单也导出成交易关闭（真实账单 37 笔里 33 笔都能配上一笔全额退款）。
        assertTrue(
            "缺省情况下，关闭的支出仍是候选（由后续退款匹配决定净额）",
            InvalidTransactionRules.isCandidate(
                direction = "OUT",
                status = "交易关闭",
                merchant = "抚州晴朗广告传媒有限公司",
                product = "广告投放",
            ),
        )
    }

    @Test
    fun unaccountedClosedOrderIsNotTreatedAsAnInvalidExpense() {
        // 真正「钱没动」的记录方向是 UNKNOWN（账单写「不计收支」），本来就不进收支，
        // 不需要也不该被一键识别当成无效交易去动它。
        assertFalse(
            InvalidTransactionRules.isCandidate(
                direction = "UNKNOWN",
                status = "交易关闭",
                merchant = "美团金融",
                product = "美团订单",
            ),
        )
    }

    // -------------------------------------------------- 第 3 条：账户之间搬钱

    @Test
    fun movingMoneyBetweenOwnAccountsIsNotIncomeOrExpense() {
        listOf(
            "朝朝宝转入", "朝朝宝转出",
            "余额宝转入", "余额宝转出",
            "信用卡还款",
            "基金申购", "基金赎回",
        ).forEach { text ->
            assertTrue("「$text」是本金在账户之间移动", SelfTransferProjection.of(text, "", null).isSelf)
        }
    }

    // -------------------------------------------------- 第 4 条：收益是收入

    @Test
    fun yieldsAndInterestAreIncome() {
        listOf(
            "余额宝收益发放",
            "基金分红",
            "理财收益到账",
        ).forEach { text ->
            val matched = AutoRuleRegistry.match(
                AutoRuleAction.INCOME,
                RuleFields(transactionType = text, product = text),
            )
            assertNotNull("「$text」应命中收入规则", matched)
        }
    }

    // -------------------------------------------------- 规则表本身

    @Test
    fun defaultRulesAreOrderedIncomeFirstThenSelfTransfer() {
        val actions = DefaultLedgerRules.all.map { it.action }
        val firstSelfTransfer = actions.indexOfFirst { it == AutoRuleAction.SELF_TRANSFER }
        val lastIncome = actions.indexOfLast { it == AutoRuleAction.INCOME }
        assertTrue(
            "收益规则必须排在本人互转之前，否则「余额宝收益」会被搬钱规则吃掉",
            lastIncome < firstSelfTransfer,
        )
    }

    @Test
    fun defaultRulesHaveUniqueIdsAndNonEmptyDescriptions() {
        val ids = DefaultLedgerRules.all.map(AutoRule::id)
        assertEquals("规则 id 必须唯一（它是用户编辑与恢复的锚点）", ids.size, ids.toSet().size)
        DefaultLedgerRules.all.forEach { rule ->
            assertTrue("规则 ${rule.id} 需要有说明，界面上直接展示给用户", rule.description.isNotBlank())
            assertTrue("规则 ${rule.id} 的 pattern 不能为空", rule.pattern.isNotBlank())
        }
    }

    @Test
    fun noDefaultRuleSilentlyForcesASpendToBeIncomeOrVice() {
        // 默认表里只允许 INCOME 与 SELF_TRANSFER 两种动作：支出是默认结果，
        // 不需要也不应该用规则去「强行指定」成支出（否则用户没法取消）。
        DefaultLedgerRules.all.forEach { rule ->
            assertTrue(
                "规则 ${rule.id} 用了 ${rule.action}，默认表只应包含收入与本人互转",
                rule.action == AutoRuleAction.INCOME || rule.action == AutoRuleAction.SELF_TRANSFER,
            )
        }
    }

    @Test
    fun mergingAnOldStoredTableAddsTheNewRepaymentRules() {
        // 老版本存下来的默认表只有 6 条（收益 2 条 + 朝朝宝/基金 2 条 + 旧美团还款等），
        // 不合并的话「花呗还款 = 本人互转」对老用户永远不生效。
        val stored = listOf(
            AutoRule(
                id = "income-yuebao",
                pattern = "余额宝收益",
                matchType = com.relos.personalfinance.data.AutoRuleMatchType.CONTAINS,
                action = AutoRuleAction.INCOME,
            ),
            AutoRule(
                id = "expense-meituan-repay",
                pattern = "美团.{0,8}(还款|月付)",
                matchType = com.relos.personalfinance.data.AutoRuleMatchType.REGEX,
                action = AutoRuleAction.EXPENSE,
                description = "美团月付还款按支出计入",
            ),
            AutoRule(
                // v0.13.19 曾经把美团还款错记成本人互转，v0.13.20 纠正后这条要一并清掉。
                id = "self-meituan-repay",
                pattern = "美团.{0,16}(还款|月付)|(还款|月付).{0,16}美团|美团月付",
                matchType = com.relos.personalfinance.data.AutoRuleMatchType.REGEX,
                action = AutoRuleAction.SELF_TRANSFER,
                description = "美团月付还款：月付消费已记支出，还款不再算支出",
            ),
            AutoRule(
                id = "my-own-rule",
                pattern = "星巴克",
                action = AutoRuleAction.SELF_TRANSFER,
            ),
        )

        val merged = DefaultLedgerRules.merge(stored)
        val ids = merged.map { it.id }

        assertTrue("用户自己写的规则必须保留", "my-own-rule" in ids)
        assertTrue("旧口径的美团还款规则要被丢掉", "expense-meituan-repay" !in ids)
        assertTrue("v0.13.19 错记成互转的美团规则也要被丢掉", "self-meituan-repay" !in ids)
        assertTrue("新的花呗还款规则要被补进来", "self-huabei-repay" in ids)
        assertTrue("美团还款不能再被任何默认规则自动排除", DefaultLedgerRules.all.none { it.id.contains("meituan") })
        DefaultLedgerRules.all.forEach { rule ->
            assertTrue("默认规则 ${rule.id} 合并后应该存在", rule.id in ids)
        }
        assertEquals("合并后 id 不能重复", merged.size, ids.toSet().size)
    }

    @Test
    fun mergingKeepsAStoredRuleTheUserEdited() {
        val stored = listOf(
            AutoRule(
                id = "income-yuebao",
                enabled = false,
                pattern = "我自己的余额宝写法",
                action = AutoRuleAction.INCOME,
                description = "我自己改的",
            ),
        )

        val merged = DefaultLedgerRules.merge(stored).first { it.id == "income-yuebao" }
        assertEquals("用户改过的表达式不能被默认值覆盖", "我自己的余额宝写法", merged.pattern)
        assertFalse("用户关掉的开关不能被重新打开", merged.enabled)
    }

    // -------------------------------------------------- 界面上的口径说明

    @Test
    fun settingsScreenShowsTheLedgerRulesSoTheUserCanReadThem() {
        // 默认口径不能只写在代码注释里 —— 设置页要能读到同一份文字，
        // 而且这五条要覆盖「外部系统算支出」和「花呗还款不算」这两个原始诉求。
        val lines = DefaultLedgerRules.summaryLines
        assertTrue("口径说明至少要有 4 条", lines.size >= 4)
        assertTrue("第 1 条要说清外部系统算支出", lines.first().contains("外部系统"))
        assertTrue(
            "必须有一条说明花呗还款不算支出",
            lines.any { it.contains("花呗") && it.contains("还款") && it.contains("不算支出") },
        )
        lines.forEach { line ->
            assertTrue("每条口径都要能读通，不能是空串", line.isNotBlank())
        }
    }

    // -------------------------------------------------- 手工决定优先级

    @Test
    fun manualDecisionAlwaysBeatsTheDefaultRules() {
        val forcedExpense = SelfTransferProjection.of(
            transactionType = "花呗还款",
            product = "",
            manualDecision = SelfTransferDecision.NOT_SELF.name,
        )
        assertFalse("手动标记「不是本人互转」时，还款回到支出", forcedExpense.isSelf)
        assertEquals(SelfTransferSource.MANUAL, forcedExpense.source)
    }
}
