package com.relos.personalfinance.data

import java.time.DateTimeException
import java.time.LocalDate
import java.time.LocalTime
import java.time.temporal.ChronoUnit

/**
 * 账单时间的**保守**解析：能确认才返回，不能确认一律 null（不猜日期）。
 *
 * 支持 `yyyy-MM-dd HH:mm:ss`、`yyyy-MM-dd HH:mm`、`yyyy-MM-dd`、`yyyy/MM/dd`、
 * `yyyy年MM月dd日`、紧凑 `yyyyMMdd`。招商银行流水常**只有日期没有时刻**：
 * 这种记录 [time] 为 null，时间比较自动退化成「按天」比较（见 [notEarlierThan] / [withinDays]），
 * 因此同一天的退款不会被误判成「早于消费」。
 */
data class EventInstant(val date: LocalDate, val time: LocalTime?) {
    val hasTimeOfDay: Boolean get() = time != null

    /** UTC 毫秒（只用于求差，不落库、不展示）。 */
    val epochMillis: Long
        get() = date.toEpochDay() * 86_400_000L + (time?.toSecondOfDay()?.toLong() ?: 0L) * 1_000L

    /** 本时间是否不早于 [other]：双方都有时刻才比到秒，否则只比日期。 */
    fun notEarlierThan(other: EventInstant): Boolean =
        if (hasTimeOfDay && other.hasTimeOfDay) epochMillis >= other.epochMillis else date >= other.date

    /** 与 [other] 的时间差是否在 [days] 天内（任一方无时刻时按天差比较）。 */
    fun withinDays(other: EventInstant, days: Long): Boolean =
        if (hasTimeOfDay && other.hasTimeOfDay) {
            Math.abs(epochMillis - other.epochMillis) <= days * 86_400_000L
        } else {
            Math.abs(ChronoUnit.DAYS.between(date, other.date)) <= days
        }
}

object EventTimeParser {
    private val COMPACT = Regex("^(\\d{4})(\\d{2})(\\d{2})$")
    private val DATE_TIME =
        Regex("^(\\d{4})-(\\d{1,2})-(\\d{1,2})(?:[ T](\\d{1,2}):(\\d{2})(?::(\\d{2}))?)?$")

    /** 解析失败、日期不存在（如 2 月 30 日）、空串一律返回 null。 */
    fun parse(text: String): EventInstant? {
        val raw = text.trim()
        if (raw.isEmpty()) return null
        // 常见标准格式快路径：yyyyMMdd、yyyy-MM-dd、yyyy-MM-dd HH:mm、yyyy-MM-dd HH:mm:ss（含 T 分隔），
        // 避免高频循环里逐条执行多次 replace + Regex。所有非常规写法原样回落下方正则逻辑。
        parseStandardFast(raw)?.let { return it }
        val normalized = raw
            .replace('年', '-')
            .replace('月', '-')
            .replace("日", "")
            .replace('/', '-')
            .replace('T', ' ')
            .trim()
        COMPACT.find(normalized)?.let { match ->
            val date = dateOf(match.groupValues[1], match.groupValues[2], match.groupValues[3])
                ?: return null
            return EventInstant(date, null)
        }
        val match = DATE_TIME.find(normalized) ?: return null
        val date = dateOf(match.groupValues[1], match.groupValues[2], match.groupValues[3]) ?: return null
        if (match.groupValues[4].isEmpty()) return EventInstant(date, null)
        val time = try {
            LocalTime.of(
                match.groupValues[4].toInt(),
                match.groupValues[5].toInt(),
                match.groupValues[6].takeIf { it.isNotEmpty() }?.toInt() ?: 0,
            )
        } catch (_: DateTimeException) {
            return null
        }
        return EventInstant(date, time)
    }

    private fun parseStandardFast(raw: String): EventInstant? {
        val len = raw.length
        if (len == 8) {
            val y = digits(raw, 0, 4)
            val m = digits(raw, 4, 2)
            val d = digits(raw, 6, 2)
            if (y < 0 || m < 0 || d < 0) return null
            val date = dateOfInt(y, m, d) ?: return null
            return EventInstant(date, null)
        }
        if (len != 10 && len != 16 && len != 19) return null
        val sep1 = raw[4]
        val sep2 = raw[7]
        if ((sep1 != '-' && sep1 != '/') || (sep2 != '-' && sep2 != '/')) return null
        val y = digits(raw, 0, 4)
        val m = digits(raw, 5, 2)
        val d = digits(raw, 8, 2)
        if (y < 0 || m < 0 || d < 0) return null
        val date = dateOfInt(y, m, d) ?: return null
        if (len == 10) return EventInstant(date, null)
        val sepT = raw[10]
        if ((sepT != ' ' && sepT != 'T') || raw[13] != ':') return null
        val hour = digits(raw, 11, 2)
        val minute = digits(raw, 14, 2)
        if (hour < 0 || minute < 0) return null
        val second = if (len == 19) {
            if (raw[16] != ':') return null
            val s = digits(raw, 17, 2)
            if (s < 0) return null
            s
        } else {
            0
        }
        val time = try {
            LocalTime.of(hour, minute, second)
        } catch (_: DateTimeException) {
            return null
        }
        return EventInstant(date, time)
    }

    private fun digits(s: String, start: Int, count: Int): Int {
        var value = 0
        for (i in start until start + count) {
            val c = s[i]
            if (c < '0' || c > '9') return -1
            value = value * 10 + (c - '0')
        }
        return value
    }

    private fun dateOfInt(year: Int, month: Int, day: Int): LocalDate? = try {
        LocalDate.of(year, month, day)
    } catch (_: DateTimeException) {
        null
    }

    private fun dateOf(year: String, month: String, day: String): LocalDate? = try {
        LocalDate.of(year.toInt(), month.toInt(), day.toInt())
    } catch (_: DateTimeException) {
        null
    }
}
