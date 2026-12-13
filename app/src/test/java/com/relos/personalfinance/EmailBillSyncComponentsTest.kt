package com.relos.personalfinance

import com.relos.personalfinance.data.ProviderKey
import com.relos.personalfinance.data.RawRowStatus
import com.relos.personalfinance.importer.CmbEmailHtmlReader
import com.relos.personalfinance.importer.StatementParser
import com.relos.personalfinance.importer.ZipExtractResult
import com.relos.personalfinance.importer.ZipStatementExtractor
import com.relos.personalfinance.sync.EmailMailClient
import com.relos.personalfinance.sync.EmailMimeDecoder
import net.lingala.zip4j.ZipFile
import net.lingala.zip4j.model.ZipParameters
import net.lingala.zip4j.model.enums.EncryptionMethod
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.charset.Charset
import java.util.Base64
import java.util.Properties
import javax.activation.DataHandler
import javax.mail.Message
import javax.mail.Session
import javax.mail.internet.InternetAddress
import javax.mail.internet.MimeBodyPart
import javax.mail.internet.MimeMessage
import javax.mail.internet.MimeMultipart
import javax.mail.util.ByteArrayDataSource

class EmailBillSyncComponentsTest {

    @Test
    fun mimeDecoderDecodesFoldedGb18030QuotedPrintableFilename() {
        val target = "支付宝交易明细(20260101-20260331).zip"
        val gbBytes = target.toByteArray(Charset.forName("GB18030"))
        val half = gbBytes.size / 2
        val part1 = toQEncoded(gbBytes.copyOfRange(0, half))
        val part2 = toQEncoded(gbBytes.copyOfRange(half, gbBytes.size))
        val raw = "=?GB18030?Q?$part1?=\r\n =?GB18030?Q?$part2?="

        assertEquals(target, EmailMimeDecoder.decodeFileNameValue(raw))
    }

    @Test
    fun mimeDecoderDecodesFoldedUtf8Base64WithSplitMultiByteChar() {
        val target = "招商银行交易流水(申请时间2026年01月15日10时20分30秒).zip"
        val utf8Bytes = target.toByteArray(Charsets.UTF_8)
        // 故意在一个 3 字节中文字符中间切分，验证跨块拼接后再按 UTF-8 解码不会乱码。
        val splitAt = 16
        val b1 = Base64.getEncoder().encodeToString(utf8Bytes.copyOfRange(0, splitAt))
        val b2 = Base64.getEncoder().encodeToString(utf8Bytes.copyOfRange(splitAt, utf8Bytes.size))
        val raw = "=?utf-8?B?$b1?=\r\n =?utf-8?B?$b2?="

        assertEquals(target, EmailMimeDecoder.decodeFileNameValue(raw))
    }

    @Test
    fun mimeDecoderDecodesRfc2231Filename() {
        val raw = "utf-8''%E6%94%AF%E4%BB%98%E5%AE%9D%E8%B4%A6%E5%8D%95.zip"
        assertEquals("支付宝账单.zip", EmailMimeDecoder.decodeFileNameValue(raw))
    }

    @Test
    fun searchSinceDateKeepsOverlapWindowAndFirstSyncLookback() {
        val now = 1_760_000_000_000L
        val first = EmailMailClient.computeSearchSinceDate(null, now)
        assertEquals(now - EmailMailClient.FIRST_SYNC_LOOKBACK_MS, first.time)

        val incremental = EmailMailClient.computeSearchSinceDate(now, now)
        assertEquals(now - EmailMailClient.SYNC_OVERLAP_MS, incremental.time)
    }

