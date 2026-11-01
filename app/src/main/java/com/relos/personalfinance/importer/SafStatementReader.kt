package com.relos.personalfinance.importer

import android.content.ContentResolver
import android.net.Uri
import android.provider.OpenableColumns
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import java.io.InputStream

/**
 * SAF（Storage Access Framework）适配层：只负责把用户选中的 `content://` 变成
 * [StatementInput]（真实文件名 + 有界字节），业务逻辑全部在 [ImportRepository] 里，
 * 因此本机测试不需要真实 SAF provider。
 *
 * 读取失败时抛 [StatementReadException]（携带文件名），让 UI 能落一条失败审计记录，
 * 而不是只显示一条瞬时提示。
 */
class SafStatementReader(private val resolver: ContentResolver) {
    /**
     * @param knownName 调用方已经知道的文件名（例如批量导入时文件夹扫描出来的名字）。
     *   部分 provider 不返回 `DISPLAY_NAME`（某些网盘、下载管理器、`file://` URI 都是），
     *   这时用这个兜底，而不是把一份明明能读的文件判成「无法确定文件类型」。
     */
    suspend fun read(uri: Uri, knownName: String? = null): StatementInput = withContext(Dispatchers.IO) {
        val displayName = queryDisplayName(uri)
            ?: knownName?.trim()?.takeIf { it.isNotBlank() }
            ?: uri.lastPathSegment?.substringAfterLast('/')?.substringAfterLast('\\')?.takeIf { it.isNotBlank() }
        val mimeType = runCatching { resolver.getType(uri) }.getOrNull()
        val bytes = try {
            resolver.openInputStream(uri)?.use { stream -> readBounded(stream, displayName) }
                ?: throw StatementReadException(displayName, "无法读取所选文件，请重新选择")
        } catch (error: StatementReadException) {
            throw error
        } catch (error: Throwable) {
            throw StatementReadException(displayName, "读取文件失败：${error.message ?: error::class.java.simpleName}")
        }
        StatementInput(fileName = displayName, bytes = bytes, mimeType = mimeType)
    }

    private fun queryDisplayName(uri: Uri): String? = runCatching {
        resolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { cursor ->
            if (cursor.moveToFirst() && !cursor.isNull(0)) cursor.getString(0) else null
        }
    }.getOrNull()
        ?.substringAfterLast('/')
        ?.substringAfterLast('\\')
        ?.takeIf { it.isNotBlank() }

    private fun readBounded(stream: InputStream, fileName: String?): ByteArray {
        val out = ByteArrayOutputStream()
        val buffer = ByteArray(64 * 1024)
        var total = 0L
        while (true) {
            val read = stream.read(buffer)
            if (read < 0) break
            if (read == 0) continue
            total += read
            if (total > StatementParser.MAX_FILE_BYTES) {
                throw StatementReadException(
                    fileName = fileName,
                    message = "文件超过 ${StatementParser.MAX_FILE_BYTES / 1024 / 1024} MiB 导入上限，未完整读取；请拆分账单后再试",
                )
            }
            out.write(buffer, 0, read)
        }
        return out.toByteArray()
    }
}

/** SAF 读取阶段失败（文件过大、无法打开等）：必须能落审计记录。 */
class StatementReadException(
    val fileName: String?,
    message: String,
) : IllegalArgumentException(message)
