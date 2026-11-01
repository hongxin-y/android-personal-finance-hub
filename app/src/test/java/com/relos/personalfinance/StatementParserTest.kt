package com.relos.personalfinance

import com.relos.personalfinance.data.DataQuality
import com.relos.personalfinance.data.ProviderKey
import com.relos.personalfinance.importer.StatementParseException
import com.relos.personalfinance.importer.StatementParser
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.charset.Charset

/** 全部样本均为虚构数据，不含任何真实账单。 */
class StatementParserTest {
    @Test
    fun fileNameWithoutExtensionIsSniffedInsteadOfBeingRejected() {
        // v0.13.24：某些 provider 不返回 DISPLAY_NAME，文件名会退化成占位名、后缀为空。
        // 以前这会直接报「无法识别文件类型」，用户看到的就是「选了 1 份却 0 份待确认」。
        val csv = """
            交易时间,交易分类,交易对方,金额,收/支,交易状态,交易订单号
            2026-09-01 10:00:00,餐饮,示例商户,12.50,支出,交易成功,S-1
        """.trimIndent()
        val result = StatementParser.parse(ProviderKey.ALIPAY, "（未命名文件）", csv.toByteArray())
        assertEquals(1, result.events.size)
        assertEquals("12.50", result.events.single().amountDecimal)
    }

    @Test
    fun xlsxBytesWithoutExtensionAreSniffedAsXlsx() {
        // XLSX 是 ZIP 容器（PK\x03\x04）。没有后缀时必须认出它，而不是当文本解析。
        val zipHeader = byteArrayOf(0x50, 0x4B, 0x03, 0x04) + ByteArray(64)
        val error = assertThrows(StatementParseException::class.java) {
            StatementParser.parse(ProviderKey.ALIPAY, "export", zipHeader)
        }
        // 认出是 xlsx 后走 XlsxTableReader，坏包报解析错误（而不是「无法识别文件类型」）。
        assertFalse(error.message.orEmpty().contains("无法识别文件类型"))
    }

    @Test
    fun unknownExtensionStillGetsAClearRejection() {
        val error = assertThrows(StatementParseException::class.java) {
            StatementParser.parse(ProviderKey.ALIPAY, "bill.png", byteArrayOf(1, 2, 3, 4, 5, 6, 7, 8))
        }
        assertTrue(error.message.orEmpty().contains("无法识别文件类型"))
    }

    @Test
    fun alipayHeaderAfterPreambleAndDuplicateIdsAreParsed() {
        val csv = """
            支付宝账单说明
            交易时间,交易分类,交易对方,金额,收/支,交易状态,交易订单号
            2026-10-01 10:00:00,餐饮,示例商户,12.50,支出,交易成功,order-1
            2026-10-01 10:00:00,餐饮,示例商户,12.50,支出,交易成功,order-1
        """.trimIndent().toByteArray()

        val result = StatementParser.parse(ProviderKey.ALIPAY, "alipay.csv", csv)

        assertEquals(1, result.events.size)
        assertEquals("12.50", result.events.single().amountDecimal)
        assertEquals("OUT", result.events.single().direction)
        assertEquals(1, result.headerRowIndex)
        assertEquals("CSV(逗号)", result.delimiterLabel)
    }

