package com.relos.personalfinance.importer

import net.lingala.zip4j.ZipFile
import net.lingala.zip4j.exception.ZipException
import net.lingala.zip4j.model.FileHeader
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.charset.Charset
import java.util.Locale
import java.util.zip.DataFormatException

sealed interface ZipExtractResult {
    data class Extracted(val entries: List<StatementInput>) : ZipExtractResult
    data class PasswordRequired(val innerFileNames: List<String>) : ZipExtractResult
    data object WrongPassword : ZipExtractResult
    data class Unsupported(val reason: String) : ZipExtractResult
}

/**
 * 安全的本地 ZIP 账单解压器（支持标准 ZipCrypto 与 WinZip AES 加密压缩包）。
 *
 * - 密码只在内存中使用一次，绝不落盘、不写日志。
 * - 读取时按实际解压字节做上限限制，防压缩炸弹；文件名剥离路径前缀，防路径穿越。
 * - 自动兼容 UTF-8 与 GB18030 中文压缩包条目名。
 */
internal object ZipStatementExtractor {
    private const val MAX_ENTRIES = 16
    private const val MAX_TOTAL_BYTES = StatementParser.MAX_FILE_BYTES
    private val SUPPORTED_EXTENSIONS = setOf("csv", "tsv", "txt", "xlsx", "pdf")

    fun extract(
        zipFileName: String,
        zipBytes: ByteArray,
        password: String? = null,
        tempDir: File? = null,
    ): ZipExtractResult {
        if (zipBytes.size < 22 || zipBytes[0] != 0x50.toByte() || zipBytes[1] != 0x4B.toByte()) {
            return ZipExtractResult.Unsupported("文件「$zipFileName」不是有效的 ZIP 压缩包")
        }
        val scratch = File.createTempFile("bill_zip_", ".zip", tempDir)
        try {
            scratch.writeBytes(zipBytes)
            val utf8Charset = Charsets.UTF_8
            val gbkCharset = runCatching { Charset.forName("GB18030") }.getOrDefault(utf8Charset)
            val chosenCharset = pickCharset(scratch, utf8Charset, gbkCharset)
            val zipFile = ZipFile(scratch).apply { charset = chosenCharset }
            val headers = try {
                zipFile.fileHeaders.orEmpty()
            } catch (_: Exception) {
                return ZipExtractResult.Unsupported("压缩包「$zipFileName」结构损坏或格式不受支持")
            }

            val candidates = headers.filter { isSupportedBillHeader(it) }
            if (candidates.isEmpty()) {
                return ZipExtractResult.Unsupported(
                    "压缩包「$zipFileName」中没有可导入的 CSV/TSV/XLSX/PDF 账单文件",
                )
            }
            if (candidates.size > MAX_ENTRIES) {
                return ZipExtractResult.Unsupported(
                    "压缩包「$zipFileName」包含超过 $MAX_ENTRIES 个账单文件，请拆分后导入",
                )
            }

            val hasEncrypted = candidates.any { it.isEncrypted }
            val cleanPassword = password?.trim()?.takeIf { it.isNotEmpty() }
            if (hasEncrypted && cleanPassword == null) {
                return ZipExtractResult.PasswordRequired(candidates.map { safeBaseName(it.fileName) })
            }
            if (hasEncrypted && cleanPassword != null) {
                zipFile.setPassword(cleanPassword.toCharArray())
            }

            val extracted = ArrayList<StatementInput>(candidates.size)
            var totalBytes = 0L
            for (header in candidates) {
                val baseName = safeBaseName(header.fileName)
                val entryBytes = try {
                    readBounded(zipFile, header, MAX_TOTAL_BYTES - totalBytes)
                } catch (error: ZipException) {
                    if (header.isEncrypted && isWrongPasswordError(error)) {
                        return ZipExtractResult.WrongPassword
                    }
                    return ZipExtractResult.Unsupported("解压「$baseName」失败：${error.message ?: "压缩包异常"}")
                } catch (error: Exception) {
                    if (header.isEncrypted && isDecryptionFailure(error)) {
                        return ZipExtractResult.WrongPassword
                    }
                    return ZipExtractResult.Unsupported("解压「$baseName」失败：${error.message ?: "文件损坏"}")
                }
                if (entryBytes == null) {
                    return ZipExtractResult.Unsupported(
                        "压缩包「$zipFileName」解压后超过 ${MAX_TOTAL_BYTES / 1024 / 1024} MiB 导入上限，已停止解压",
                    )
                }
                totalBytes += entryBytes.size
                // ZipCrypto 有极低概率（1/256）在错误密码下通过首字节校验并输出乱码，
                // 对 PDF 和 XLSX 再校验魔数，避免错误密码误判成“文件损坏”。
                if (header.isEncrypted && !matchesExpectedSignature(baseName, entryBytes)) {
                    return ZipExtractResult.WrongPassword
                }
                extracted += StatementInput(
                    fileName = baseName,
                    bytes = entryBytes,
                    mimeType = mimeTypeFor(baseName),
                )
            }
            return ZipExtractResult.Extracted(extracted)
        } finally {
            runCatching { scratch.delete() }
        }
    }

