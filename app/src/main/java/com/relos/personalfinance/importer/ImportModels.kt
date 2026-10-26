package com.relos.personalfinance.importer

import com.relos.personalfinance.data.ImportAttemptEntity
import com.relos.personalfinance.data.ProviderKey

/**
 * 导入输入的可测试接缝：不依赖 SAF / ContentResolver，
 * 因此本机（JVM/Robolectric）可以直接用字节数组跑完整的仓库流程。
 */
data class StatementInput(
    val fileName: String?,
    val bytes: ByteArray,
    val mimeType: String? = null,
) {
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is StatementInput) return false
        return fileName == other.fileName && mimeType == other.mimeType && bytes.contentEquals(other.bytes)
    }

    override fun hashCode(): Int =
        (fileName?.hashCode() ?: 0) * 31 + (mimeType?.hashCode() ?: 0) * 31 + bytes.contentHashCode()
}

data class PreviewSample(
    val rowNumber: Int,
    val occurredAtText: String,
    val direction: String,
    val amountDecimal: String,
    val currency: String,
    val status: String,
    val eventType: String,
    val nativeId: String?,
    val needsReview: Boolean,
    /** v3：预览也展示「用途」，取不到的商户/商品就是空串（不猜）。 */
    val merchant: String = "",
    val product: String = "",
)

/** 预览结果：此时**没有**写入任何源文档或规范化事件。 */
data class ImportPreview(
    val attemptId: String,
    val provider: ProviderKey,
    val accountId: String,
    val fileName: String,
    val sha256: String,
    val localPath: String,
    val encoding: String,
    val delimiterLabel: String,
    val headerRowIndex: Int,
    val rawRowCount: Int,
    val parsedCount: Int,
    val invalidCount: Int,
    val duplicateInFileCount: Int,
    val duplicateExistingCount: Int,
    val crossFileCandidateCount: Int,
    val warnings: List<String>,
    val samples: List<PreviewSample>,
    val sampleLimit: Int,
)

sealed interface PrepareOutcome {
    data class Ready(val preview: ImportPreview) : PrepareOutcome

    /** 失败时尝试记录已以 FAILED 状态持久化，[message] 是中文原因。 */
    data class Failed(val attemptId: String?, val message: String) : PrepareOutcome
}

sealed interface ConfirmOutcome {
    data class Committed(
        val attemptId: String,
        val documentId: String,
        val insertedEvents: Int,
        val skippedExisting: Int,
        val needsReviewEvents: Int,
        val warnings: List<String>,
    ) : ConfirmOutcome

    /** 重复确认：不重复写入，直接返回首次结果。 */
    data class AlreadyCommitted(
        val attemptId: String,
        val documentId: String?,
        val committedEvents: Int,
    ) : ConfirmOutcome

    data class Failed(val attemptId: String?, val message: String) : ConfirmOutcome
}

sealed interface CancelOutcome {
    data class Cancelled(val attemptId: String) : CancelOutcome
    data class Failed(val attemptId: String?, val message: String) : CancelOutcome
}

/** 导入历史的读取封装，便于 UI 与测试复用。 */
data class ImportHistory(
    val attempts: List<ImportAttemptEntity>,
    val limit: Int,
)
