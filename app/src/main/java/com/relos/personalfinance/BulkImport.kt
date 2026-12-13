package com.relos.personalfinance

import com.relos.personalfinance.data.ProviderKey
import com.relos.personalfinance.importer.ImportPreview

/**
 * v0.13.23 批量导入：一次选中多个账单文件时，逐个排队预览。
 *
 * 审计 §10 要求「同一文件重复导入」与「删除一整份账单」都不能静默批量更改，
 * 所以批量导入**不跳过逐份预览**：队列先一次性把每份文件读完、解析完，
 * 把每份的识别笔数 / 重复笔数 / 失败原因摆出来，用户看过之后再决定导哪几份。
 *
 * 状态机：`QUEUED → PARSING → READY / FAILED → COMMITTING → IMPORTED / FAILED`。
 * 只有 [READY] 的条目能被提交，[FAILED] 的条目留在列表里说明原因、可单独重试或移除。
 */
data class BulkImportItem(
    /** 队列内稳定 id（与 attemptId 无关：解析失败时根本没有 attempt）。 */
    val queueId: String,
    val fileName: String,
    /** 这份文件用哪个平台解析。批量导入允许队列里混着不同来源。 */
    val provider: ProviderKey,
    val state: BulkImportState = BulkImportState.QUEUED,
    /** 解析成功后的预览（尚未提交）；用于展示笔数与提供逐份确认。 */
    val preview: ImportPreview? = null,
    /** 失败原因 / 提交结果说明。 */
    val message: String? = null,
    /** 提交成功后写入了多少条（重复被跳过的也一并说明）。 */
    val insertedEvents: Int = 0,
    val skippedExisting: Int = 0,
) {
    val isReady: Boolean get() = state == BulkImportState.READY
    val isPending: Boolean get() = state == BulkImportState.QUEUED || state == BulkImportState.PARSING
}

enum class BulkImportState(val label: String) {
    QUEUED("等待解析"),
    PARSING("正在解析…"),
    /** 解析完成，等待用户确认写入。 */
    READY("待确认"),
    COMMITTING("正在写入…"),
    IMPORTED("已导入"),
    FAILED("未导入"),
}

/**
 * 批量导入面板的整体状态。为空（null）时界面不显示这个面板 ——
 * 单文件导入仍然走原来的「选文件 → 预览卡 → 确认」路径，行为完全不变。
 */
data class BulkImportSession(
    val items: List<BulkImportItem> = emptyList(),
    /** 队列是否还在解析（期间「全部导入」按钮禁用）。 */
    val parsing: Boolean = false,
    /** 已经处理到第几份 / 共几份，用于进度提示。 */
    val parsedCount: Int = 0,
    /** 队列里某一份正在写入账本时，禁止并发提交。 */
    val committing: Boolean = false,
) {
    val total: Int get() = items.size
    val readyCount: Int get() = items.count { it.isReady }
    val failedCount: Int get() = items.count { it.state == BulkImportState.FAILED }
    val importedCount: Int get() = items.count { it.state == BulkImportState.IMPORTED }
    val finished: Boolean get() = !parsing && !committing &&
        items.none { it.isPending || it.state == BulkImportState.COMMITTING }
    val hasWorkLeft: Boolean get() = readyCount > 0 || items.any { it.isPending }
    /** 需要用户回到导入页处理的状态；全部已导入的历史结果不再显示红点。 */
    val hasAttention: Boolean get() = readyCount > 0 || failedCount > 0 || items.any { it.isPending || it.state == BulkImportState.COMMITTING }

    fun summary(): String = buildString {
        append("共 $total 份")
        if (readyCount > 0) append("，$readyCount 份待确认")
        if (importedCount > 0) append("，$importedCount 份已导入")
        if (failedCount > 0) append("，$failedCount 份未导入")
    }
}

/**
 * v0.13.24：选目录后摊出来的文件清单，等用户勾选要导入哪几份。
 *
 * 与 [BulkImportSession] 分开：这一步还没开始解析，只是「挑文件」。
 * 用户勾完点「导入选中的 N 份」才转成 [BulkImportSession]。
 */
internal data class FolderPickState(
    val folderName: String = "",
    val files: List<FolderScanner.ScannedFile> = emptyList(),
    /** 被用户勾中的 uri（默认全选，账单目录通常都要导）。 */
    val selected: Set<String> = emptySet(),
    /** 是否已到扫描上限（提示用户还有更多没列出来）。 */
    val truncated: Boolean = false,
    val error: String? = null,
) {
    val selectedCount: Int get() = files.count { it.uri.toString() in selected }
    val allSelected: Boolean get() = files.isNotEmpty() && selectedCount == files.size

    fun toggle(uri: String): FolderPickState =
        copy(selected = if (uri in selected) selected - uri else selected + uri)

    fun selectAll(select: Boolean): FolderPickState =
        copy(selected = if (select) files.map { it.uri.toString() }.toSet() else emptySet())
}