    @Test
    fun alipayClosedCtripOrderAndItsRefundAreParsedAsTwoVisibleRows() {
        // 真实导出（支付宝交易明细 20260101-20261028）第 2104 / 1960 行。
        // 原单：2026-01-07 支出 996.00 状态「交易关闭」；退款：2026-01-21 不计收支 996.00 状态「退款成功」。
        // 两行共享同一商户订单号 20260107ALPP000634511603，退款订单号是「原单号_携程流水号」。
        val csv = """
            支付宝交易明细
            ----------------------
            交易时间,交易分类,交易对方,对方账号,商品说明,收/支,金额,收/付款方式,交易状态,交易订单号,商户订单号,备注,
            2026-01-21 17:54:27,退款,上海携程国际旅行社有限公司,xcg***@trip.com,退款-沙特阿拉伯过境签证,不计收支,996.00,招商银行信用卡(4995),退款成功,2026010722001414281415680028_20260121ALRP001847461805,20260107ALPP000634511603,,
            2026-01-07 23:16:20,酒店旅游,上海携程国际旅行社有限公司,xcg***@trip.com,沙特阿拉伯过境签证,支出,996.00,招商银行信用卡(4995),交易关闭,2026010722001414281415680028,20260107ALPP000634511603,,
        """.trimIndent().toByteArray()

        val result = StatementParser.parse(ProviderKey.ALIPAY, "alipay.csv", csv)

        assertEquals(2, result.events.size)
        val ref = result.events.first { it.nativeId.orEmpty().contains("ALRP") }
        val pay = result.events.first { !it.nativeId.orEmpty().contains("ALRP") }
        // 退款行：方向必须推成 IN，否则它会在「收入/支出」维度上看不见。
        assertEquals("IN", ref.direction)
        assertEquals("REFUND", ref.eventType)
        assertEquals("996.00", ref.amountDecimal)
        // 原单：支出 + 交易关闭。
        assertEquals("OUT", pay.direction)
        assertEquals("交易关闭", pay.status)
        // 原单被状态关闭不该被降级为待复核（否则会从正常列表里消失）。
        assertEquals(DataQuality.AUTHORITATIVE_UNRECONCILED, pay.quality)
        assertEquals(DataQuality.AUTHORITATIVE_UNRECONCILED, ref.quality)
    }

    @Test
    fun alipayZeroAmountRowIsKeptInsteadOfBeingDropped() {
        // 真实账单里 0.00 行（0 元退款、0 元下单）一共 136 行，曾被当成「金额列不存在」
        // 整条丢弃，导致 2122 行的账单只入库 1986 行。
        val csv = """
            支付宝交易明细
            ----------------------
            交易时间,交易分类,交易对方,对方账号,商品说明,收/支,金额,收/付款方式,交易状态,交易订单号,商家订单号,备注,
            2026-03-09 18:28:59,tb**7,演示商户（虚构）,abc***@demo.com,演示商品,支出,0.00,余额,交易关闭,2026030922001,20260309DEMO,,
        """.trimIndent().toByteArray()

        val result = StatementParser.parse(ProviderKey.ALIPAY, "alipay.csv", csv)

        assertEquals(1, result.events.size)
        assertEquals("0.00", result.events.single().amountDecimal)
        assertEquals("交易关闭", result.events.single().status)
    }

    @Test
    fun cmbUsesDebitCreditAndKeepsDifferentRows() {
        val csv = """
            交易日期,摘要,交易对方,借方金额,贷方金额,流水号
            2026-10-02,消费,示例商户,100.00,,cmb-1
            2026-10-02,转入,示例个人,,100.00,cmb-2
        """.trimIndent().toByteArray()

        val result = StatementParser.parse(ProviderKey.CMB, "cmb.csv", csv)

        assertEquals(2, result.events.size)
        assertEquals(setOf("OUT", "IN"), result.events.map { it.direction }.toSet())
        assertTrue(result.warnings.isEmpty())
    }

    @Test
    fun cmbZeroValueDebitColumnDoesNotFlipDirection() {
        // 真实导出里「没有发生额」的那一列经常是 0.00 而不是空串。
        val csv = """
            交易日期,摘要,交易对方,借方金额,贷方金额,流水号
            2026-10-02,工资,示例公司,0.00,5000.00,cmb-3
            2026-10-03,消费,示例商户,88.80,0.00,cmb-4
        """.trimIndent().toByteArray()

        val result = StatementParser.parse(ProviderKey.CMB, "cmb.csv", csv)

        assertEquals(2, result.events.size)
        val salary = result.events.first { it.nativeId == "cmb-3" }
        val spend = result.events.first { it.nativeId == "cmb-4" }
        assertEquals("IN", salary.direction)
        assertEquals("5000.00", salary.amountDecimal)
        assertEquals("OUT", spend.direction)
        assertEquals("88.80", spend.amountDecimal)
    }

