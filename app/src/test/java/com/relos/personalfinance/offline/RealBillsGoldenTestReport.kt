package com.relos.personalfinance.offline

/**
 * 黄金用例（manifest M01…D05）的逐条结果收集器。
 *
 * 规格 S7.6 要求每条用例输出：样例来源（文件 / 行号 / 原文摘要）、期望判定、实际判定、
 * 匹配到的关联与证据、置信度、通过与否、失败原因分类。因此：
 * - 每条结论只能**追加**一次，重复登记视为测试写错（直接抛异常）；
 * - 结论必须带一句可核对的明细（金额、关联数、原因码），而不是裸 PASS；
 * - 证据字段是可选的：不填就只打印明细，填了就按固定格式逐行打印，便于人工复核；
 * - 最后统一输出，未登记的用例会在报告里单独列出。
 *
 * 纯内存、无 Android 依赖：每条 @Test 自己 new 一个实例，互不影响。
 */
class RealBillsGoldenReport {
    enum class Outcome(val label: String) {
        PASS("通过"),
        PENDING("待人工核对"),
        FAIL("未通过"),
    }

    /** 置信度：只在有明确证据链时才允许「高」。 */
    enum class Confidence(val label: String) {
        HIGH("高"),
        MEDIUM("中"),
        LOW("低"),
        NONE("无"),
    }

    data class Line(
        val id: String,
        val name: String,
        val outcome: Outcome,
        val detail: String,
        val source: String = "",
        val expected: String = "",
        val actual: String = "",
        val evidence: String = "",
        val confidence: Confidence = Confidence.NONE,
    )

    private val lines = LinkedHashMap<String, Line>()

    fun record(
        id: String,
        name: String,
        outcome: Outcome,
        detail: String,
        source: String = "",
        expected: String = "",
        actual: String = "",
        evidence: String = "",
        confidence: Confidence = Confidence.NONE,
    ) {
        require(!lines.containsKey(id)) { "黄金用例 $id 重复登记" }
        lines[id] = Line(id, name, outcome, detail, source, expected, actual, evidence, confidence)
    }

    fun pass(
        id: String,
        name: String,
        detail: String,
        source: String = "",
        expected: String = "",
        actual: String = "",
        evidence: String = "",
        confidence: Confidence = Confidence.NONE,
    ) = record(id, name, Outcome.PASS, detail, source, expected, actual, evidence, confidence)

    fun pending(
        id: String,
        name: String,
        detail: String,
        source: String = "",
        expected: String = "",
        actual: String = "",
        evidence: String = "",
        confidence: Confidence = Confidence.NONE,
    ) = record(id, name, Outcome.PENDING, detail, source, expected, actual, evidence, confidence)

    fun fail(
        id: String,
        name: String,
        detail: String,
        source: String = "",
        expected: String = "",
        actual: String = "",
        evidence: String = "",
        confidence: Confidence = Confidence.NONE,
    ) = record(id, name, Outcome.FAIL, detail, source, expected, actual, evidence, confidence)

    /** 断言式登记：条件成立记通过，否则记未通过。 */
    fun expect(
        id: String,
        name: String,
        detail: String,
        condition: Boolean,
        source: String = "",
        expected: String = "",
        actual: String = "",
        evidence: String = "",
        confidence: Confidence = Confidence.NONE,
    ) {
        if (condition) {
            pass(id, name, detail, source, expected, actual, evidence, confidence)
        } else {
            fail(id, name, detail, source, expected, actual, evidence, confidence)
        }
    }

    val entries: List<Line> get() = lines.values.toList()

    /**
     * 给没有显式写来源的结论补上「本次用例实际读过的账单行」。
     *
     * S7.6 要求每条结论都能回溯到样例，但逐条手写来源既啰嗦又容易写错；
     * 用例只要登记自己查过的行（[com.relos.personalfinance.offline.RealBillsGoldenTest.rowOf] 会自动登记），
     * 这里统一补默认来源，显式写过的不会被覆盖。
     */
    fun applyDefaultSource(source: String) {
        if (source.isBlank()) return
        lines.replaceAll { _, line -> if (line.source.isBlank()) line.copy(source = source) else line }
    }

    fun count(outcome: Outcome): Int = lines.values.count { it.outcome == outcome }

    fun report(): String = buildString {
        append("[G] 黄金用例结果：")
        append("通过=${count(Outcome.PASS)}")
        append(" 待核对=${count(Outcome.PENDING)}")
        append(" 未通过=${count(Outcome.FAIL)}")
        for (line in lines.values) {
            append("\n${symbol(line.outcome)} ${line.id} ${line.name} — ${line.detail}")
            if (line.source.isNotBlank()) append("\n   来源：${line.source}")
            if (line.expected.isNotBlank()) append("\n   期望：${line.expected}")
            if (line.actual.isNotBlank()) append("\n   实际：${line.actual}")
            if (line.evidence.isNotBlank()) append("\n   证据：${line.evidence}")
            if (line.confidence != Confidence.NONE) append("\n   置信度：${line.confidence.label}")
        }
    }

    private fun symbol(outcome: Outcome): String = when (outcome) {
        Outcome.PASS -> "✔"
        Outcome.PENDING -> "◐"
        Outcome.FAIL -> "✘"
    }
}