    @Test
    fun zipExtractorHandlesUnencryptedAndZipCryptoAndAes() {
        val csv = """
            支付宝交易记录明细查询
            交易时间,交易分类,交易对方,对方账号,商品说明,收/支,金额,收/付款方式,交易状态,交易订单号,商家订单号,备注
            2026-01-10 12:30:00,餐饮美食,示例面馆,/,牛肉面,支出,28.50,余额宝,交易成功,SYN202601100001,M001,
        """.trimIndent().toByteArray(Charset.forName("GB18030"))

        val plainZip = createZipBytes("支付宝交易明细(20260101-20260131).csv", csv, password = null)
        val plainOut = ZipStatementExtractor.extract("plain.zip", plainZip, password = null)
        assertTrue(plainOut is ZipExtractResult.Extracted)
        val plainEntries = (plainOut as ZipExtractResult.Extracted).entries
        assertEquals(1, plainEntries.size)
        val parsed = StatementParser.parse(ProviderKey.ALIPAY, plainEntries[0].fileName!!, plainEntries[0].bytes)
        assertEquals(1, parsed.events.size)
        assertEquals("28.50", parsed.events[0].amountDecimal)

        val zipCryptoBytes = createZipBytes(
            "支付宝交易明细(20260101-20260131).csv",
            csv,
            password = "654321",
            method = EncryptionMethod.ZIP_STANDARD,
        )
        assertTrue(ZipStatementExtractor.extract("enc.zip", zipCryptoBytes, null) is ZipExtractResult.PasswordRequired)
        assertTrue(ZipStatementExtractor.extract("enc.zip", zipCryptoBytes, "000000") is ZipExtractResult.WrongPassword)
        val unlocked = ZipStatementExtractor.extract("enc.zip", zipCryptoBytes, "654321")
        assertTrue(unlocked is ZipExtractResult.Extracted)
        val unlockedParsed = StatementParser.parse(
            ProviderKey.ALIPAY,
            (unlocked as ZipExtractResult.Extracted).entries[0].fileName!!,
            unlocked.entries[0].bytes,
        )
        assertEquals("28.50", unlockedParsed.events[0].amountDecimal)

        val aesBytes = createZipBytes(
            "支付宝交易明细(20260101-20260131).csv",
            csv,
            password = "987654",
            method = EncryptionMethod.AES,
        )
        assertTrue(ZipStatementExtractor.extract("aes.zip", aesBytes, "111111") is ZipExtractResult.WrongPassword)
        assertTrue(ZipStatementExtractor.extract("aes.zip", aesBytes, "987654") is ZipExtractResult.Extracted)
    }

    @Test
    fun cmbMonthlyHtmlParsesSectionsYearRolloverAndZeroFee() {
        val html = """
            <html><head><meta charset="utf-8"></head><body>
            <div id="fixBand75"><span>尊敬的测试用户，以下是您的个人消费卡账户 1月账单</span></div>
            <div id="fixBand38"><span id="statementCycle">2025/12/24-2026/01/23</span></div>
            <div id="fixBand14"><span>还款</span></div>
            <div id="fixBand15">
              <td>1226</td><td>预约还款</td><td>&yen; -1,200.00</td><td>1234</td><td>-1,200.00</td>
            </div>
            <div id="fixBand2"><span>退款</span></div>
            <div id="fixBand15">
              <td>1230</td><td>1231</td><td>财付通-示例外卖</td><td>&yen; -35.50</td><td>1234</td><td>CN</td><td>-35.50</td>
            </div>
            <div id="fixBand2"><span>消费</span></div>
            <div id="fixBand15">
              <td>1231</td><td>0101</td><td>支付宝-示例出行</td><td>&yen; 42.00</td><td>1234</td><td>CN</td><td>42.00</td>
            </div>
            <div id="fixBand15">
              <td>0105</td><td>0106</td><td>CLOUD.EXAMPLE.COM</td><td>&yen; 145.60</td><td>1234</td><td>US</td><td>20.00</td>
            </div>
            <div id="fixBand2"><span>费用</span></div>
            <div id="fixBand15">
              <td>0123</td><td>免年费</td><td>&yen; 0.00</td><td>1234</td><td>0.00</td>
            </div>
            </body></html>
        """.trimIndent().toByteArray(Charsets.UTF_8)

        assertEquals(ProviderKey.CMB, StatementParser.detectProvider(ProviderKey.ALIPAY, "statement.html", html))
        val parsed = StatementParser.parse(ProviderKey.ALIPAY, "statement.html", html)
        assertEquals(ProviderKey.CMB, parsed.provider)
        assertEquals(4, parsed.events.size)
        assertEquals(1, parsed.rawRows.count { it.status == RawRowStatus.NON_TRANSACTION })

        val repay = parsed.events[0]
        assertEquals("2025-12-26", repay.occurredAtText)
        assertEquals("OUT", repay.direction)
        assertEquals("1200.00", repay.amountDecimal)
        assertEquals("预约还款", repay.transactionType)

        val refund = parsed.events[1]
        assertEquals("2025-12-30", refund.occurredAtText)
        assertEquals("IN", refund.direction)
        assertEquals("REFUND", refund.eventType)
        assertEquals("35.50", refund.amountDecimal)
        assertEquals("财付通 卡号1234", refund.paymentMethod)

        val domestic = parsed.events[2]
        assertEquals("2025-12-31", domestic.occurredAtText)
        assertEquals("OUT", domestic.direction)
        assertEquals("42.00", domestic.amountDecimal)
        assertEquals("支付宝 卡号1234", domestic.paymentMethod)

        val foreign = parsed.events[3]
        assertEquals("2026-01-05", foreign.occurredAtText)
        assertEquals("CNY", foreign.currency)
        assertEquals("145.60", foreign.amountDecimal)
        assertEquals("US 20.00", foreign.note)
    }