    @Test
    fun rowsWithoutNativeIdAreNotCollapsedByAmountAndTime() {
        // 两笔金额/时间相同但商户不同的真实消费，且没有订单号：必须都保留。
        val csv = (
            "交易日期,摘要,交易对方,借方金额,贷方金额,流水号\n" +
                "2026-10-02,消费,示例咖啡,12.50,,\n" +
                "2026-10-02,消费,示例面包,12.50,,\n"
            ).toByteArray()

        val result = StatementParser.parse(ProviderKey.CMB, "cmb.csv", csv)

        assertEquals(2, result.events.size)
        assertNull(result.events[0].nativeId)
        assertEquals(listOf(2, 3), result.events.map { it.sourceRowNumber })
        assertTrue(result.warnings.none { it.contains("文件内重复") })
    }

    @Test
    fun tsvUsesOnlyTabAsDelimiter() {
        val tsv = buildString {
            appendLine("交易时间\t交易分类\t交易对方\t金额\t收/支\t交易状态\t交易订单号")
            appendLine("2026-10-01 10:00:00\t餐饮\t示例商户, 分店\t12.50\t支出\t交易成功\torder-9")
        }.toByteArray()

        val result = StatementParser.parse(ProviderKey.ALIPAY, "alipay.tsv", tsv)

        assertEquals("TSV(制表符)", result.delimiterLabel)
        assertEquals(1, result.events.size)
        assertEquals("12.50", result.events.single().amountDecimal)
        assertEquals("order-9", result.events.single().nativeId)
    }

    @Test
    fun csvWithTrailingTabsKeepsColumnAlignment() {
        // 支付宝 CSV 常见「每个字段尾部带制表符」的写法，不能因此改成按制表符切列。
        val csv = buildString {
            appendLine("交易时间\t,交易分类\t,交易对方\t,金额\t,收/支\t,交易状态\t,交易订单号\t")
            appendLine("2026-10-01 10:00:00\t,餐饮\t,示例商户\t,12.50\t,支出\t,交易成功\t,order-7\t")
        }.toByteArray()

        val result = StatementParser.parse(ProviderKey.ALIPAY, "alipay.csv", csv)

        assertEquals("CSV(逗号)", result.delimiterLabel)
        assertEquals(1, result.events.size)
        assertEquals("12.50", result.events.single().amountDecimal)
        assertEquals("OUT", result.events.single().direction)
        assertEquals("order-7", result.events.single().nativeId)
    }

    @Test
    fun quotedFieldsWithCommasAndEscapedQuotesAreParsed() {
        val csv = buildString {
            appendLine("交易时间,交易分类,交易对方,金额,收/支,交易状态,交易订单号,商品说明")
            appendLine("2026-10-01 10:00:00,餐饮,\"示例商户, 分店\",\"1,234.56\",支出,交易成功,order-3,\"备注\"\"引号\"\"\"")
        }.toByteArray()

        val result = StatementParser.parse(ProviderKey.ALIPAY, "alipay.csv", csv)

        assertEquals(1, result.events.size)
        assertEquals("1234.56", result.events.single().amountDecimal)
        assertEquals("示例商户, 分店", result.events.single().rawRow.split("\t")[2])
    }

    @Test
    fun gb18030EncodedFileIsDetected() {
        val text = buildString {
            appendLine("交易时间,交易分类,交易对方,金额,收/支,交易状态,交易订单号")
            appendLine("2026-10-01 10:00:00,餐饮,示例商户,12.50,支出,交易成功,order-gbk")
        }
        val bytes = text.toByteArray(Charset.forName("GB18030"))

        val result = StatementParser.parse(ProviderKey.ALIPAY, "alipay.csv", bytes)

        assertEquals("GB18030", result.detectedEncoding)
        assertEquals(1, result.events.size)
        assertEquals("order-gbk", result.events.single().nativeId)
    }

