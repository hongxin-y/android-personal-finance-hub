package com.relos.personalfinance.offline

import com.relos.personalfinance.data.ProviderKey
import kotlinx.coroutines.runBlocking
import org.junit.Test

/**
 * S1 冒烟：真实账单能被真实解析器读出来，并能生成稳定快照。
 *
 * 这里**不做**金额断言（金额断言属于 S3 黄金用例），只负责证明回放框架真的跑通：
 * 每份文件的解析数、插入数、跳过数、待复核数都能拿到，快照可比较。
 */
class OfflineReplaySmokeTest : OfflineReplayTestCase() {
    @Test
    fun everyRealBillParsesAndImportsThroughProductionPipeline() = runBlocking {
        val bills = allBills()
        val results = replay.importAll(bills)
        val report = replay.importReport()
        println("[S1] 回放输入：${bills.size} 份真实账单\n$report")
        results.forEach { result ->
            assert(result.ok) { "导入失败：${result.reportLine()}" }
            assert(result.parsed > 0) { "解析出 0 条，说明识别失败：${result.reportLine()}" }
        }
        val snapshot = snapshot()

        println("[S1] 快照：${snapshot.sourceEventCount} 事件 / ${snapshot.rawRowCount} 原始行 / " +
            "${snapshot.documentCount} 文档 / 个人支出 ${SnapshotDiff.minorText(snapshot.personalExpenseMinor)}")
        assert(snapshot.sourceEventCount > 0)
        assert(snapshot.documentCount == bills.size) {
            "每份账单必须落一个源文档：${snapshot.documentCount} != ${bills.size}"
        }
        // 同一份文件再导一次：事件、文档、金额都不能变。
        val before = snapshot()
        val again = replay.importAll(bills)
        again.forEach { assert(it.ok) { it.reportLine() } }
        val after = snapshot()
        val diff = before.compareTo(after)
        assert(diff.same) { "重复导入改变了经济事实：\n${diff.report("第一次", "第二次")}" }
    }

    @Test
    fun walletAndBankExportsAreRecognisedPerProvider() {
        val byProvider = allBills().groupBy { it.provider }
        println("[S1] 平台分布：" + byProvider.map { "${it.key.name}=${it.value.size}" })
        assert((byProvider[ProviderKey.ALIPAY]?.size ?: 0) >= 1) { "缺少支付宝账单：$catalog" }
        assert((byProvider[ProviderKey.WECHAT]?.size ?: 0) >= 1) { "缺少微信账单：$catalog" }
        assert((byProvider[ProviderKey.CMB]?.size ?: 0) >= 1) { "缺少招商银行账单：$catalog" }
    }
}
