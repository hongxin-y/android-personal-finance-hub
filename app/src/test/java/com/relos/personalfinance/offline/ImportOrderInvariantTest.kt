package com.relos.personalfinance.offline

import kotlinx.coroutines.runBlocking
import org.junit.Test

/**
 * S7.1：导入顺序无关性与幂等性**严格验收**。
 *
 * 与 v0.14.x 的区别：这里**没有任何金额容忍**。除了「导入尝试次数 / 审计日志 / 原始文档引用数」
 * 之外，任何关键财务指标的差异都算失败：
 *
 * | 指标 | 允许差异 |
 * | --- | --- |
 * | 有效经济事件多重集 | 0 |
 * | 个人总支出 / 总收入 | ¥0.00 |
 * | 现金流入 / 流出 | ¥0.00 |
 * | 退款抵扣金额 | ¥0.00 |
 * | 分类统计金额 | ¥0.00 |
 * | 本人互转判断 | 0 项 |
 * | 确定性退款及跨源关联 | 0 项 |
 * | 同笔重复计费 | 0 项 |
 *
 * 事件集合一律按**多重集**比较（`EconomicSnapshot.eventFacts` / `eventKeys`），
 * 不使用 `toSet()`：同一份账单里两笔完全相同的真实消费必须被计成两笔。
 */
class ImportOrderInvariantTest : OfflineReplayTestCase() {
    /** 打印完整差异（含来源交易原文），失败时作为断言消息。 */
    private fun report(name: String, left: EconomicSnapshot, right: EconomicSnapshot): String {
        val diff = left.compareTo(right)
        return "[S2] $name\n" + diff.report("A", "B")
    }

    /**
     * 严格对照：只允许「文档原始行数 / 文档数」不同（重叠导出、重复导入场景），
     * 其余任何差异——包括金额、分类、关联、决定、事件多重集——都判失败。
     */
    private fun assertSame(
        name: String,
        left: EconomicSnapshot,
        right: EconomicSnapshot,
        allowDocumentDiffs: Boolean = false,
    ) {
        val diff = left.compareTo(right)
        val scalarDiffs = diff.scalarDiffs.filterNot { allowDocumentDiffs && it.startsWith("文档") }
        val detail = report(name, left, right)
        println(detail)
        val strict = scalarDiffs.isEmpty() &&
            diff.categoryDiffs.isEmpty() &&
            diff.eventOnlyInLeft.isEmpty() &&
            diff.eventOnlyInRight.isEmpty() &&
            diff.eventKeyDiffs.isEmpty() &&
            diff.refundLinkDiffs.isEmpty() &&
            diff.crossSourceDiffs.isEmpty() &&
            diff.decisionDiffs.isEmpty() &&
            diff.physicalDuplicateDiffs.isEmpty()
        assert(strict) {
            "关键财务指标必须完全一致（只允许文档引用数不同）：\n$detail"
        }
    }

    private var forwardImportReport: String = ""

    @Test
    fun reversedImportOrderProducesIdenticalEconomicFacts() = runBlocking {
        val bills = allBills()
        val forward = replay.importAll(bills).let {
            forwardImportReport = replay.importReport()
            reconcileAll()
            snapshot()
        }
        freshLedger()
        val reverse = replay.importAll(bills.reversed()).let {
            reconcileAll()
            snapshot()
        }
        println("[S2] 正序导入：$forwardImportReport")
        println("[S2] 逆序事件数=${reverse.sourceEventCount} / 正序事件数=${forward.sourceEventCount}")
        assertSame("正序 ↔ 逆序", forward, reverse)
    }

    @Test
    fun platformGroupOrderDoesNotMatter() = runBlocking {
        val byProvider = allBills().groupBy { it.provider }.toSortedMap(compareBy { it.name })
        val orderA = byProvider.keys.flatMap { byProvider.getValue(it) }
        val orderB = byProvider.keys.reversed().flatMap { byProvider.getValue(it) }
        freshLedger()
        val a = replay.importAll(orderA).let { reconcileAll(); snapshot() }
        freshLedger()
        val b = replay.importAll(orderB).let { reconcileAll(); snapshot() }
        println("[S2] 平台顺序：${byProvider.keys} 正序 ↔ 逆序")
        assertSame("平台正序 ↔ 平台逆序", a, b)
    }

    @Test
    fun fiveSeededRandomOrdersMatchTheReferenceLedger() = runBlocking {
        val bills = allBills()
        freshLedger()
        val reference = replay.importAll(bills).let { reconcileAll(); snapshot() }
        val seeds = listOf(20260101L, 20260102L, 20260103L, 20260104L, 20260105L)
        println("[S2] 固定随机种子：$seeds")
        seeds.forEach { seed ->
            freshLedger()
            val shuffled = replay.importAll(bills.shuffled(kotlin.random.Random(seed))).let {
                reconcileAll()
                snapshot()
            }
            assertSame("参考 ↔ 随机(seed=$seed)", reference, shuffled)
        }
    }