    private fun pickCharset(file: File, utf8: Charset, fallback: Charset): Charset {
        val utf8Headers = runCatching { ZipFile(file).apply { charset = utf8 }.fileHeaders }.getOrNull().orEmpty()
        if (utf8Headers.isEmpty()) return utf8
        val looksBroken = utf8Headers.any { !it.isFileNameUTF8Encoded && it.fileName.contains('\uFFFD') }
        return if (looksBroken) fallback else utf8
    }

    private fun isSupportedBillHeader(header: FileHeader): Boolean {
        if (header.isDirectory) return false
        val rawName = header.fileName.orEmpty().replace('\\', '/')
        if (rawName.startsWith("__MACOSX/") || rawName.contains("/__MACOSX/")) return false
        val base = safeBaseName(rawName)
        if (base.isBlank() || base.startsWith("._")) return false
        val ext = base.substringAfterLast('.', "").lowercase(Locale.ROOT)
        return ext in SUPPORTED_EXTENSIONS
    }

    private fun safeBaseName(name: String): String =
        name.replace('\\', '/').substringAfterLast('/').trim()

    private fun readBounded(zipFile: ZipFile, header: FileHeader, remainingBudget: Long): ByteArray? {
        if (remainingBudget <= 0L) return null
        zipFile.getInputStream(header).use { input ->
            val out = ByteArrayOutputStream()
            val buffer = ByteArray(8192)
            var total = 0L
            while (true) {
                val n = input.read(buffer)
                if (n < 0) break
                total += n
                if (total > remainingBudget) return null
                out.write(buffer, 0, n)
            }
            return out.toByteArray()
        }
    }

    private fun isWrongPasswordError(error: ZipException): Boolean = when (error.type) {
        ZipException.Type.WRONG_PASSWORD,
        ZipException.Type.CHECKSUM_MISMATCH,
        -> true
        else -> {
            val msg = error.message.orEmpty().lowercase(Locale.ROOT)
            "wrong password" in msg || "crc" in msg || "checksum" in msg || "invalid stored block" in msg ||
                "unknown compression" in msg || "oversubscribed" in msg
        }
    }

    private fun isDecryptionFailure(error: Throwable): Boolean {
        var cur: Throwable? = error
        while (cur != null) {
            if (cur is DataFormatException) return true
            if (cur is ZipException && isWrongPasswordError(cur)) return true
            val msg = cur.message.orEmpty().lowercase(Locale.ROOT)
            if ("wrong password" in msg || "crc" in msg || "invalid" in msg || "corrupt" in msg || "eof" in msg) {
                return true
            }
            cur = cur.cause
        }
        return false
    }

    private fun matchesExpectedSignature(fileName: String, bytes: ByteArray): Boolean {
        if (bytes.isEmpty()) return false
        val ext = fileName.substringAfterLast('.', "").lowercase(Locale.ROOT)
        return when (ext) {
            "pdf" -> bytes.size >= 5 && bytes.take(5).toByteArray().toString(Charsets.US_ASCII) == "%PDF-"
            "xlsx" -> bytes.size >= 4 && bytes[0] == 0x50.toByte() && bytes[1] == 0x4B.toByte()
            else -> true
        }
    }

    private fun mimeTypeFor(fileName: String): String = when (fileName.substringAfterLast('.', "").lowercase(Locale.ROOT)) {
        "csv" -> "text/csv"
        "tsv" -> "text/tab-separated-values"
        "txt" -> "text/plain"
        "xlsx" -> "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet"
        "pdf" -> "application/pdf"
        else -> "application/octet-stream"
    }
}
