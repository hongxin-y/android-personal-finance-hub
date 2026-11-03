package com.relos.personalfinance.offline

import com.relos.personalfinance.data.ProviderKey
import java.io.File
import java.security.MessageDigest

/**
 * 真实账单目录的只读清单（离线回放 S1）。
 *
 * 为什么需要它：真实 CSV/XLSX/PDF 不能进 Git，也不能写死本机绝对路径。
 * 测试通过环境变量 `FINANCE_TEST_BILLS_DIR`（兼容规格里写的 `FINANCE_STATEMENTS_DIR`）
 * 指向本机目录；目录不存在或缺少必需文件时，真实账单测试一律报告 `SKIPPED_REAL_BILLS`，
 * **不允许**用合成样本冒充真实账单通过。
 *
 * 文件识别规则（不按路径硬编码）：
 * - 名称/内容里能认出的平台（支付宝 / 微信 / 招商银行）+ 文件格式；
 * - 招行信用卡对账单按 PDF 里解析出来的账单月份区分；
 * - 同名同格式出现多份时（本机存在 `xxx (1).pdf` 这类重复下载），按 SHA-256 去重，
 *   并在汇总里报告「重复下载」数量，避免把同一份文件当两份账单。
 */
object RealBillCatalog {
    const val ENV_PRIMARY = "FINANCE_TEST_BILLS_DIR"
    const val ENV_COMPAT = "FINANCE_STATEMENTS_DIR"
    const val SKIPPED_REAL_BILLS = "SKIPPED_REAL_BILLS"

    /** 清单里一份真实账单。 */
    data class Bill(
        /** 稳定逻辑标识（不含本机路径）：例如 ALIPAY-FULL / CMB-CC-2026-01。 */
        val key: String,
        val provider: ProviderKey,
        val format: Format,
        val fileName: String,
        val sha256: String,
        val sizeBytes: Long,
        val file: File,
        /** 信用卡账单月份（yyyy-MM）；非信用卡为 null。 */
        val statementMonth: String? = null,
        /** 导出覆盖区间（钱包账单从文件名解析）；未知为 null。 */
        val coverage: String? = null,
    ) {
        /** 本机绝对路径绝不进日志/报告/断言消息。 */
        override fun toString(): String = "$key(${provider.name},${format.name},${sha256.take(12)}…)"

        /** 脱敏展示名：只保留平台与格式，避免泄漏本机路径。 */
        val safeName: String get() = "$key · ${format.label}"
    }

    enum class Format(val label: String, val extension: String) {
        CSV("CSV", "csv"),
        XLSX("XLSX", "xlsx"),
        PDF("PDF", "pdf"),
    }

    data class Catalog(
        val bills: List<Bill>,
        val duplicateDownloads: List<String>,
        val rootHint: String?,
    ) {
        fun of(key: String): Bill? = bills.firstOrNull { it.key == key }

        fun require(key: String): Bill =
            of(key) ?: throw AssertionError("$SKIPPED_REAL_BILLS: 清单里没有 $key（现有：${bills.joinToString { it.key }}）")

        fun withFormat(format: Format): List<Bill> = bills.filter { it.format == format }

        /** 稳定顺序：先平台，再区间，最后文件名——与文件系统枚举顺序无关。 */
        fun ordered(): List<Bill> = bills.sortedWith(compareBy({ it.provider.name }, { it.key }))
    }

    /** 当前环境是否配置了真实账单目录。 */
    fun rootOrNull(): File? {
        val raw = System.getenv(ENV_PRIMARY)?.takeIf { it.isNotBlank() }
            ?: System.getenv(ENV_COMPAT)?.takeIf { it.isNotBlank() }
            ?: return null
        val dir = File(raw)
        return if (dir.isDirectory) dir else null
    }

