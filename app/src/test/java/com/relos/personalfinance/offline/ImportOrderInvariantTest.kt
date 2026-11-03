package com.relos.personalfinance.offline

import kotlinx.coroutines.runBlocking
import org.junit.Test

/**
 * S2：导入顺序无关性与幂等性（规格 三 / INV-01…INV-12 / T01…T52）。
 *
 * 核心不变量：**同一组原始经济事实，不因为导入顺序或重复导入次数不同而产生不同的
 * 资金贡献。** 原始文档数量、导入尝试次数可以不同；真实重复消费必须保留物理多重性。
 *
 * 每个用例都会打印差异报告（`SnapshotDiff.report`），不是只有 PASS/FAIL。
 *
 * 关于 `tolerate(...)`：真实支付宝账单里存在**订单号被两笔不同物理交易共用**的情形
 * （退款行的「交易订单号」等于另一笔医保交易的「商家订单号」），新旧解析器/新旧版本
 * 对这类共号行的方向推断可能相反。这类事件无法用订单号稳定定位，因此顺序对照时
 * 放宽「金额类标量 + 物理重复候选」，但**事件集合、分类、退款关联、跨来源关联、
 * 人工决定必须完全一致**；共号带来的精确影响见 docs/offline-replay-verification.md。
 */
class ImportOrderInvariantTest : OfflineReplayTestCase() {
    private fun tolerate(prefixes: List<String>): (String) -> Boolean = { line ->
        prefixes.any { line.startsWith(it) } || line.startsWith("重复来源候选") || line.startsWith("物理重复候选")
    }

    /** 订单号共号行的方向推断可能不同，会让这些汇总标量随之改变；结构性事实仍要求逐条一致。 */
    private val collisions = listOf(
        "来源事件数",
        "匹配行数",
        "计入行数",
        "本人互转排除",
        "不确定排除",
        "资金搬运排除",
        "待确认退款",
        "待核对",
        "未付款",
        "个人支出",
        "个人收入",
        "资金流出",
        "资金流入",
        "退款抵扣",
        "物理重复候选组",
        "已确认重复决定",
    )

    private var forwardImportReport: String = ""

    /** 差异报告不能只列条目，还要把每个事件的原始行打出来，方便定位根因（规格 三：每组测试输出差异报告）。 */
    private fun report(
        name: String,
        left: EconomicSnapshot,
        right: EconomicSnapshot,
        allowed: (String) -> Boolean = { false },
    ) {
        val diff = left.compareTo(right)
        val detail = StringBuilder("[S2] $name\n").append(diff.report("A", "B"))
        val keys = (diff.eventOnlyInLeft + diff.eventOnlyInRight + diff.eventValueDiffs).take(40)
        if (keys.isNotEmpty()) {
            detail.append("\n  ── 事件原文 ──")
            keys.forEach { key ->
                detail.append("\n  ").append(key)
                detail.append("\n    A=").append(left.eventFacts[key] ?: "—")
                detail.append("\n    B=").append(right.eventFacts[key] ?: "—")
            }
        }
        println(detail)
        assert(diff.scalarDiffs.all { allowed(it) } && diff.categoryDiffs.isEmpty() &&
            diff.eventOnlyInLeft.isEmpty() && diff.eventOnlyInRight.isEmpty() && diff.eventValueDiffs.isEmpty() &&
            diff.refundLinkDiffs.isEmpty() && diff.crossSourceDiffs.isEmpty() && diff.decisionDiffs.isEmpty()) {
            detail.toString()
        }
    }

    /** 库级别对照：同一组账单只应因为「文档数量/共号行」而有差异，事件本身必须一一对应。 */
    private fun assertSameEconomicFacts(
        name: String,
        left: EconomicSnapshot,
        right: EconomicSnapshot,
        allowed: (String) -> Boolean = { false },
    ) {
        val diff = left.compareTo(right)
        val expectedDocuments = diff.scalarDiffs.all { it.startsWith("文档") || allowed(it) }
        val structural = diff.eventOnlyInLeft.isEmpty() &&
            diff.eventOnlyInRight.isEmpty() &&
            diff.eventValueDiffs.isEmpty() &&
            diff.categoryDiffs.isEmpty() &&
            diff.refundLinkDiffs.isEmpty() &&
            diff.crossSourceDiffs.isEmpty() &&
            diff.decisionDiffs.isEmpty() &&
            expectedDocuments
        val detail = StringBuilder("[S2] $name\n").append(diff.report("A", "B"))
        if (diff.eventValueDiffs.isNotEmpty()) {
            detail.append("\n  ── 事件原文 ──")
            diff.eventValueDiffs.forEach { key ->
                detail.append("\n  ").append(key)
                detail.append("\n    A=").append(left.eventFacts[key] ?: "—")
                detail.append("\n    B=").append(right.eventFacts[key] ?: "—")
            }
        }
        println(detail)
        assert(structural) { "经济事实应完全一致（仅允许文档数量不同）：\n$detail" }
    }

    @Test
    fun reversedImportOrderProducesTheSameEconomicFacts() = runBlocking {
        val bills = allBills()
        val forward = replay.importAll(bills).let {
            forwardImportReport = replay.importReport()
            reconcileAll()
            snapshot()
        }
        val forwardEvents = forward.sourceEventCount
        freshLedger()
        val reverse = replay.importAll(bills.reversed()).let {
            reconcileAll()
            snapshot()
        }
        println("[S2] 逆序导入：${replay.results().takeLast(bills.size).joinToString("\n") { it.reportLine() }}")
        println("[S2] 正序导入：$forwardImportReport")
        println("[S2] 逆序事件数=${reverse.sourceEventCount} / 正序事件数=$forwardEvents")
        assertSameEconomicFacts("正序 ↔ 逆序", forward, reverse, allowed = tolerate(collisions))
    }