    @Test
    fun importingEveryFileThreeTimesKeepsOnePhysicalFact() = runBlocking {
        val bills = allBills()
        replay.importAll(bills)
        reconcileAll()
        val once = snapshot()
        val repeats = mutableListOf<ReplayImportResult>()
        repeat(2) {
            bills.forEach { repeats += replay.import(it) }
            reconcileAll()
        }
        val thrice = snapshot()
        println("[S2] 每份文件再导入 2 次（共 3 次）：${repeats.count { it.committed > 0 }} 次写入 / ${repeats.size} 次尝试")
        repeats.filter { it.committed > 0 }.forEach { println("[S2] 意外写入：${it.reportLine()}") }
        assert(repeats.all { it.ok }) { repeats.first { !it.ok }.reportLine() }
        assert(repeats.all { it.committed == 0 }) {
            "同一批文件重复导入不应写入新事件：${repeats.first { it.committed > 0 }.reportLine()}"
        }
        assertSame("导入 1 次 ↔ 3 次", once, thrice)
    }

    @Test
    fun overlappingExportsInEitherOrderGiveTheSameFacts() = runBlocking {
        val bills = allBills()
        val pairs = listOf(
            "支付宝" to (bills.first { it.key == "ALI-FULL" } to bills.first { it.key.startsWith("ALI-") && it.key.contains("~") }),
            "微信" to (bills.first { it.key == "WX-FULL" } to bills.first { it.key.startsWith("WX-") && it.key.contains("~") }),
        )
        pairs.forEach { (label, pair) ->
            val (full, short) = pair
            freshLedger()
            val shortFirst = replay.importAll(listOf(short, full)).let { reconcileAll(); snapshot() }
            freshLedger()
            val fullFirst = replay.importAll(listOf(full, short)).let { reconcileAll(); snapshot() }
            freshLedger()
            val fullOnly = replay.importAll(listOf(full)).let { reconcileAll(); snapshot() }
            println("[S2] $label 重叠导出：短先=${shortFirst.sourceEventCount} / 长先=${fullFirst.sourceEventCount} / 仅全量=${fullOnly.sourceEventCount}")
            assertSame("$label 短范围先行 ↔ 全量先行", shortFirst, fullFirst)
            assertSame("$label 短范围先行 ↔ 仅全量", shortFirst, fullOnly, allowDocumentDiffs = true)
            assert(shortFirst.sourceEventCount == fullOnly.sourceEventCount) {
                "$label 短范围只应补充全量里没有的行：${shortFirst.sourceEventCount} ↔ ${fullOnly.sourceEventCount}"
            }
        }
    }

    @Test
    fun deletingAndReimportingADocumentKeepsTheLedgerIdentical() = runBlocking {
        val bills = allBills()
        replay.importAll(bills)
        reconcileAll()
        val before = snapshot()
        val target = bills.first { it.key == "WX-FULL" }
        val document = replay.dao.allDocuments().first { it.sha256 == target.sha256 }
        val eventIds = replay.dao.eventsOfDocument(document.documentId).map { it.eventId }
        replay.dao.deleteEventCategoriesByEventIds(eventIds)
        replay.dao.deleteEventTransfersByEventIds(eventIds)
        replay.dao.deleteSplitsByEventIds(eventIds)
        replay.dao.deleteEventLinksByEventIds(eventIds)
        replay.dao.deleteEventValidityByEventIds(eventIds)
        replay.dao.deleteEventsOfDocument(document.documentId)
        replay.dao.deleteRawRecords(document.documentId)
        replay.dao.deleteSourceDocument(document.documentId)
        val result = replay.import(target)
        reconcileAll()
        val after = snapshot()
        println("[S2] 删除后重新导入：${result.reportLine()}")
        assert(result.ok) { result.reportLine() }
        assertSame("重导前 ↔ 重导后", before, after)
    }

    /**
     * S7.1 第 3 条：来源行号是**出处**，不是经济身份。
     *
     * 旧版解析器可能把表头算进行号、新版不算；这里直接把全表行号整体平移并改写解析器版本，
     * 经济事实必须一字不差（事件多重集、金额、关联、决定全部不变）。
     */
    @Test
    fun legacyRowNumbersDoNotChangeEconomicFacts() = runBlocking {
        val bills = allBills()
        replay.importAll(bills)
        reconcileAll()
        val before = snapshot()
        database.openHelper.writableDatabase.execSQL("UPDATE normalized_events SET sourceRowNumber = sourceRowNumber + 1000")
        val after = snapshot()
        println("[S2] 行号整体平移 +1000：${before.sourceEventCount} 条事件")
        assertSame("行号平移前 ↔ 平移后", before, after)
    }
}