    @Test
    fun cmbDailyHtmlParsesMultiCurrencyWhenImportedManually() {
        val html = """
            <html><head><meta charset="utf-8"></head><body>
            <div>2026/02/10&nbsp;您的消费明细如下：</div>
            <div id="fixBand4">
              <span id="fixBand5">09:15:20</span>
              <span id="fixBand12">CNY 18.50</span>
              <span>尾号1234 消费 支付宝-示例早餐店</span>
            </div>
            <div id="fixBand4">
              <span id="fixBand5">21:00:05</span>
              <span id="fixBand12">USD 9.99</span>
              <span>尾号1234 邮购 EXAMPLE CLOUD SERVICE US</span>
            </div>
            </body></html>
        """.trimIndent().toByteArray(Charsets.UTF_8)

        val parsed = CmbEmailHtmlReader.read(html)
        assertEquals(2, parsed.events.size)
        assertEquals("2026-02-10 09:15:20", parsed.events[0].occurredAtText)
        assertEquals("CNY", parsed.events[0].currency)
        assertEquals("18.50", parsed.events[0].amountDecimal)
        assertEquals("支付宝 卡号1234", parsed.events[0].paymentMethod)

        assertEquals("2026-02-10 21:00:05", parsed.events[1].occurredAtText)
        assertEquals("USD", parsed.events[1].currency)
        assertEquals("9.99", parsed.events[1].amountDecimal)
    }

    @Test
    fun mailClientExtractsMonthlyCmbHtmlAndSkipsDailyDigest() {
        val session = Session.getInstance(Properties())
        val client = EmailMailClient()

        val monthlyMsg = MimeMessage(session).apply {
            setFrom(InternetAddress("ccsvc@message.cmbchina.com", "招商银行信用卡", "UTF-8"))
            setSubject("招商银行信用卡电子账单", "UTF-8")
            setContent(
                "<html><body><div id='fixBand38'><span id='statementCycle'>2026/01/24-2026/02/23</span></div>" +
                    "<div id='fixBand15'><td>0201</td><td>0202</td><td>支付宝-示例</td><td>&yen; 10.00</td><td>1234</td><td>CN</td><td>10.00</td></div></body></html>",
                "text/html; charset=utf-8",
            )
            saveChanges()
        }
        val monthlyItems = client.extractBillItemsFromMessage(monthlyMsg)
        assertEquals(1, monthlyItems.size)
        assertEquals(ProviderKey.CMB, monthlyItems[0].provider)
        assertEquals("招商银行信用卡电子账单_2026-01-24_2026-02-23.html", monthlyItems[0].fileName)

        val dailyMsg = MimeMessage(session).apply {
            setFrom(InternetAddress("ccsvc@message.cmbchina.com", "招商银行信用卡", "UTF-8"))
            setSubject("每日信用管家", "UTF-8")
            setContent(
                "<html><body>2026/02/10 您的消费明细如下：<div id='fixBand4'><span>09:00:00</span><span>CNY 10.00</span><span>尾号1234 消费 示例</span></div></body></html>",
                "text/html; charset=utf-8",
            )
            saveChanges()
        }
        assertTrue(client.extractBillItemsFromMessage(dailyMsg).isEmpty())

        val alipayZipMsg = MimeMessage(session).apply {
            setFrom(InternetAddress("service@mail.alipay.com", "支付宝提醒", "UTF-8"))
            setSubject("示例用户的支付宝交易流水明细", "UTF-8")
            val mp = MimeMultipart()
            val body = MimeBodyPart().apply { setText("附件已加密", "UTF-8") }
            val att = MimeBodyPart().apply {
                dataHandler = DataHandler(ByteArrayDataSource(byteArrayOf(0x50, 0x4B, 0x03, 0x04), "application/octet-stream"))
                val target = "支付宝交易明细(20260101-20260201).zip"
                val gb = target.toByteArray(Charset.forName("GB18030"))
                setHeader("Content-Disposition", "attachment; filename=\"=?GB18030?Q?${toQEncoded(gb)}?=\"")
            }
            mp.addBodyPart(body)
            mp.addBodyPart(att)
            setContent(mp)
            saveChanges()
        }
        val alipayItems = client.extractBillItemsFromMessage(alipayZipMsg)
        assertEquals(1, alipayItems.size)
        assertEquals(ProviderKey.ALIPAY, alipayItems[0].provider)
        assertEquals("支付宝交易明细(20260101-20260201).zip", alipayItems[0].fileName)
        assertFalse(alipayItems[0].passwordHint.isNullOrBlank())

        // 第三方普通商户发票 PDF（标题含「账单」但既非招行也非支付宝/微信）不应误判为招行并卡死同步。
        val thirdPartyInvoiceMsg = MimeMessage(session).apply {
            setFrom(InternetAddress("billing@example-cloud.test", "Example Cloud", "UTF-8"))
            setSubject("您在 Example Cloud 的账单已创建", "UTF-8")
            val mp = MimeMultipart()
            val att = MimeBodyPart().apply {
                dataHandler = DataHandler(ByteArrayDataSource("%PDF-1.4 dummy".toByteArray(), "application/pdf"))
                fileName = "invoice-账单-999999.pdf"
            }
            mp.addBodyPart(att)
            setContent(mp)
            saveChanges()
        }
        assertTrue(client.extractBillItemsFromMessage(thirdPartyInvoiceMsg).isEmpty())
    }