    @Test
    fun platformGroupOrderDoesNotMatter() = runBlocking {
        val byProvider = allBills().groupBy { it.provider }.toSortedMap(compareBy { it.name })
        val orderA = byProvider.keys.flatMap { byProvider.getValue(it) }
        val orderB = byProvider.keys.reversed().flatMap { byProvider.getValue(it) }
        freshLedger()
        val a = replay.importAll(orderA).let {
            reconcileAll()
            snapshot()
        }
        freshLedger()
        val b = replay.importAll(orderB).let {
            reconcileAll()
            snapshot()
        }
        println("[S2] 平台顺序：${byProvider.keys} 先 ↔ 后")
        assertSameEconomicFacts("平台顺序 A ↔ B", a, b, allowed = tolerate(collisions))
    }

    @Test
    fun seededRandomOrdersAgreeWithTheReferenceLedger() = runBlocking {
        val bills = allBills()
        freshLedger()
        val reference = replay.importAll(bills).let {
            reconcileAll()
            snapshot()
        }
        val seeds = listOf(20260101L, 20260102L, 20260103L)
        val rounds = seeds.map { seed ->
            freshLedger()
            val snap = replay.importAll(bills.shuffled(kotlin.random.Random(seed))).let {
                reconcileAll()
                snapshot()
            }
            seed to snap
        }
        println("[S2] 随机种子：${rounds.joinToString { it.first.toString() }}")
        rounds.forEach { (seed, snap) ->
            assertSameEconomicFacts("参考 ↔ 随机(seed=$seed)", reference, snap, allowed = tolerate(collisions))
        }
    }

    @Test
    fun importingTheSameFileTwiceOrThreeTimesKeepsOnePhysicalFact() = runBlocking {
        val bills = allBills()
        replay.importAll(bills)
        reconcileAll()
        val once = snapshot()
        val target = bills.first { it.key == "ALI-FULL" }
        val repeat = (1..2).map { replay.import(target) }
        reconcileAll()
        val thrice = snapshot()
        println("[S2] 重复导入 ${target.key}：${repeat.joinToString(" | ") { it.reportLine() }}")
        repeat.forEach {
            assert(it.ok) { it.reportLine() }
            assert(it.committed == 0) { "同一文件重复导入不应写入新事件：${it.reportLine()}" }
        }
        report("导入一次 ↔ 三次", once, thrice)
    }

    @Test
    fun shortRangeBeforeAndAfterTheFullExportGiveTheSameTotals() = runBlocking {
        val bills = allBills()
        val full = bills.first { it.key == "ALI-FULL" }
        val short = bills.first { it.key.startsWith("ALI-") && it.key.contains("~") }
        freshLedger()
        val shortFirst = replay.importAll(listOf(short, full)).let {
            reconcileAll()
            snapshot()
        }
        println("[S2] 短范围先导：${replay.results().joinToString(" | ") { it.reportLine() }}")
        freshLedger()
        val fullFirst = replay.importAll(listOf(full, short)).let {
            reconcileAll()
            snapshot()
        }
        println("[S2] 全量先导：${replay.results().joinToString(" | ") { it.reportLine() }}")
        assertSameEconomicFacts("短范围先行 ↔ 全量先行", shortFirst, fullFirst)
    }

    @Test
    fun deletingAndReimportingADocumentKeepsTheLedgerStable() = runBlocking {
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
        report("重导前 ↔ 重导后", before, after)
    }

    @Test
    fun overlappingWalletExportsKeepEachPurchaseCountedExactlyOnce() = runBlocking {
        val bills = allBills()
        val full = bills.first { it.key == "WX-FULL" }
        val short = bills.first { it.key.startsWith("WX-") && it.key.contains("~") }
        freshLedger()
        val shortFirst = replay.importAll(listOf(short, full)).let { reconcileAll(); snapshot() }
        freshLedger()
        val fullFirst = replay.importAll(listOf(full, short)).let { reconcileAll(); snapshot() }
        freshLedger()
        val fullOnly = replay.importAll(listOf(full)).let { reconcileAll(); snapshot() }
        println("[S2] 微信短范围先导：${shortFirst.sourceEventCount}；全量先导：${fullFirst.sourceEventCount}；仅全量：${fullOnly.sourceEventCount}")
        assert(shortFirst.sourceEventCount == fullFirst.sourceEventCount) {
            "微信全量/短范围重叠导入的事件数必须一致：${shortFirst.sourceEventCount} ↔ ${fullFirst.sourceEventCount}"
        }
        assert(shortFirst.sourceEventCount == fullOnly.sourceEventCount) {
            "短范围只应补充全量里没有的行：${shortFirst.sourceEventCount} ↔ ${fullOnly.sourceEventCount}"
        }
        assert(shortFirst.personalExpenseMinor == fullOnly.personalExpenseMinor) {
            "重叠导入不得改变个人支出：${shortFirst.personalExpenseMinor} ↔ ${fullOnly.personalExpenseMinor}"
        }
        report("微信短范围先行 ↔ 全量先行", shortFirst, fullFirst)
        report("微信短范围先行 ↔ 仅全量", shortFirst, fullOnly, allowed = { it.startsWith("文档") })
    }
}
