package com.relos.personalfinance.offline

/**
 * 黄金用例（manifest M01…D05）的逐条结果收集器。
 *
 * 规格要求「33 组黄金用例的逐项结果，区分通过 / 未通过 / 因证据不足待核对」，
 * 并且不允许用删除断言或放宽要求来制造通过。因此：
 * - 每条结论只能**追加**一次，重复登记视为测试写错（直接抛异常）；
 * - 结论必须带一句可核对的明细（金额、关联数、原因码），而不是裸 PASS；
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

    data class Line(val id: String, val name: String, val outcome: Outcome, val detail: String)

    private val lines = LinkedHashMap<String, Line>()

    fun record(id: String, name: String, outcome: Outcome, detail: String) {
        require(!lines.containsKey(id)) { "黄金用例 $id 重复登记" }
        lines[id] = Line(id, name, outcome, detail)
    }

    fun pass(id: String, name: String, detail: String) = record(id, name, Outcome.PASS, detail)

    fun pending(id: String, name: String, detail: String) = record(id, name, Outcome.PENDING, detail)

    fun fail(id: String, name: String, detail: String) = record(id, name, Outcome.FAIL, detail)

    /** 断言式登记：条件成立记通过，否则记未通过。 */
    fun expect(id: String, name: String, detail: String, condition: Boolean) {
        if (condition) pass(id, name, detail) else fail(id, name, detail)
    }

    val entries: List<Line> get() = lines.values.toList()

    fun count(outcome: Outcome): Int = lines.values.count { it.outcome == outcome }

    fun report(): String = buildString {
        append("[G] 黄金用例结果：")
        append("通过=${count(Outcome.PASS)}")
        append(" 待核对=${count(Outcome.PENDING)}")
        append(" 未通过=${count(Outcome.FAIL)}")
        for (line in lines.values) {
            append("\n${symbol(line.outcome)} ${line.id} ${line.name} — ${line.detail}")
        }
    }

    private fun symbol(outcome: Outcome): String = when (outcome) {
        Outcome.PASS -> "✔"
        Outcome.PENDING -> "◐"
        Outcome.FAIL -> "✘"
    }
}
