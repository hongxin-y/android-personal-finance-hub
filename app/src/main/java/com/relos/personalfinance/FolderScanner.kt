package com.relos.personalfinance

import android.content.ContentResolver
import android.net.Uri
import android.provider.DocumentsContract
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * v0.13.24 批量导入的「整个文件夹」入口。
 *
 * 用户反馈「还是得一个个选」——`OpenMultipleDocuments` 在系统选择器里仍然要求逐个点文件名，
 * 账单多的时候很折磨。这里走 `OpenDocumentTree`（选目录）＋ `DocumentsContract` 遍历，
 * 一次把目录里所有账单文件摊出来，让用户勾「要哪几份」。
 *
 * **不新增依赖**：没有引入 `androidx.documentfile`，直接用平台自带的
 * `DocumentsContract.buildChildDocumentsUriUsingTree` + `ContentResolver.query` 手写遍历。
 * 这样只依赖 API 21+ 就有的公开 API，不会为了一个文件列表多带一个库。
 */
internal object FolderScanner {

    /** 账单文件后缀白名单。目录里的图片、压缩包等一律忽略，避免把几百个文件塞给解析器。 */
    private val BILL_EXTENSIONS = setOf("csv", "txt", "pdf", "xlsx", "xls")

    /** 单次扫描上限：防用户误选「下载」这种超大目录时卡住界面。 */
    const val MAX_SCAN = 200

    /** 目录深度上限（账单一般就放在第一层，留两层给「账单/2026」这类习惯）。 */
    private const val MAX_DEPTH = 2

    data class ScannedFile(
        val uri: Uri,
        val name: String,
        val sizeBytes: Long,
        /** 相对根目录的子路径（例如 `2026/01月账单.pdf`），用于同类重名时区分。 */
        val relativePath: String,
    )

    /**
     * 列出 [treeUri] 下所有看起来是账单的文件。
     *
     * 失败（没有权限、目录读不出来）返回空的 [Result.failure]，由界面提示用户换一个目录，
     * 而不是抛异常把批量导入面板打崩。
     */
    suspend fun scan(resolver: ContentResolver, treeUri: Uri): Result<List<ScannedFile>> =
        withContext(Dispatchers.IO) {
            runCatching { scanBlocking(resolver, treeUri) }
        }

    private fun scanBlocking(resolver: ContentResolver, treeUri: Uri): List<ScannedFile> {
        val rootId = DocumentsContract.getTreeDocumentId(treeUri)
        val rootUri = DocumentsContract.buildDocumentUriUsingTree(treeUri, rootId)
        val found = mutableListOf<ScannedFile>()
        walk(resolver, treeUri, rootUri, "", 0, found)
        return found
            .sortedWith(compareBy({ it.relativePath.substringBeforeLast('/', "") }, { it.name }))
            .take(MAX_SCAN)
    }

    private fun walk(
        resolver: ContentResolver,
        treeUri: Uri,
        directoryUri: Uri,
        prefix: String,
        depth: Int,
        out: MutableList<ScannedFile>,
    ) {
        if (out.size >= MAX_SCAN) return
        val childrenUri = DocumentsContract.buildChildDocumentsUriUsingTree(
            treeUri,
            DocumentsContract.getDocumentId(directoryUri),
        )
        val projection = arrayOf(
            DocumentsContract.Document.COLUMN_DOCUMENT_ID,
            DocumentsContract.Document.COLUMN_DISPLAY_NAME,
            DocumentsContract.Document.COLUMN_MIME_TYPE,
            DocumentsContract.Document.COLUMN_SIZE,
        )
        val subdirectories = mutableListOf<Pair<Uri, String>>()
        resolver.query(childrenUri, projection, null, null, null)?.use { cursor ->
            val idIndex = cursor.getColumnIndexOrThrow(DocumentsContract.Document.COLUMN_DOCUMENT_ID)
            val nameIndex = cursor.getColumnIndexOrThrow(DocumentsContract.Document.COLUMN_DISPLAY_NAME)
            val mimeIndex = cursor.getColumnIndexOrThrow(DocumentsContract.Document.COLUMN_MIME_TYPE)
            val sizeIndex = cursor.getColumnIndex(DocumentsContract.Document.COLUMN_SIZE)
            while (cursor.moveToNext() && out.size < MAX_SCAN) {
                val documentId = cursor.getString(idIndex) ?: continue
                val name = cursor.getString(nameIndex) ?: continue
                val mime = cursor.getString(mimeIndex).orEmpty()
                val size = if (sizeIndex >= 0 && !cursor.isNull(sizeIndex)) cursor.getLong(sizeIndex) else 0L
                val childUri = DocumentsContract.buildDocumentUriUsingTree(treeUri, documentId)
                if (mime == DocumentsContract.Document.MIME_TYPE_DIR) {
                    if (depth < MAX_DEPTH) subdirectories += childUri to name
                    continue
                }
                if (!looksLikeBill(name, mime)) continue
                out += ScannedFile(
                    uri = childUri,
                    name = name,
                    sizeBytes = size,
                    relativePath = if (prefix.isEmpty()) name else "$prefix/$name",
                )
            }
        }
        subdirectories.forEach { (uri, name) ->
            if (out.size >= MAX_SCAN) return
            walk(resolver, treeUri, uri, if (prefix.isEmpty()) name else "$prefix/$name", depth + 1, out)
        }
    }

    /**
     * 判断一个文件名要不要当作账单。
     *
     * 微信/支付宝导出的是 `.csv`，招行是 `.pdf`，部分平台给 `.xlsx`；
     * 有些系统的「下载」目录会把 CSV 的 MIME 标成 `text/plain` 或干脆 `application/octet-stream`，
     * 所以后缀说了算，MIME 只作为兜底参考。
     */
    fun looksLikeBill(name: String, mime: String = ""): Boolean {
        val extension = name.substringAfterLast('.', "").lowercase()
        if (extension in BILL_EXTENSIONS) return true
        // 后缀缺失时退回 MIME 判断（例如某些网盘 App 返回 "1" 这种无后缀文件名）。
        if (extension.isEmpty() && mime.isNotBlank()) {
            return mime == "text/csv" ||
                mime == "text/comma-separated-values" ||
                mime == "application/pdf" ||
                mime.contains("spreadsheet") ||
                mime == "text/plain"
        }
        return false
    }

    /** 文件大小给人看的写法；未知大小时返回空串（不显示「0 B」误导用户）。 */
    fun sizeLabel(bytes: Long): String = when {
        bytes <= 0 -> ""
        bytes < 1024 -> "$bytes B"
        bytes < 1024 * 1024 -> "${bytes / 1024} KB"
        else -> String.format("%.1f MB", bytes / 1024.0 / 1024.0)
    }
}