    fun load(): Catalog {
        val root = rootOrNull()
            ?: throw SkipRealBills("未设置 $ENV_PRIMARY（或 $ENV_COMPAT），真实账单测试跳过")
        val files = root.listFiles { f: File -> f.isFile && !f.name.startsWith(".") }
            ?.sortedBy { it.name }
            .orEmpty()
        if (files.isEmpty()) throw SkipRealBills("账单目录为空：$ENV_PRIMARY")
        val seen = HashMap<String, MutableList<File>>()
        val duplicates = mutableListOf<String>()
        files.forEach { file ->
            val format = formatOf(file) ?: return@forEach
            val sha = sha256Of(file)
            val identity = "${format.name}:$sha"
            val list = seen.getOrPut(identity) { mutableListOf() }
            list += file
            if (list.size > 1) duplicates += "${file.name}（与 ${list.first().name} 内容相同）"
        }
        val bills = seen.map { (identity, group) ->
            val file = group.first()
            val format = Format.valueOf(identity.substringBefore(':'))
            billOf(file, format, identity.substringAfter(':'))
        }.filterNotNull()
        val ordered = bills.sortedWith(compareBy({ it.provider.name }, { it.key }, { it.sha256 }))
        if (ordered.isEmpty()) throw SkipRealBills("账单目录里没有可识别的 CSV/XLSX/PDF：$ENV_PRIMARY")
        return Catalog(ordered, duplicates.sorted(), rootHint = root.name)
    }

    private fun formatOf(file: File): Format? = when (file.extension.lowercase()) {
        "csv", "tsv", "txt" -> Format.CSV
        "xlsx" -> Format.XLSX
        "pdf" -> Format.PDF
        else -> null
    }

    private fun billOf(file: File, format: Format, sha256: String): Bill? {
        val name = file.name
        val coverage = Regex("""\((\d{8})-(\d{8})\)""").find(name)?.let { "${it.groupValues[1]}~${it.groupValues[2]}" }
        val range = coverage?.let { "${it.substring(0, 4)}.${it.substring(4, 6)}.${it.substring(6, 8)}~" +
            "${it.substring(9, 13)}.${it.substring(13, 15)}.${it.substring(15, 17)}" }
        return when {
            format == Format.PDF && name.contains("信用卡账单") -> {
                val month = Regex("""(\d{4})年(\d{2})月""").find(name)
                    ?: return null
                Bill(
                    key = "CMB-CC-${month.groupValues[1]}-${month.groupValues[2]}",
                    provider = ProviderKey.CMB,
                    format = format,
                    fileName = name,
                    sha256 = sha256,
                    sizeBytes = file.length(),
                    file = file,
                    statementMonth = "${month.groupValues[1]}-${month.groupValues[2]}",
                )
            }
            format == Format.PDF && name.contains("交易流水") -> Bill(
                key = "CMB-DEBIT",
                provider = ProviderKey.CMB,
                format = format,
                fileName = name,
                sha256 = sha256,
                sizeBytes = file.length(),
                file = file,
            )
            format == Format.PDF -> Bill(
                key = "CMB-PDF-${sha256.take(8)}",
                provider = ProviderKey.CMB,
                format = format,
                fileName = name,
                sha256 = sha256,
                sizeBytes = file.length(),
                file = file,
            )
            name.contains("微信") -> Bill(
                key = if (range != null && range.startsWith("2026.01.01")) "WX-FULL" else "WX-${range ?: sha256.take(8)}",
                provider = ProviderKey.WECHAT,
                format = format,
                fileName = name,
                sha256 = sha256,
                sizeBytes = file.length(),
                file = file,
                coverage = range,
            )
            name.contains("支付宝") -> Bill(
                key = if (range != null && range.startsWith("2026.01.01")) "ALI-FULL" else "ALI-${range ?: sha256.take(8)}",
                provider = ProviderKey.ALIPAY,
                format = format,
                fileName = name,
                sha256 = sha256,
                sizeBytes = file.length(),
                file = file,
                coverage = range,
            )
            else -> null
        }
    }

    fun sha256Of(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input ->
            val buffer = ByteArray(64 * 1024)
            while (true) {
                val read = input.read(buffer)
                if (read <= 0) break
                digest.update(buffer, 0, read)
            }
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }

    /** 不是测试失败：环境里没有真实账单时由测试自行报告 SKIPPED。 */
    class SkipRealBills(message: String) : RuntimeException(message)
}
