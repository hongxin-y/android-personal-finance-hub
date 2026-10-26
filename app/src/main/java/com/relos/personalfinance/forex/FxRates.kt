package com.relos.personalfinance.forex

import java.io.File
import java.io.IOException
import java.math.BigDecimal
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.time.LocalDate
import java.time.format.DateTimeParseException
import java.time.temporal.ChronoUnit

/** 传输层返回非 2xx 时抛出；404/422 用于判断"该源不支持此币种"。 */
class FxHttpException(val statusCode: Int, message: String) : Exception(message)

/** 响应不是可用的日参考价 CSV（表头/字段/取值不合规）时抛出，绝不折算成 0 或 1。 */
class FxResponseException(message: String) : Exception(message)

/** 一行已校验的日参考价：rate 表示 1 目标币种 = rate 原币种。 */
internal data class FxRateRow(val date: LocalDate, val rate: BigDecimal)

/** 交易日参考价最多回看的自然日数；超过即视为缺失，不用未来行或最新汇率顶替。 */
internal const val FX_MAX_GAP_DAYS = 7L

/** 一个 币种×目标×年份×数据源 的已验证序列。 */
internal class FxSeries(
    val provider: String,
    val source: String,
    val rows: List<FxRateRow>,
    val unsupported: Boolean,
    val fromCache: Boolean,
    val fetchedOn: LocalDate?,
) {
    /** 取 rateDate <= date 且间隔不超过 7 天的最近一行；rows 已按日期升序。 */
    fun pick(date: LocalDate): FxRateRow? {
        for (index in rows.indices.reversed()) {
            val row = rows[index]
            if (row.date.isAfter(date)) continue
            return if (ChronoUnit.DAYS.between(row.date, date) <= FX_MAX_GAP_DAYS) row else null
        }
        return null
    }

    fun covers(dates: List<LocalDate>): Boolean = dates.all { pick(it) != null }
}

internal object FxCsv {
    const val HEADER = "date,base,quote,rate"

    /** 严格解析官方 `date,base,quote,rate`；base/quote/日期范围/正数/重复冲突逐项校验。 */
    fun parse(
        text: String,
        expectedBase: String,
        expectedQuote: String,
        from: LocalDate,
        to: LocalDate,
    ): List<FxRateRow> {
        val lines = text.removePrefix("\uFEFF").split('\n').map { it.trimEnd('\r') }
        val body = lines.dropLastWhile { it.isBlank() }
        if (body.isEmpty()) throw FxResponseException("空响应")
        if (body.first().trim() != HEADER) {
            throw FxResponseException("CSV 表头不符：${body.first().trim().take(60)}")
        }
        val rows = LinkedHashMap<LocalDate, BigDecimal>()
        var dataRows = 0
        for (raw in body.drop(1)) {
            val line = raw.trim()
            if (line.isEmpty()) throw FxResponseException("CSV 含空行")
            val fields = line.split(',')
            if (fields.size != 4) throw FxResponseException("CSV 列数不符：$line")
            val date = parseIsoDate(fields[0].trim()) ?: throw FxResponseException("无效日期：${fields[0].trim()}")
            if (date.isAfter(to)) throw FxResponseException("日期超出请求范围：$date")
            dataRows++
            // 官方 v2 会附带请求起点前最近一行作为衔接值；它无法为本年任一天提供 7 天内参考价，直接忽略。
            if (date.isBefore(from)) continue
            if (!fields[1].trim().equals(expectedBase, ignoreCase = true)) {
                throw FxResponseException("base 不符：${fields[1].trim()}")
            }
            if (!fields[2].trim().equals(expectedQuote, ignoreCase = true)) {
                throw FxResponseException("quote 不符：${fields[2].trim()}")
            }
            val rate = parseRate(fields[3].trim())
            val previous = rows.put(date, rate)
            if (previous != null && previous.compareTo(rate) != 0) {
                throw FxResponseException("同日汇率冲突：$date ${previous.toPlainString()} / ${rate.toPlainString()}")
            }
        }
        if (dataRows > 0 && rows.isEmpty()) throw FxResponseException("响应日期全部超出请求范围")
        return rows.entries.sortedBy { it.key }.map { FxRateRow(it.key, it.value) }
    }

    fun parseRate(text: String): BigDecimal {
        if (text.length > 128) throw FxResponseException("汇率文本过长")
        val rate = try {
            BigDecimal(text)
        } catch (e: NumberFormatException) {
            throw FxResponseException("非十进制汇率：$text")
        }
        if (rate.signum() <= 0) throw FxResponseException("汇率必须为正：$text")
        if (rate.precision() > 64 || kotlin.math.abs(rate.scale().toLong()) > 64) throw FxResponseException("汇率精度或量级超出处理上限")
        return rate
    }