    @Test
    fun pdfIsNotRejectedJustBecauseTheProviderDropdownSaysAlipay() {
        // v0.13.26：批量导入里平台是整批共用的，默认值又是「支付宝」。
        // 以前 `if (provider != CMB) throw` 会把整批招行信用卡账单判成「不支持 PDF」。
        // 版式由文件内容决定：这里仍应进入 PDF 解析路径，而不是报「其他平台 PDF 暂不支持」。
        val error = assertThrows(StatementParseException::class.java) {
            StatementParser.parse(ProviderKey.ALIPAY, "2026年01月信用卡账单.pdf", "%PDF-1.4".toByteArray())
        }
        val message = error.message.orEmpty()
        assertTrue("应提示文件已保存：$message", message.contains("已保存"))
        assertFalse("不该再报平台不支持：$message", message.contains("其他平台 PDF 暂不支持"))
    }

    @Test
    fun pdfZipAndUnknownExtensionsAreRejectedClearly() {
        val pdfError = assertThrows(StatementParseException::class.java) {
            StatementParser.parse(ProviderKey.CMB, "cmb-2026-10.pdf", "%PDF-1.4".toByteArray())
        }
        assertTrue(pdfError.message.orEmpty().contains("已保存"))

        val zipError = assertThrows(StatementParseException::class.java) {
            StatementParser.parse(ProviderKey.ALIPAY, "alipay.zip", byteArrayOf(0x50, 0x4b))
        }
        assertTrue(zipError.message.orEmpty().contains("ZIP"))

        val unknownError = assertThrows(StatementParseException::class.java) {
            StatementParser.parse(ProviderKey.ALIPAY, "statement.bin", "交易时间,金额".toByteArray())
        }
        assertTrue(unknownError.message.orEmpty().contains("无法识别文件类型"))
    }

    @Test
    fun missingHeaderFailsInsteadOfInventingEvents() {
        val bytes = "交易时间,交易分类,交易对方\n2026-10-01,餐饮,示例商户".toByteArray()

        val error = assertThrows(StatementParseException::class.java) {
            StatementParser.parse(ProviderKey.ALIPAY, "alipay.csv", bytes)
        }
        assertTrue(error.message.orEmpty().contains("表头"))
    }

    @Test
    fun xlsxUsesFirstWorksheetDeclaredInWorkbook() {
        val sharedStrings = listOf("交易日期", "摘要", "交易对方", "借方金额", "消费", "示例商户")
        val firstSheet = worksheet(
            """<row r="1"><c r="A1" t="s"><v>0</v></c><c r="B1" t="s"><v>1</v></c><c r="C1" t="s"><v>2</v></c><c r="D1" t="s"><v>3</v></c></row>""",
            """<row r="2"><c r="A2"><v>45292</v></c><c r="B2" t="s"><v>4</v></c><c r="C2" t="s"><v>5</v></c><c r="D2"><v>100</v></c></row>""",
        )
        val decoySheet = worksheet(
            """<row r="1"><c r="A1" t="inlineStr"><is><t>错误的工作表</t></is></c></row>""",
        )
        val xlsx = zipOf(
            "xl/workbook.xml" to """<?xml version="1.0"?><workbook xmlns:r="http://schemas.openxmlformats.org/officeDocument/2006/relationships"><sheets><sheet name="明细" sheetId="1" r:id="rId1"/></sheets></workbook>""",
            "xl/_rels/workbook.xml.rels" to """<?xml version="1.0"?><Relationships><Relationship Id="rId1" Type="worksheet" Target="worksheets/data.xml"/></Relationships>""",
            "xl/sharedStrings.xml" to sharedStringsXml(sharedStrings),
            "xl/worksheets/data.xml" to firstSheet,
            "xl/worksheets/sheet1.xml" to decoySheet,
        )

        val result = StatementParser.parse(ProviderKey.CMB, "cmb.xlsx", xlsx)

        assertEquals("XLSX", result.detectedEncoding)
        assertEquals("XLSX(第一个工作表)", result.delimiterLabel)
        assertEquals(1, result.events.size)
        val event = result.events.single()
        assertEquals("2024-01-01", event.occurredAtText)
        assertEquals("100.00", event.amountDecimal)
        assertEquals("OUT", event.direction)
    }

