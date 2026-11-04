package com.relos.personalfinance

import androidx.activity.ComponentActivity
import androidx.compose.ui.test.filterToOne
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import com.relos.personalfinance.data.CapitalRuleCatalog
import com.relos.personalfinance.data.EventWithProvenance
import com.relos.personalfinance.data.RuleDiagnosis
import java.math.BigDecimal
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * v0.16（规格 §B4/B5）：交易详情里的「规则命中诊断」与规则页跳转。
 *
 * 这里只验证**展示契约**：有诊断就照实显示命中的规则/关键词/口径，
 * 没有就明确说「未计算」而不是编一个结果；点规则名能跳规则页并带上 ruleId。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w411dp-h891dp-notnight")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class V25RuleDiagnosisUiTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    private fun event() = EventWithProvenance(
        "v25-event", "CMB", "2026-06-08 10:00:00", "OUT", "200.20", "CNY", "交易成功", "TRANSACTION",
        "AUTHORITATIVE_UNRECONCILED", "v25-order", "v25-doc", 2, "招行流水.csv", "sha", 2,
        merchant = "支付宝信贷业务待还款账户",
        product = "支付宝信贷业务待还款账户",
        transactionType = "快捷支付",
        sourceCategory = "转账",
        effectiveCategory = "UNCATEGORIZED",
    )

    private fun show(diagnosis: RuleDiagnosisState?, onOpenRule: ((String) -> Unit)? = null) {
        compose.setContent {
            FinanceTheme {
                TransactionDetailsSheet(
                    event = event(),
                    onDismiss = {},
                    onEditCategory = {},
                    onEditSelfTransfer = {},
                    onReconcile = {},
                    explanation = null,
                    onMerchantFilter = {},
                    customCategories = emptyList(),
                    existingSplits = emptyList(),
                    onEditSplit = {},
                    onToggleInvalid = {},
                    onClearInvalid = {},
                    breakdown = null,
                    onCancelRefundPart = {},
                    isHidden = false,
                    onToggleHidden = {},
                    onUndoHidden = null,
                    diagnosis = diagnosis,
                    onOpenRuleCatalog = onOpenRule,
                )
            }
        }
    }

    @Test
    fun diagnosisSectionSaysNotComputedInsteadOfGuessing() {
        show(diagnosis = null)
        compose.onNodeWithTag("detail-rule-diagnosis-toggle").performScrollTo().performClick()
        compose.onNodeWithTag("detail-rule-diagnosis-body").assertExists()
        compose.onNodeWithText("未计算", substring = true).assertExists()
    }

    @Test
    fun diagnosisShowsTheRealHitAndJumpsToTheRulePage() {
        var opened: String? = null
        val value = RuleDiagnosis(
            eventId = "v25-event",
            capitalRuleId = "capital-credit-repayment",
            capitalRuleLabel = "信用/消费贷还款",
            capitalPhrase = "信贷业务待还款",
            capitalField = "MERCHANT",
            capitalFieldValue = "支付宝信贷业务待还款账户",
            capitalPriority = 7,
            capitalSource = "内置规则",
            capitalReason = "信用/消费贷还款（账单摘要「信贷业务待还款」），个人口径不计入日常收入/支出",
            postingTruth = "POSTED",
            postingReasons = setOf("BANK_ABSENT_STATUS_POSTED"),
            requiresReview = false,
            personalExpense = BigDecimal.ZERO,
            cashIn = BigDecimal.ZERO,
            cashOut = BigDecimal("200.20"),
            countsPersonalExpense = false,
            countsCashFlow = true,
            notCountedReason = "本金还款不计入个人收支（只算现金流）",
            validityDecision = null,
            selfTransferDecision = null,
            hidden = false,
        )
        show(diagnosis = RuleDiagnosisState(eventId = "v25-event", value = value, loading = false), onOpenRule = { opened = it })
        compose.onNodeWithTag("detail-rule-diagnosis-toggle").performScrollTo().performClick()
        compose.onNodeWithTag("detail-rule-diagnosis-body").assertExists()
        // 详情页顶部本来就有一行「资金性质」，所以这里断言的是「至少出现」而不是唯一。
        assertTrue(
            "诊断里必须显示命中的规则",
            compose.onAllNodesWithText("信用/消费贷还款", substring = true).fetchSemanticsNodes().isNotEmpty(),
        )
        assertTrue(
            "诊断里必须显示命中的关键词",
            compose.onAllNodesWithText("信贷业务待还款", substring = true).fetchSemanticsNodes().isNotEmpty(),
        )
        assertTrue(
            "诊断里必须说明为什么不计入",
            compose.onAllNodesWithText("本金还款不计入个人收支", substring = true).fetchSemanticsNodes().isNotEmpty(),
        )
        // 点「命中规则」那一行跳到规则页（可点击的那个节点）。
        compose.onAllNodesWithText("信用/消费贷还款", substring = true)
            .filterToOne(hasClickAction())
            .performScrollTo()
            .performClick()
        assertEquals(CapitalRuleCatalog.rules.first { it.ruleId == "capital-credit-repayment" }.ruleId, opened)
    }
}