    fun parseIsoDate(text: String): LocalDate? = try {
        LocalDate.parse(text)
    } catch (e: DateTimeParseException) {
        null
    }
}

/**
 * app 私有 cacheDirectory 下的普通日参考价 CSV，按 年份/目标/币种/数据源 分文件。
 * 写入前先完成校验，再用同目录临时文件原子替换。
 */
internal class FxRateCache(private val directory: File) {
    fun fileFor(target: String, currency: String, year: Int, provider: String): File =
        File(directory, "fx-$year-$target-$currency-$provider.csv")

    fun read(target: String, currency: String, year: Int, provider: String, source: String): FxSeries? {
        val file = fileFor(target, currency, year, provider)
        if (!file.isFile) return null
        val text = try {
            file.readText(Charsets.UTF_8)
        } catch (e: IOException) {
            return null
        }
        val lines = text.removePrefix("\uFEFF").split('\n').map { it.trimEnd('\r') }
        if (lines.firstOrNull()?.trim() != VERSION) return null
        val meta = LinkedHashMap<String, String>()
        var index = 1
        while (index < lines.size && lines[index].trimStart().startsWith("#")) {
            val entry = lines[index].trim().removePrefix("#")
            val separator = entry.indexOf('=')
            if (separator > 0) meta[entry.substring(0, separator).trim()] = entry.substring(separator + 1).trim()
            index++
        }
        val fetchedOn = meta["fetched"]?.let { FxCsv.parseIsoDate(it) } ?: return null
        when (meta["status"]) {
            STATUS_UNSUPPORTED -> return FxSeries(provider, source, emptyList(), true, true, fetchedOn)
            STATUS_OK -> Unit
            else -> return null
        }
        val from = meta["from"]?.let { FxCsv.parseIsoDate(it) } ?: return null
        val to = meta["to"]?.let { FxCsv.parseIsoDate(it) } ?: return null
        val rows = try {
            FxCsv.parse(lines.drop(index).joinToString("\n"), target, currency, from, to)
        } catch (e: FxResponseException) {
            return null
        }
        return FxSeries(provider, source, rows, false, true, fetchedOn)
    }

    fun write(
        target: String,
        currency: String,
        year: Int,
        provider: String,
        source: String,
        fetchedOn: LocalDate,
        from: LocalDate,
        to: LocalDate,
        rows: List<FxRateRow>,
    ) {
        val content = buildString {
            append(VERSION).append('\n')
            append("#fetched=").append(fetchedOn).append('\n')
            append("#source=").append(source).append('\n')
            append("#status=").append(STATUS_OK).append('\n')
            append("#from=").append(from).append('\n')
            append("#to=").append(to).append('\n')
            append(FxCsv.HEADER).append('\n')
            rows.forEach { row ->
                append(row.date).append(',').append(target).append(',').append(currency)
                    .append(',').append(row.rate.toPlainString()).append('\n')
            }
        }
        store(fileFor(target, currency, year, provider), content)
    }

    fun writeUnsupported(
        target: String,
        currency: String,
        year: Int,
        provider: String,
        source: String,
        fetchedOn: LocalDate,
    ) {
        val content = buildString {
            append(VERSION).append('\n')
            append("#fetched=").append(fetchedOn).append('\n')
            append("#source=").append(source).append('\n')
            append("#status=").append(STATUS_UNSUPPORTED).append('\n')
        }
        store(fileFor(target, currency, year, provider), content)
    }

    private fun store(file: File, content: String) {
        val dir = file.parentFile
        if (dir != null && !dir.isDirectory && !dir.mkdirs()) throw IOException("无法创建缓存目录")
        val temp = File(dir ?: File("."), "${file.name}.tmp")
        temp.writeText(content, Charsets.UTF_8)
        try {
            Files.move(
                temp.toPath(),
                file.toPath(),
                StandardCopyOption.REPLACE_EXISTING,
                StandardCopyOption.ATOMIC_MOVE,
            )
        } catch (e: AtomicMoveNotSupportedException) {
            Files.move(temp.toPath(), file.toPath(), StandardCopyOption.REPLACE_EXISTING)
        } finally {
            if (temp.exists()) temp.delete()
        }
    }

    private companion object {
        const val VERSION = "#fx-cache-v1"
        const val STATUS_OK = "ok"
        const val STATUS_UNSUPPORTED = "unsupported"
    }
}