    @Test
    fun xlsxFallsBackToSheet1WhenWorkbookIsMissing() {
        val xlsx = zipOf(
            "xl/worksheets/sheet1.xml" to worksheet(
                """<row r="1"><c r="A1" t="inlineStr"><is><t>交易日期</t></is></c><c r="B1" t="inlineStr"><is><t>摘要</t></is></c><c r="C1" t="inlineStr"><is><t>贷方金额</t></is></c></row>""",
                """<row r="2"><c r="A2" t="inlineStr"><is><t>2026-10-05</t></is></c><c r="B2" t="inlineStr"><is><t>转入</t></is></c><c r="C2"><v>88.5</v></c></row>""",
            ),
        )

        val result = StatementParser.parse(ProviderKey.CMB, "cmb.xlsx", xlsx)

        assertEquals(1, result.events.size)
        assertEquals("IN", result.events.single().direction)
        assertEquals("88.50", result.events.single().amountDecimal)
        assertEquals("2026-10-05", result.events.single().occurredAtText)
    }

    @Test
    fun xlsxWithoutAnyWorksheetFails() {
        val xlsx = zipOf("xl/sharedStrings.xml" to sharedStringsXml(listOf("交易日期")))

        val error = assertThrows(StatementParseException::class.java) {
            StatementParser.parse(ProviderKey.CMB, "cmb.xlsx", xlsx)
        }
        assertNotNull(error.message)
        assertTrue(error.message.orEmpty().contains("第一个工作表"))
    }

    // ---------------------------------------------------------- v0.2 新增用例

    @Test
    fun quotedMultilineRecordKeepsStableRowNumbers() {
        // 引号内的换行属于同一条记录：后续行号必须按物理行累加，不能错位。
        val csv = "交易时间,交易分类,交易对方,金额,收/支,交易状态,交易订单号,商品说明\r\n" +
            "2026-10-01 10:00:00,餐饮,\"示例商户\r\n第二行备注\",12.50,支出,交易成功,order-ml,\"备注\"\"引号\"\"\"\r\n" +
            "2026-10-02 11:00:00,餐饮,示例商户二,20.00,支出,交易成功,order-after,\r\n"

        val result = StatementParser.parse(ProviderKey.ALIPAY, "alipay.csv", csv.toByteArray())

        assertEquals(2, result.events.size)
        assertEquals(listOf(2, 4), result.events.map { it.sourceRowNumber })
        assertEquals("order-ml", result.events[0].nativeId)
        assertEquals("order-after", result.events[1].nativeId)
        assertEquals("示例商户\r\n第二行备注".replace("\r\n", "\n"), result.events[0].rawRow.split("\t")[2])
    }

    @Test
    fun unterminatedQuoteFailsInsteadOfSwallowingRows() {
        val csv = "交易时间,交易分类,交易对方,金额,收/支,交易状态,交易订单号\n" +
            "2026-10-01 10:00:00,餐饮,\"示例商户,12.50,支出,交易成功,order-1\n" +
            "2026-10-02 11:00:00,餐饮,示例商户二,20.00,支出,交易成功,order-2\n"

        val error = assertThrows(StatementParseException::class.java) {
            StatementParser.parse(ProviderKey.ALIPAY, "alipay.csv", csv.toByteArray())
        }
        assertTrue(error.message.orEmpty().contains("未闭合的引号"))
    }

    @Test
    fun malformedAmountDoesNotProduceAnEvent() {
        val csv = "交易时间,交易分类,交易对方,金额,收/支,交易状态,交易订单号\n" +
            "2026-10-01 10:00:00,餐饮,示例商户,约12元,支出,交易成功,order-a\n" +
            "2026-10-02 10:00:00,餐饮,示例商户,12.5.6,支出,交易成功,order-b\n" +
            "2026-10-03 10:00:00,餐饮,示例商户,¥18.80元,支出,交易成功,order-c\n"

        val result = StatementParser.parse(ProviderKey.ALIPAY, "alipay.csv", csv.toByteArray())

        assertEquals(1, result.events.size)
        assertEquals("order-c", result.events.single().nativeId)
        assertEquals("18.80", result.events.single().amountDecimal)
        assertEquals(2, result.invalidRowCount)
        // 无效行也必须保留为原始行，便于追溯。
        assertEquals(2, result.rawRows.count { it.status.name == "INVALID" })
    }

