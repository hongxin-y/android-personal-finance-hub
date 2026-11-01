package com.relos.personalfinance

import com.relos.personalfinance.data.ProviderKey
import com.relos.personalfinance.importer.EventIdentity
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * v0.13.21：招行 PDF 丢行的根因回归。
 *
 * 历史缺陷：`CmbCreditCardStatementReader` 把行号计数器声明在**每页循环内部**，
 * 每翻一页就从 1 重新数。招行信用卡对账单里**没有订单号**，身份指纹只剩
 * `sha256 + 行号`，于是第 2 页起的行与第 1 页同号的行撞键；`NormalizedEventEntity`
 * 的 `eventFingerprint` 带唯一索引、写库用 `OnConflictStrategy.IGNORE`，撞键的行
 * 返回 -1 并被静默丢弃 —— 三份真实账单「解析 279 笔、库里只有 153 笔」，界面还
 * 报告「0 条重复」。
 *
 * 这个用例把「行号是唯一区分字段」和「每页重置必然撞键」两个事实钉住，
 * 防止将来任何解析器再按页编号。
 */
class V08CmbRowNumberFingerprintTest {

    @Test
    fun wholeFileNumberingKeepsEveryRowDistinct() {
        val fingerprints = (1..10).map { fingerprint(it) }
        assertEquals("全文件连续编号时每一行必须得到不同指纹", 10, fingerprints.distinct().size)
        assertEquals("R2", fingerprints.first().substringBefore('|'))
    }

    @Test
    fun perPageNumberingCollidesAndWouldSilentlyDropRows() {
        // 复刻旧实现：3 页 × 每页 2 笔，每页都从 1 开始编号。
        val perPageNumbers = (1..3).flatMap { (1..2).toList() }
        val fingerprints = perPageNumbers.map { fingerprint(it) }

        assertTrue(
            "每页从 1 重来会撞键 —— 这正是丢行的机制，解析器不能再这样给行号",
            fingerprints.distinct().size < perPageNumbers.size,
        )
        assertEquals("撞键后只剩 2 个不同指纹，其余会被 IGNORE 掉", 2, fingerprints.distinct().size)
    }

    private fun fingerprint(rowNumber: Int): String = EventIdentity.rawFingerprint(
        provider = ProviderKey.CMB,
        accountId = "account-4995",
        sha256 = "a".repeat(64),
        sourceRowNumber = rowNumber,
    )
}
