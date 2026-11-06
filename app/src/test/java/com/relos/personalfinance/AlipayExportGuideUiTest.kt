package com.relos.personalfinance

import androidx.activity.ComponentActivity
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithText
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w411dp-h891dp-notnight")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class AlipayExportGuideUiTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    @Test
    fun guideKeepsTheExportStepsVisible() {
        compose.setContent {
            FinanceTheme {
                AlipayExportGuideDialog(onDismiss = {})
            }
        }

        compose.onNodeWithText("开具交易流水证明", substring = true).assertIsDisplayed()
        compose.onNodeWithText("用于个人对账（Excel）", substring = true).assertIsDisplayed()
        compose.onNodeWithText("填写邮箱并完成身份/支付验证", substring = true).assertIsDisplayed()
    }
}