    @Test
    fun sharedOrderIdKeepsRefundAndStatusVariantsAsSeparateCandidates() {
        val csv = "交易时间,交易分类,交易对方,金额,收/支,交易状态,交易订单号\n" +
            "2026-10-01 10:00:00,购物,示例商户,299.00,支出,交易成功,order-r\n" +
            "2026-10-01 10:00:00,购物,示例商户,299.00,支出,退款成功,order-r\n" +
            "2026-10-02 10:00:00,购物,示例商户,99.00,支出,交易关闭,order-r\n"

        val result = StatementParser.parse(ProviderKey.ALIPAY, "alipay.csv", csv.toByteArray())

        assertEquals(3, result.events.size)
        assertEquals(setOf("交易成功", "退款成功", "交易关闭"), result.events.map { it.status }.toSet())
        assertEquals("REFUND", result.events.first { it.status == "退款成功" }.eventType)
        assertTrue(result.warnings.any { it.contains("订单号相同但金额/状态/时间不同") })
        assertTrue(result.warnings.any { it.contains("交易关闭") })
    }

    @Test
    fun footerRowsAreNotTreatedAsTransactions() {
        val csv = "交易时间,交易分类,交易对方,金额,收/支,交易状态,交易订单号\n" +
            "2026-10-01 10:00:00,餐饮,示例商户,12.50,支出,交易成功,order-1\n" +
            "------------------------示例页脚------------------------\n" +
            "本账单仅供参考，共 1 笔\n"

        val result = StatementParser.parse(ProviderKey.ALIPAY, "alipay.csv", csv.toByteArray())

        assertEquals(1, result.events.size)
        assertEquals(2, result.footerRowCount)
        assertEquals(0, result.invalidRowCount)
        assertTrue(result.warnings.any { it.contains("页脚/说明行") })
    }

    @Test
    fun invalidCalendarDateIsKeptButFlaggedForReview() {
        // 2026-02-31 不是真实日期：保留原文，但必须降级为待复核。
        val csv = "交易日期,摘要,交易对方,借方金额,贷方金额,流水号\n" +
            "2026-02-31,消费,示例商户,10.00,,cmb-bad-date\n"

        val result = StatementParser.parse(ProviderKey.CMB, "cmb.csv", csv.toByteArray())

        assertEquals(1, result.events.size)
        assertEquals("2026-02-31", result.events.single().occurredAtText)
        assertEquals(DataQuality.NEEDS_REVIEW, result.events.single().quality)
        assertTrue(result.warnings.any { it.contains("日期") && it.contains("待复核") })
    }

    @Test
    fun unknownDirectionIsFlaggedForReview() {
        val csv = "交易日期,摘要,交易对方,金额,流水号\n" +
            "2026-10-02,消费,示例商户,10.00,cmb-nodir\n"

        val result = StatementParser.parse(ProviderKey.CMB, "cmb.csv", csv.toByteArray())

        assertEquals(1, result.events.size)
        assertEquals("UNKNOWN", result.events.single().direction)
        assertEquals(DataQuality.NEEDS_REVIEW, result.events.single().quality)
        assertTrue(result.warnings.any { it.contains("无法判断收支方向") })
    }