    @Test
    fun mailClientExtractsWechatOfficialDownloadLinkAndRejectsUntrustedUrls() {
        val client = EmailMailClient()
        assertTrue(
            client.isTrustedWechatBillDownloadUrl(
                "https://tenpay.wechatpay.cn/userroll/userbilldownload/downloadfilefromemail?encrypted_file_data=abc123",
            ),
        )
        assertFalse(
            client.isTrustedWechatBillDownloadUrl(
                "http://tenpay.wechatpay.cn/userroll/userbilldownload/downloadfilefromemail?encrypted_file_data=abc123",
            ),
        )
        assertFalse(
            client.isTrustedWechatBillDownloadUrl(
                "https://evil.example.com/userroll/userbilldownload/downloadfilefromemail?encrypted_file_data=abc123",
            ),
        )
        assertFalse(
            client.isTrustedWechatBillDownloadUrl(
                "https://tenpay.wechatpay.cn/other/path",
            ),
        )

        val session = Session.getInstance(Properties())
        val wechatMsg = MimeMessage(session).apply {
            setHeader("Message-ID", "<wx-bill-001@tencent.com>")
            setFrom(InternetAddress("wechatpay@tencent.com", "微信支付", "UTF-8"))
            setSubject("微信支付-账单流水文件(20260101-20260331)", "UTF-8")
            setContent(
                """<html><body><p>点击下载</p><a href="https://tenpay.wechatpay.cn/userroll/userbilldownload/downloadfilefromemail?encrypted_file_data=SYNTHETIC_TOKEN&amp;k=1">点击下载</a></body></html>""",
                "text/html; charset=utf-8",
            )
            saveChanges()
        }

        val fakeZip = createZipBytes("微信支付账单流水文件.xlsx", byteArrayOf(0x50, 0x4B, 0x03, 0x04), password = "123456")
        var downloadedUrl: String? = null
        val items = client.extractBillItemsFromMessage(
            message = wechatMsg,
            urlDownloader = { url ->
                downloadedUrl = url
                EmailMailClient.DownloadedUrlPayload(
                    fileName = "微信支付账单流水文件(20260101-20260331).zip",
                    bytes = fakeZip,
                )
            },
        )
        assertEquals(
            "https://tenpay.wechatpay.cn/userroll/userbilldownload/downloadfilefromemail?encrypted_file_data=SYNTHETIC_TOKEN&k=1",
            downloadedUrl,
        )
        assertEquals(1, items.size)
        assertEquals(ProviderKey.WECHAT, items[0].provider)
        assertEquals("微信支付账单流水文件(20260101-20260331).zip", items[0].fileName)
        assertFalse(items[0].passwordHint.isNullOrBlank())

        // 已处理/已缓存的 messageKey 不重复请求下载链接。
        var calledAgain = false
        val skipped = client.extractBillItemsFromMessage(
            message = wechatMsg,
            skipDownloadMessageKeys = setOf(items[0].messageKey),
            urlDownloader = {
                calledAgain = true
                null
            },
        )
        assertTrue(skipped.isEmpty())
        assertFalse(calledAgain)
    }

    private fun toQEncoded(bytes: ByteArray): String = buildString {
        for (b in bytes) {
            val v = b.toInt() and 0xFF
            if (v in 0x30..0x39 || v in 0x41..0x5A || v in 0x61..0x7A || v == '.'.code || v == '-'.code || v == '('.code || v == ')'.code) {
                append(v.toChar())
            } else {
                append('=')
                append("%02X".format(v))
            }
        }
    }

    private fun createZipBytes(
        entryName: String,
        content: ByteArray,
        password: String?,
        method: EncryptionMethod = EncryptionMethod.ZIP_STANDARD,
    ): ByteArray {
        val tmpZip = File.createTempFile("test_bill_", ".zip")
        tmpZip.delete()
        val tmpEntry = File.createTempFile("test_entry_", ".bin")
        try {
            tmpEntry.writeBytes(content)
            val zf = if (password != null) ZipFile(tmpZip, password.toCharArray()) else ZipFile(tmpZip)
            val params = ZipParameters().apply {
                fileNameInZip = entryName
                if (password != null) {
                    isEncryptFiles = true
                    encryptionMethod = method
                }
            }
            zf.addFile(tmpEntry, params)
            return tmpZip.readBytes()
        } finally {
            tmpZip.delete()
            tmpEntry.delete()
        }
    }
}
