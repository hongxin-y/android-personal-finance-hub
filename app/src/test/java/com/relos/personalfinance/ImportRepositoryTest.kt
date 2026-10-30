package com.relos.personalfinance

import android.app.Application
import androidx.room.Room
import com.relos.personalfinance.data.DataQuality
import com.relos.personalfinance.data.EventAmountSplitEntity
import com.relos.personalfinance.data.EventLinkEntity
import com.relos.personalfinance.data.FinanceDatabase
import com.relos.personalfinance.data.ImportStatus
import com.relos.personalfinance.data.LinkKind
import com.relos.personalfinance.data.ProviderKey
import com.relos.personalfinance.data.RawRowStatus
import com.relos.personalfinance.importer.CancelOutcome
import com.relos.personalfinance.importer.ConfirmOutcome
import com.relos.personalfinance.importer.ImportRepository
import com.relos.personalfinance.importer.ImportDeleteMode
import com.relos.personalfinance.importer.PrepareOutcome
import com.relos.personalfinance.importer.StatementInput
import com.relos.personalfinance.importer.StatementParser
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.File

/**
 * 真实 SQLite（Robolectric API 34）上的两阶段导入仓库测试。
 * 全部样本均为合成数据，不代表任何真实银行/支付平台的导出格式已验证。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class ImportRepositoryTest {
    private lateinit var context: Application
    private lateinit var db: FinanceDatabase
    private lateinit var sourceDirectory: File
    private lateinit var repository: ImportRepository
    private var now = 1_700_000_000_000L

    @Before
    fun setUp() {
        context = RuntimeEnvironment.getApplication()
        db = Room.inMemoryDatabaseBuilder(context, FinanceDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        sourceDirectory = File(context.cacheDir, "import-test-${System.nanoTime()}").apply { mkdirs() }
        repository = ImportRepository(db, sourceDirectory) { now }
    }

    @After
    fun tearDown() {
        db.close()
        sourceDirectory.deleteRecursively()
    }

    // ------------------------------------------------------------- 预览/取消

    @Test
    fun prepareOnlyAuditsAndNeverWritesDocumentsOrEvents() = runBlocking {
        val outcome = repository.prepare(ProviderKey.ALIPAY, alipayInput())

        val preview = (outcome as PrepareOutcome.Ready).preview
        assertEquals(2, preview.parsedCount)
        assertEquals(0, preview.invalidCount)
        assertEquals("UTF-8", preview.encoding)
        assertEquals("CSV(逗号)", preview.delimiterLabel)
        assertEquals(2, preview.samples.size)
        assertEquals(ImportRepository.SAMPLE_LIMIT, preview.sampleLimit)
        assertTrue(File(preview.localPath).isFile)
        assertEquals(StatementParser.sha256(alipayCsv().toByteArray()), preview.sha256)

        // 预览阶段绝不写账本。
        assertEquals(0, db.dao().eventCount())
        assertEquals(0, db.dao().documentCount())
        assertEquals(0, db.dao().rawRecordCount())
        val attempt = db.dao().attempt(preview.attemptId)
        assertNotNull(attempt)
        assertEquals(ImportStatus.PREPARED.name, attempt!!.status)
        assertEquals(2, attempt.parsedCount)
        assertEquals(preview.sha256, attempt.sha256)
    }

    @Test
    fun cancelKeepsAuditRecordButWritesNoEvents() = runBlocking {
        val preview = (repository.prepare(ProviderKey.ALIPAY, alipayInput()) as PrepareOutcome.Ready).preview

        val cancelled = repository.cancel(preview.attemptId)

        assertTrue(cancelled is CancelOutcome.Cancelled)
        assertEquals(ImportStatus.CANCELLED.name, db.dao().attempt(preview.attemptId)!!.status)
        assertEquals(0, db.dao().eventCount())
        assertEquals(0, db.dao().documentCount())
        assertEquals(0, db.dao().rawRecordCount())
        assertTrue(File(preview.localPath).isFile)
        // 取消后不能再确认，也不能写入。
        assertTrue(repository.confirm(preview.attemptId) is ConfirmOutcome.Failed)
        assertEquals(0, db.dao().eventCount())
    }

    // ----------------------------------------------------------- 确认/幂等

    @Test
    fun confirmWritesOnceAndReimportIsIdempotent() = runBlocking {
        val first = repository.prepare(ProviderKey.ALIPAY, alipayInput()) as PrepareOutcome.Ready
        val committed = repository.confirm(first.preview.attemptId) as ConfirmOutcome.Committed
        assertEquals(2, committed.insertedEvents)
        assertEquals(2, db.dao().eventCount())
        assertEquals(1, db.dao().documentCount())

        val second = repository.prepare(ProviderKey.ALIPAY, alipayInput()) as PrepareOutcome.Ready
        assertEquals(2, second.preview.duplicateExistingCount)
        val recommitted = repository.confirm(second.preview.attemptId) as ConfirmOutcome.Committed
        assertEquals(0, recommitted.insertedEvents)
        assertEquals(2, recommitted.skippedExisting)
        assertEquals(2, db.dao().eventCount())
        assertEquals(1, db.dao().documentCount())
    }

    @Test
    fun deletingDuplicateImportRecordNeverDeletesSharedBill() = runBlocking {
        val first = (repository.prepare(ProviderKey.ALIPAY, alipayInput()) as PrepareOutcome.Ready).preview
        repository.confirm(first.attemptId)
        val duplicate = (repository.prepare(ProviderKey.ALIPAY, alipayInput()) as PrepareOutcome.Ready).preview
        repository.confirm(duplicate.attemptId)

        val preview = repository.previewImportDelete(duplicate.attemptId)!!
        assertTrue(preview.sharedDocument)
        assertEquals(2, preview.referencingAttemptCount)
        assertEquals(2, preview.transactionCount)

        val result = repository.deleteImportAttempt(duplicate.attemptId, ImportDeleteMode.BILL_AND_TRANSACTIONS)

        assertTrue(result.deleted)
        assertTrue(result.preservedSharedDocument)
        assertEquals(1, db.dao().attemptCount())
        assertEquals(2, db.dao().eventCount())
        assertEquals(1, db.dao().documentCount())
        assertNotNull(db.dao().attempt(first.attemptId))
    }

    @Test
    fun deletingOnlyImportRecordPreservesUniqueBillAndOriginalFile() = runBlocking {
        val prepared = (repository.prepare(ProviderKey.ALIPAY, alipayInput()) as PrepareOutcome.Ready).preview
        val committed = repository.confirm(prepared.attemptId) as ConfirmOutcome.Committed
        val original = File(prepared.localPath)
        assertTrue(original.isFile)

        val result = repository.deleteImportAttempt(prepared.attemptId, ImportDeleteMode.RECORD_ONLY)

        assertTrue(result.deleted)
        assertEquals(0, db.dao().attemptCount())
        assertEquals(2, db.dao().eventCount())
        assertEquals(1, db.dao().documentCount())
        assertTrue(original.isFile)
        assertNotNull(db.dao().documentById(committed.documentId))
    }

    @Test
    fun deletingUniqueBillRemovesOnlyItsEventsAndRelations() = runBlocking {
        val first = (repository.prepare(ProviderKey.ALIPAY, alipayInput()) as PrepareOutcome.Ready).preview
        repository.confirm(first.attemptId)
        val second = (repository.prepare(ProviderKey.ALIPAY, StatementInput("alipay_extra.csv", overlapCsv().replace("T-1001", "T-2001").toByteArray())) as PrepareOutcome.Ready).preview
        repository.confirm(second.attemptId)
        assertEquals(3, db.dao().eventCount())

        val result = repository.deleteImportAttempt(second.attemptId, ImportDeleteMode.BILL_AND_TRANSACTIONS)

        assertTrue(result.deleted)
        assertEquals(1, db.dao().attemptCount())
        assertEquals(2, db.dao().eventCount())
        assertEquals(1, db.dao().documentCount())
        assertFalse(db.dao().attempt(second.attemptId) != null)
    }

    @Test
    fun deletingBillClearsItsSplitAndCrossSourceRefundLinkOnly() = runBlocking {
        val first = (repository.prepare(ProviderKey.ALIPAY, alipayInput()) as PrepareOutcome.Ready).preview
        val firstCommitted = repository.confirm(first.attemptId) as ConfirmOutcome.Committed
        val second = (repository.prepare(ProviderKey.ALIPAY, StatementInput("alipay_extra.csv", overlapCsv().toByteArray())) as PrepareOutcome.Ready).preview
        val secondCommitted = repository.confirm(second.attemptId) as ConfirmOutcome.Committed
        val firstEvents = db.dao().eventsOfDocument(firstCommitted.documentId)
        val secondEvents = db.dao().eventsOfDocument(secondCommitted.documentId)
        val firstEvent = firstEvents.first()
        val secondEvent = secondEvents.single()
        db.dao().upsertSplits(
            listOf(EventAmountSplitEntity("split-delete", secondEvent.eventId, "FOOD", secondEvent.amountDecimal, position = 0, updatedAtEpochMs = now)),
        )
        db.dao().insertEventLink(
            EventLinkEntity("refund-delete", LinkKind.REFUND.name, firstEvent.eventId, secondEvent.eventId, now),
        )
        assertEquals(1, db.dao().eventLinkCount())
        assertEquals(1, db.dao().splitsForEvent(secondEvent.eventId).size)

        val result = repository.deleteImportAttempt(second.attemptId, ImportDeleteMode.BILL_AND_TRANSACTIONS)

        assertEquals(1, result.deletedEvents)
        assertEquals(1, result.deletedLinks)
        assertEquals(2, db.dao().eventCount())
        assertEquals(0, db.dao().eventLinkCount())
        assertEquals(0, db.dao().splitsForEvent(secondEvent.eventId).size)
        assertNotNull(db.dao().eventsOnce(10).firstOrNull { it.eventId == firstEvent.eventId })
    }

    @Test
    fun secondConfirmOfSameAttemptDoesNotWriteTwice() = runBlocking {
        val preview = (repository.prepare(ProviderKey.ALIPAY, alipayInput()) as PrepareOutcome.Ready).preview
        repository.confirm(preview.attemptId)

        val again = repository.confirm(preview.attemptId)

        val already = again as ConfirmOutcome.AlreadyCommitted
        assertEquals(2, already.committedEvents)
        assertEquals(2, db.dao().eventCount())
        assertEquals(1, db.dao().documentCount())
    }

    @Test
    fun overlappingExportsKeepNativeIdsIdempotent() = runBlocking {
        val first = (repository.prepare(ProviderKey.ALIPAY, alipayInput()) as PrepareOutcome.Ready).preview
        repository.confirm(first.attemptId)

        val overlap = repository.prepare(
            ProviderKey.ALIPAY,
            StatementInput("alipay_overlap.csv", overlapCsv().toByteArray()),
        ) as PrepareOutcome.Ready
        val result = repository.confirm(overlap.preview.attemptId) as ConfirmOutcome.Committed

        assertEquals(1, result.insertedEvents)
        assertEquals(1, result.skippedExisting)
        assertEquals(3, db.dao().eventCount())
        assertEquals(2, db.dao().documentCount())
    }

    @Test
    fun providerIsolationKeepsSameOrderIdSeparate() = runBlocking {
        val alipay = (repository.prepare(ProviderKey.ALIPAY, alipayInput()) as PrepareOutcome.Ready).preview
        repository.confirm(alipay.attemptId)
        val cmb = repository.prepare(ProviderKey.CMB, alipayInput()) as PrepareOutcome.Ready
        val result = repository.confirm(cmb.preview.attemptId) as ConfirmOutcome.Committed

        assertEquals(2, result.insertedEvents)
        assertEquals(4, db.dao().eventCount())
        // 同一份文件在两个平台下各自保存一份源文档。
        assertEquals(2, db.dao().documentCount())
    }

    // -------------------------------------------------------- 订单号变体

    @Test
    fun refundAndStatusVariantsAreKeptAsNeedsReview() = runBlocking {
        val preview = (repository.prepare(
            ProviderKey.ALIPAY,
            StatementInput("alipay_variants.csv", variantsCsv().toByteArray()),
        ) as PrepareOutcome.Ready).preview
        val result = repository.confirm(preview.attemptId) as ConfirmOutcome.Committed

        assertEquals(3, result.insertedEvents)
        assertEquals(3, result.needsReviewEvents)
        val events = db.dao().eventsOnce(10)
        assertEquals(3, events.size)
        assertTrue(events.all { it.quality == DataQuality.NEEDS_REVIEW.name })
        assertEquals(setOf("交易成功", "退款成功", "交易关闭"), events.map { it.status }.toSet())
    }

    @Test
    fun existingEventIsAlsoMarkedForReviewWhenVariantArrives() = runBlocking {
        val first = (repository.prepare(
            ProviderKey.ALIPAY,
            StatementInput("alipay_v1.csv", variantsCsv(onlyFirst = true).toByteArray()),
        ) as PrepareOutcome.Ready).preview
        repository.confirm(first.attemptId)
        assertEquals(
            DataQuality.AUTHORITATIVE_UNRECONCILED.name,
            db.dao().eventsOnce(10).single().quality,
        )

        val second = (repository.prepare(
            ProviderKey.ALIPAY,
            StatementInput("alipay_v2.csv", variantsCsv(onlyFirst = false).toByteArray()),
        ) as PrepareOutcome.Ready).preview
        repository.confirm(second.attemptId)

        val events = db.dao().eventsOnce(10)
        assertEquals(3, events.size)
        assertTrue("已有事件也必须被标为待复核", events.all { it.quality == DataQuality.NEEDS_REVIEW.name })
    }

    @Test
    fun unnumberedRowsAcrossFilesAreReviewCandidatesNotMerged() = runBlocking {
        val first = (repository.prepare(
            ProviderKey.CMB,
            StatementInput("cmb_a.csv", unnumberedCsv(withPreamble = false, amount = "12.50").toByteArray()),
        ) as PrepareOutcome.Ready).preview
        repository.confirm(first.attemptId)

        // 另一个文件里金额写成 12.5（尾零不同），仍应识别为候选并保留两行。
        val second = (repository.prepare(
            ProviderKey.CMB,
            StatementInput("cmb_b.csv", unnumberedCsv(withPreamble = true, amount = "12.5").toByteArray()),
        ) as PrepareOutcome.Ready).preview
        val result = repository.confirm(second.attemptId) as ConfirmOutcome.Committed

        assertEquals(1, result.insertedEvents)
        assertEquals(1, result.needsReviewEvents)
        assertEquals(2, db.dao().eventCount())
        assertTrue(db.dao().eventsOnce(10).all { it.quality == DataQuality.NEEDS_REVIEW.name })
    }

    @Test
    fun overlappingUnnumberedRowsWithMatchingSequenceAreSkipped() = runBlocking {
        val first = (repository.prepare(
            ProviderKey.CMB,
            StatementInput("cmb_full.csv", unnumberedSequenceCsv(listOf("A", "B", "C", "D")).toByteArray()),
        ) as PrepareOutcome.Ready).preview
        repository.confirm(first.attemptId)

        // 第二份导出少了表头前缀，且只覆盖原账单的 B-D；三笔连续交易的时间、金额、顺序均一致。
        val second = (repository.prepare(
            ProviderKey.CMB,
            StatementInput("cmb_overlap.csv", unnumberedSequenceCsv(listOf("B", "C", "D"), withPreamble = true).toByteArray()),
        ) as PrepareOutcome.Ready).preview

        assertEquals("按相邻交易顺序唯一对齐后，预览应全部识别为已有记录", 3, second.duplicateExistingCount)
        val result = repository.confirm(second.attemptId) as ConfirmOutcome.Committed
        assertEquals(0, result.insertedEvents)
        assertEquals(3, result.skippedExisting)
        assertEquals(4, db.dao().eventCount())
    }

    // ---------------------------------------------------------- 失败审计

    @Test
    fun unsupportedPdfLeavesFailedAttemptAndNoEvents() = runBlocking {
        val outcome = repository.prepare(
            ProviderKey.CMB,
            StatementInput("cmb_2026_09.pdf", "%PDF-1.4 合成样本".toByteArray()),
        )

        val failed = outcome as PrepareOutcome.Failed
        val attempt = db.dao().attempt(failed.attemptId!!)!!
        assertEquals(ImportStatus.FAILED.name, attempt.status)
        assertTrue(attempt.errorMessage.orEmpty().contains("PDF"))
        assertTrue(File(attempt.localPath).isFile)
        assertEquals(0, db.dao().eventCount())
        assertEquals(0, db.dao().documentCount())
    }

    @Test
    fun zeroValidEventsCannotBeConfirmed() = runBlocking {
        val preview = (repository.prepare(
            ProviderKey.ALIPAY,
            StatementInput("alipay_invalid.csv", invalidOnlyCsv().toByteArray()),
        ) as PrepareOutcome.Ready).preview
        assertEquals(0, preview.parsedCount)

        val outcome = repository.confirm(preview.attemptId)

        val failed = outcome as ConfirmOutcome.Failed
        assertTrue(failed.message.contains("0 条"))
        assertEquals(ImportStatus.FAILED.name, db.dao().attempt(preview.attemptId)!!.status)
        assertEquals(0, db.dao().eventCount())
        assertEquals(0, db.dao().documentCount())
    }

    @Test
    fun confirmFailsWhenOriginalFileContentChanged() = runBlocking {
        val preview = (repository.prepare(ProviderKey.ALIPAY, alipayInput()) as PrepareOutcome.Ready).preview
        val file = File(preview.localPath)
        val tampered = alipayCsv().replace("12.50", "99.90").toByteArray()
        file.writeBytes(tampered)

        val outcome = repository.confirm(preview.attemptId)

        val failed = outcome as ConfirmOutcome.Failed
        assertTrue(failed.message.contains("SHA-256"))
        assertEquals(ImportStatus.FAILED.name, db.dao().attempt(preview.attemptId)!!.status)
        assertEquals(0, db.dao().eventCount())
        assertEquals(0, db.dao().documentCount())
        assertEquals(0, db.dao().rawRecordCount())
    }

    @Test
    fun confirmFailsWhenOriginalFileIsTruncated() = runBlocking {
        val preview = (repository.prepare(ProviderKey.ALIPAY, alipayInput()) as PrepareOutcome.Ready).preview
        val file = File(preview.localPath)
        val original = file.readBytes()
        file.writeBytes(original.copyOf(original.size / 2))

        val outcome = repository.confirm(preview.attemptId)

        assertTrue(outcome is ConfirmOutcome.Failed)
        assertTrue((outcome as ConfirmOutcome.Failed).message.contains("SHA-256"))
        assertEquals(0, db.dao().eventCount())
        assertEquals(0, db.dao().documentCount())
    }

    @Test
    fun confirmFailsWhenOriginalFileIsDeleted() = runBlocking {
        val preview = (repository.prepare(ProviderKey.ALIPAY, alipayInput()) as PrepareOutcome.Ready).preview
        assertTrue(File(preview.localPath).delete())

        val outcome = repository.confirm(preview.attemptId)

        assertTrue(outcome is ConfirmOutcome.Failed)
        assertEquals(ImportStatus.FAILED.name, db.dao().attempt(preview.attemptId)!!.status)
        assertEquals(0, db.dao().eventCount())
    }

    @Test
    fun transactionFailureRollsBackEverythingAndKeepsFailedAudit() = runBlocking {
        val preview = (repository.prepare(ProviderKey.ALIPAY, alipayInput()) as PrepareOutcome.Ready).preview
        repository.transactionFailureHook = { throw IllegalStateException("注入的事务失败") }

        val outcome = repository.confirm(preview.attemptId)

        val failed = outcome as ConfirmOutcome.Failed
        assertTrue(failed.message.contains("已回滚"))
        assertEquals(ImportStatus.FAILED.name, db.dao().attempt(preview.attemptId)!!.status)
        // 事务回滚：不留任何源文档、原始行、事件。
        assertEquals(0, db.dao().eventCount())
        assertEquals(0, db.dao().documentCount())
        assertEquals(0, db.dao().rawRecordCount())
        assertEquals(0, db.dao().eventCount())
    }

    @Test
    fun oversizedInputLeavesFailedAttemptWithoutSavingFile() = runBlocking {
        val oversized = ByteArray((StatementParser.MAX_FILE_BYTES + 1).toInt()) { 'a'.code.toByte() }

        val outcome = repository.prepare(ProviderKey.ALIPAY, StatementInput("huge.csv", oversized))

        val failed = outcome as PrepareOutcome.Failed
        assertTrue(failed.message.contains("上限"))
        val attempt = db.dao().attempt(failed.attemptId!!)!!
        assertEquals(ImportStatus.FAILED.name, attempt.status)
        assertEquals("", attempt.localPath)
        assertEquals(0, db.dao().eventCount())
    }

    @Test
    fun readFailureIsRecordedAsFailedAudit() = runBlocking {
        val attemptId = repository.recordFailure(
            provider = ProviderKey.CMB,
            fileName = "cmb_big.csv",
            sha256 = null,
            localPath = null,
            message = "文件超过 16 MiB 导入上限，未完整读取",
        )

        val attempt = db.dao().attempt(attemptId)!!
        assertEquals(ImportStatus.FAILED.name, attempt.status)
        assertEquals("cmb_big.csv", attempt.fileName)
        assertEquals("", attempt.sha256)
        assertTrue(attempt.errorMessage.orEmpty().contains("上限"))
        assertEquals(0, db.dao().eventCount())
    }

    // -------------------------------------------------------------- 溯源

    @Test
    fun rawRowsKeepProvenanceForParsedInvalidDuplicateAndFooterRows() = runBlocking {
        val csv = "交易时间,交易分类,交易对方,金额,收/支,交易状态,交易订单号\n" +
            "2026-09-01 10:00:00,餐饮,示例商户A,12.50,支出,交易成功,T-1001\n" +
            "2026-09-01 10:00:00,餐饮,示例商户A,12.50,支出,交易成功,T-1001\n" +
            "2026-09-02 10:00:00,餐饮,示例商户B,金额待确认,支出,交易成功,T-1002\n" +
            "------------------------示例页脚------------------------\n"
        val preview = (repository.prepare(
            ProviderKey.ALIPAY,
            StatementInput("alipay_provenance.csv", csv.toByteArray()),
        ) as PrepareOutcome.Ready).preview
        val committed = repository.confirm(preview.attemptId) as ConfirmOutcome.Committed

        val rows = db.dao().rawRecordsOf(committed.documentId)
        assertEquals(4, rows.size)
        assertEquals(listOf(2, 3, 4, 5), rows.map { it.rowIndex })
        assertEquals(RawRowStatus.PARSED.name, rows[0].parseStatus)
        assertEquals(RawRowStatus.DUPLICATE.name, rows[1].parseStatus)
        assertEquals(RawRowStatus.INVALID.name, rows[2].parseStatus)
        assertEquals(RawRowStatus.FOOTER.name, rows[3].parseStatus)

        val event = db.dao().eventsOnce(10).single()
        assertEquals(committed.documentId, event.documentId)
        assertEquals(2, event.sourceRowNumber)
        val projection = db.dao().recentEventsWithProvenance(10).first().single()
        assertEquals("alipay_provenance.csv", projection.fileName)
        assertEquals(2, projection.sourceRowNumber ?: -1)
    }

    @Test
    fun attemptsAndEventsSurviveDatabaseRecreation() = runBlocking {
        val dbName = "recreation-${System.nanoTime()}.db"
        val first = FinanceDatabase.open(context, dbName)
        val firstRepo = ImportRepository(first, sourceDirectory) { now }
        val preview = (firstRepo.prepare(ProviderKey.ALIPAY, alipayInput()) as PrepareOutcome.Ready).preview
        firstRepo.confirm(preview.attemptId)
        first.close()

        val reopened = FinanceDatabase.open(context, dbName)
        try {
            assertEquals(1, reopened.dao().attemptCount())
            assertEquals(2, reopened.dao().eventCount())
            val attempt = reopened.dao().attemptsOnce(10).single()
            assertEquals(ImportStatus.COMPLETED.name, attempt.status)
            assertEquals(2, attempt.committedEventCount)
            assertEquals(preview.sha256, attempt.sha256)
            val events = reopened.dao().recentEventsWithProvenance(10).first()
            assertEquals(2, events.size)
            assertTrue(events.all { it.fileName == "alipay_2026_09.csv" })
            assertTrue(events.all { it.sourceRowNumber != null })
        } finally {
            reopened.close()
        }
    }

    @Test
    fun failedAttemptIsVisibleAfterDatabaseRecreation() = runBlocking {
        val dbName = "failure-${System.nanoTime()}.db"
        val first = FinanceDatabase.open(context, dbName)
        val firstRepo = ImportRepository(first, sourceDirectory) { now }
        val failed = firstRepo.prepare(
            ProviderKey.ALIPAY,
            StatementInput("alipay_broken.zip", byteArrayOf(0x50, 0x4b, 0x03, 0x04)),
        ) as PrepareOutcome.Failed
        first.close()

        val reopened = FinanceDatabase.open(context, dbName)
        try {
            val attempt = reopened.dao().attempt(failed.attemptId!!)!!
            assertEquals(ImportStatus.FAILED.name, attempt.status)
            assertTrue(attempt.errorMessage.orEmpty().contains("ZIP"))
            assertEquals("alipay_broken.zip", attempt.fileName)
            assertEquals(StatementParser.sha256(byteArrayOf(0x50, 0x4b, 0x03, 0x04)), attempt.sha256)
            assertTrue(File(attempt.localPath).isFile)
            assertEquals(0, reopened.dao().eventCount())
            assertEquals(0, reopened.dao().documentCount())
        } finally {
            reopened.close()
        }
    }

    // ------------------------------------------------------------ 样本数据

    private fun alipayInput() = StatementInput("alipay_2026_09.csv", alipayCsv().toByteArray())

    private fun alipayCsv(): String = """
        支付宝交易记录明细查询（合成样本，非真实账单）
        交易时间,交易分类,交易对方,金额,收/支,交易状态,交易订单号
        2026-09-01 10:00:00,餐饮,示例商户A,12.50,支出,交易成功,T-1001
        2026-09-02 11:00:00,转账,示例商户B,100.00,收入,交易成功,T-1002
    """.trimIndent()

    private fun overlapCsv(): String = """
        交易时间,交易分类,交易对方,金额,收/支,交易状态,交易订单号
        2026-09-02 11:00:00,转账,示例商户B,100.00,收入,交易成功,T-1002
        2026-09-03 12:00:00,购物,示例商户C,66.60,支出,交易成功,T-1003
    """.trimIndent()

    private fun variantsCsv(onlyFirst: Boolean = false): String {
        val header = "交易时间,交易分类,交易对方,金额,收/支,交易状态,交易订单号"
        val first = "2026-09-05 18:10:00,购物,示例网店,299.00,支出,交易成功,T-2001"
        if (onlyFirst) return "$header\n$first"
        return buildString {
            appendLine(header)
            appendLine(first)
            appendLine("2026-09-05 20:10:00,购物,示例网店,299.00,支出,退款成功,T-2001")
            appendLine("2026-09-06 09:00:00,购物,示例网店,99.00,支出,交易关闭,T-2001")
        }.trimEnd()
    }

    private fun unnumberedCsv(withPreamble: Boolean, amount: String): String {
        val header = "交易日期,摘要,交易对方,借方金额,贷方金额,流水号"
        val row = "2026-09-10,消费,示例咖啡,$amount,,"
        return if (withPreamble) "招商银行明细导出（合成样本）\n$header\n$row" else "$header\n$row"
    }

    private fun unnumberedSequenceCsv(labels: List<String>, withPreamble: Boolean = false): String {
        val header = "交易日期,摘要,交易对方,借方金额,贷方金额,流水号"
        val rows = labels.mapIndexed { index, label ->
            val day = 11 + index
            "2026-09-${day.toString().padStart(2, '0')},消费,示例商户$label,${10 + index}.00,,"
        }
        return buildString {
            if (withPreamble) appendLine("招商银行明细导出（合成样本）")
            appendLine(header)
            rows.forEach(::appendLine)
        }.trimEnd()
    }

    private fun invalidOnlyCsv(): String = """
        交易时间,交易分类,交易对方,金额,收/支,交易状态,交易订单号
        2026-09-01 10:00:00,餐饮,示例商户,金额待确认,支出,交易成功,T-X
    """.trimIndent()
}