    @Test
    fun alipayNoIncomeExpenseRowsUseExplicitSemanticDirection() {
        val csv = "交易时间,交易分类,交易对方,商品说明,金额,收/支,交易状态,交易订单号,收付款方式\n" +
            "2026-10-01 10:00:00,退款,示例商户,退款-订单A,20.00,不计收支,退款成功,refund-a,余额宝\n" +
            "2026-10-02 10:00:00,投资理财,蚂蚁财富-蚂蚁基金,蚂蚁财富-基金A-买入,100.00,不计收支,交易成功,fund-buy,余额宝\n" +
            "2026-10-03 10:00:00,投资理财,蚂蚁财富-蚂蚁基金,蚂蚁财富-基金A-卖出至余额宝,80.00,不计收支,交易成功,fund-sell,余额宝\n" +
            "2026-10-04 10:00:00,信用借还,花呗,花呗自动还款-2026年10月账单,50.00,不计收支,还款成功,huabei,余额宝\n" +
            "2026-10-05 10:00:00,生活服务,已关闭商户,无效订单,15.00,不计收支,交易关闭,closed-a,\n"

        val result = StatementParser.parse(ProviderKey.ALIPAY, "alipay.csv", csv.toByteArray())

        assertEquals(listOf("IN", "OUT", "IN", "UNKNOWN", "UNKNOWN"), result.events.map { it.direction })
        // v0.13.20：还款方向只对**美团**由解析器推成支出 —— 美团的消费明细不在支付宝
        // 账单里，还款是那笔消费唯一能出现的位置。花呗/征信类还款仍交给可配置规则
        // （默认 → 本人转账），因此「花呗还款」这一行方向未知、进待复核；
        // 「交易关闭」那行是终止型未完成状态，不算待复核。
        assertEquals(
            listOf(
                DataQuality.AUTHORITATIVE_UNRECONCILED,
                DataQuality.AUTHORITATIVE_UNRECONCILED,
                DataQuality.AUTHORITATIVE_UNRECONCILED,
                DataQuality.NEEDS_REVIEW,
                DataQuality.AUTHORITATIVE_UNRECONCILED,
            ),
            result.events.map { it.quality },
        )
        assertTrue(StatementParser.isRepaymentWording("花呗自动还款-2026年10月账单"))
        assertFalse(StatementParser.isRepaymentWording("退款-订单A"))
        assertTrue(StatementParser.isMeituanRepayment("美团订单-【美团月付】主动还款2026年5月账单"))
        assertFalse(StatementParser.isMeituanRepayment("花呗自动还款-2026年10月账单"))
    }

    @Test
    fun meituanMonthlyRepaymentRowBecomesAnExpense() {
        // 真实行：`不计收支` + `交易关闭`。不推成支出的话，这笔 2596.52 在账本里
        // 既不是收支、又会被「无效交易」清掉，等于凭空消失。
        val csv = "交易时间,交易分类,交易对方,对方账号,商品说明,收/支,金额,收/付款方式,交易状态,交易订单号,商家订单号,备注\n" +
            "2026-05-01 13:10:32,信用借还,美团金融,meituan***@meituan.com," +
            "美团订单-【美团月付】主动还款2026年5月账单,不计收支,2596.52," +
            "招商银行信用卡(4995),交易关闭,2026050123001414281412066349,,\n"

        val result = StatementParser.parse(ProviderKey.ALIPAY, "alipay-meituan.csv", csv.toByteArray())

        val row = result.events.single()
        assertEquals("OUT", row.direction)
        assertEquals("2596.52", row.amountDecimal)
    }

    @Test
    fun foreignAndUnknownCurrencyAreNotForcedToCny() {
        val csv = "交易日期,摘要,交易对方,借方金额,贷方金额,币种,流水号\n" +
            "2026-10-02,消费,示例商户,20.00,,美元,cmb-usd\n" +
            "2026-10-03,消费,示例商户,30.00,,人民币,cmb-cny\n" +
            "2026-10-04,消费,示例商户,40.00,,外星币,cmb-alien\n"

        val result = StatementParser.parse(ProviderKey.CMB, "cmb.csv", csv.toByteArray())

        assertEquals(3, result.events.size)
        val usd = result.events.first { it.nativeId == "cmb-usd" }
        val cny = result.events.first { it.nativeId == "cmb-cny" }
        val alien = result.events.first { it.nativeId == "cmb-alien" }
        assertEquals("USD", usd.currency)
        assertEquals("CNY", cny.currency)
        assertEquals("外星币", alien.currency)
        assertEquals(DataQuality.NEEDS_REVIEW, alien.quality)
        assertTrue(result.warnings.any { it.contains("无法识别") })
    }

