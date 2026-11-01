package com.relos.personalfinance

import androidx.activity.ComponentActivity
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import com.relos.personalfinance.data.ImportAttemptEntity
import com.relos.personalfinance.data.ImportStatus
import com.relos.personalfinance.importer.ImportDeleteMode
import com.relos.personalfinance.importer.ImportDeletePreview
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w411dp-h891dp-notnight")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class HistoryUiTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    @Test
    fun expandedImportCardExposesDeleteEntry() {
        val attempt = ImportAttemptEntity(
            attemptId = "attempt-ui",
            providerId = "ALIPAY",
            accountId = "default-alipay",
            fileName = "alipay-2026-10.csv",
            format = "csv",
            sha256 = "sha",
            localPath = "source_documents/alipay-2026-10.csv",
            status = ImportStatus.COMPLETED.name,
            createdAtEpochMs = 1_700_000_000_000L,
            updatedAtEpochMs = 1_700_000_000_000L,
            parsedCount = 3,
            committedEventCount = 2,
            duplicateExistingCount = 1,
            documentId = "doc-ui",
        )
        var deleted = ""
        compose.setContent {
            // v0.13.29：HistoryTab 末尾新增了多选相关参数，尾随 lambda 不再指向 onDeleteAttempt，
            // 因此这里必须用具名参数。
            FinanceTheme {
                HistoryTab(
                    listOf(attempt),
                    DatabaseCounts(events = 2, documents = 1, attempts = 1),
                    onDeleteAttempt = { deleted = it },
                )
            }
        }

        compose.onNodeWithText("alipay-2026-10.csv").performClick()
        compose.onNodeWithTag("history-delete-attempt-ui").assertIsDisplayed().performClick()
        compose.runOnIdle { assertEquals("attempt-ui", deleted) }
    }

    @Test
    fun deleteDialogShowsBothScopesAndRequiresExplicitConfirmation() {
        val preview = ImportDeletePreview(
            attemptId = "attempt-dialog",
            providerId = "ALIPAY",
            fileName = "alipay.csv",
            localPath = "/data/source_documents/alipay.csv",
            sha256 = "sha",
            status = ImportStatus.COMPLETED.name,
            documentId = "doc-dialog",
            originalRange = "2026-10-01 ~ 2026-10-31",
            transactionCount = 2,
            rawRecordCount = 4,
            linkedCount = 1,
            splitCount = 2,
            referencingAttemptCount = 2,
            sharedDocument = true,
        )
        // 用可观察状态驱动 mode，贴近真实调用（MainActivity 从 StateFlow 传入），
        // 否则切换删除范围后面板不会重组，禁用态断言会失真。
        val selected = mutableStateOf(ImportDeleteMode.RECORD_ONLY)
        var confirmed = false
        compose.setContent {
            FinanceTheme {
                ImportDeleteDialog(
                    preview = preview,
                    mode = selected.value,
                    onMode = { selected.value = it },
                    onConfirm = { confirmed = true },
                    onDismiss = {},
                )
            }
        }

        compose.onNodeWithText("仅删除导入任务（保留交易和原始文件）").assertIsDisplayed()
        compose.onNodeWithText("删除账单及其关联交易（不可恢复）").assertIsDisplayed()
        compose.onNodeWithText("源文档：doc-dialog").assertIsDisplayed()
        compose.onNodeWithTag("import-delete-mode-BILL_AND_TRANSACTIONS").performClick()
        // 审计 I-04：不可撤销的删除必须先显式确认后果，之前「确认删除」保持禁用。
        compose.onNodeWithText("确认删除").assertIsNotEnabled()
        compose.onNodeWithTag("import-delete-ack").performClick()
        compose.onNodeWithText("确认删除").assertIsEnabled().performClick()
        compose.runOnIdle {
            assertEquals(ImportDeleteMode.BILL_AND_TRANSACTIONS, selected.value)
            assertEquals(true, confirmed)
        }
    }
}