    @Test
    fun placeholderOrderIdsAreTreatedAsMissing() {
        val csv = "交易日期,摘要,交易对方,借方金额,贷方金额,流水号\n" +
            "2026-10-02,消费,示例商户,10.00,,-,cmb-placeholder\n" +
            "2026-10-02,消费,示例商户,10.00,,--,cmb-placeholder2\n"

        val result = StatementParser.parse(ProviderKey.CMB, "cmb.csv", csv.toByteArray())

        assertEquals(2, result.events.size)
        assertNull(result.events[0].nativeId)
        assertNull(result.events[1].nativeId)
        assertTrue(result.warnings.count { it.contains("占位符") } == 2)
    }

    @Test
    fun malformedDebitColumnDoesNotBecomeZero() {
        // 借方列非空但金额畸形时，不能当成 0 与贷方相减算出「有效」净额。
        val csv = "交易日期,摘要,交易对方,借方金额,贷方金额,流水号\n" +
            "2026-10-02,消费,示例商户,约一百,,cmb-bad\n" +
            "2026-10-03,消费,示例商户,10.00,,cmb-good\n"

        val result = StatementParser.parse(ProviderKey.CMB, "cmb.csv", csv.toByteArray())

        assertEquals(1, result.events.size)
        assertEquals("cmb-good", result.events.single().nativeId)
        assertEquals(1, result.invalidRowCount)
    }

    @Test
    fun oversizedFileIsRejectedWithExplicitError() {
        val oversized = ByteArray((StatementParser.MAX_FILE_BYTES + 1).toInt()) { 'a'.code.toByte() }

        val error = assertThrows(StatementParseException::class.java) {
            StatementParser.parse(ProviderKey.ALIPAY, "alipay.csv", oversized)
        }
        assertTrue(error.message.orEmpty().contains("导入上限"))
    }

    @Test
    fun xlsxSparseRowsKeepExcelRowNumbersAndRejectHugeColumns() {
        val xlsx = zipOf(
            "xl/worksheets/sheet1.xml" to worksheet(
                """<row r="1"><c r="A1" t="inlineStr"><is><t>交易日期</t></is></c><c r="B1" t="inlineStr"><is><t>摘要</t></is></c><c r="C1" t="inlineStr"><is><t>借方金额</t></is></c></row>""",
                """<row r="7"><c r="A7" t="inlineStr"><is><t>2026-10-05</t></is></c><c r="B7" t="inlineStr"><is><t>消费</t></is></c><c r="C7"><v>66.6</v></c></row>""",
            ),
        )

        val result = StatementParser.parse(ProviderKey.CMB, "cmb.xlsx", xlsx)

        assertEquals(1, result.events.size)
        assertEquals(7, result.events.single().sourceRowNumber)
        assertEquals(7, result.rawRows.single().rowIndex)

        val tooWide = zipOf(
            "xl/worksheets/sheet1.xml" to worksheet(
                """<row r="1"><c r="IZ1"><v>1</v></c></row>""",
            ),
        )
        val columnError = assertThrows(StatementParseException::class.java) {
            StatementParser.parse(ProviderKey.CMB, "cmb.xlsx", tooWide)
        }
        assertTrue(columnError.message.orEmpty().contains("列数"))
    }

    private fun worksheet(vararg rows: String): String =
        """<?xml version="1.0"?><worksheet><sheetData>${rows.joinToString("")}</sheetData></worksheet>"""

    private fun sharedStringsXml(values: List<String>): String =
        """<?xml version="1.0"?><sst count="${values.size}">""" +
            values.joinToString("") { "<si><t>$it</t></si>" } +
            "</sst>"

    private fun zipOf(vararg entries: Pair<String, String>): ByteArray {
        val buffer = java.io.ByteArrayOutputStream()
        java.util.zip.ZipOutputStream(buffer).use { zip ->
            entries.forEach { (name, content) ->
                zip.putNextEntry(java.util.zip.ZipEntry(name))
                zip.write(content.toByteArray())
                zip.closeEntry()
            }
        }
        return buffer.toByteArray()
    }
}
