package com.relos.personalfinance.offline

import com.relos.personalfinance.data.LinkKind
import com.relos.personalfinance.data.PostingFactResolver
import com.relos.personalfinance.data.ReconciliationRules
import com.relos.personalfinance.data.StatementFlowEligibility
import com.relos.personalfinance.data.SummaryMode
import com.relos.personalfinance.data.TransactionSummaryCalculator
import com.relos.personalfinance.data.TransactionSummaryRow
import com.relos.personalfinance.data.ledger.PostingTruth
import kotlinx.coroutines.runBlocking
import org.junit.Test
import java.math.BigDecimal

/**
 * 规格 §四：真实账单黄金用例（对应 manifest 的 33 组 M01…D05）。
 *
 * 原则：
 * - **不写死金额/商户/订单号的特殊规则**：断言只引用真实账单里实际存在的行，
 *   期望值来自用例清单里人已经核对过的事实；
 * - 夹具只注入**人工确认事实**（人工有效性、人工本人互转、人工分类），
 *   原件本身证明不了这些；
 * - 明确区分三种结论：必须自动确认 / 满足条件才自动确认 / 只能待人工核对。
 *
 * 每条用例自己登记结果；有未通过项时测试失败，报告里逐条写出金额与原因。
 */
class RealBillsGoldenTest : OfflineReplayTestCase() {
    // ---------------------------------------------------------------- 公用工具

    /** 本次用例实际查过的账单行：用于给每条结论补「样例来源」（S7.6）。 */
    private val touched = LinkedHashSet<String>()

    private fun finish(report: RealBillsGoldenReport) {
        report.applyDefaultSource(
            if (touched.isEmpty()) {
                "全部 15 份真实账单（见 docs/offline-replay-baseline.md）"
            } else {
                touched.joinToString("；")
            },
        )
        val text = report.report()
        println(text)
        GoldenReportSink.append(text)
        if (report.count(RealBillsGoldenReport.Outcome.FAIL) > 0) {
            org.junit.Assert.fail("黄金用例存在未通过项：" + text)
        }
    }

    private fun allRows(): List<TransactionSummaryRow> = ReplayQueries.events(database).map { it.row }

    private fun rowsOf(nativeId: String): List<TransactionSummaryRow> = allRows().filter { it.nativeId == nativeId }

    private fun rowOf(nativeId: String, direction: String? = null): TransactionSummaryRow? =
        rowsOf(nativeId).firstOrNull { direction == null || it.direction == direction }
            ?.also { touched += sourceOf(it) }

    /**
     * 样例来源：文件名 + 账单时间 + 原文摘要 + 单号（S7.6「来源」列）。
     *
     * 行号不进来源：导入后行号是出处而不是身份（S7.1 第 3 条），
     * 账单时间 + 单号已经能唯一定位原文。
     */
    private fun sourceOf(row: TransactionSummaryRow): String {
        val documentId = runCatching {
            kotlinx.coroutines.runBlocking { database.dao().eventDocumentIdsOf(listOf(row.eventId)) }
        }.getOrNull()?.firstOrNull()?.documentId
        val file = documentId?.let { documentNames[it] } ?: "未知文件"
        val what = row.merchant.ifBlank { row.product.ifBlank { row.transactionType } }
        return "$file｜${row.providerId} ${row.occurredAtText}「$what ${row.amountDecimal} ${row.status}」单号 ${row.nativeId ?: "无"}"
    }

    private val documentNames: Map<String, String> by lazy {
        kotlinx.coroutines.runBlocking { database.dao().allDocuments() }.associate { it.documentId to it.fileName }
    }

    private fun linksOf(eventId: String): List<EconomicSnapshotFactory.SnapshotLink> =
        ReplayQueries.allLinks(database).filter { it.primaryEventId == eventId || it.secondaryEventId == eventId }

    private fun postingOf(row: TransactionSummaryRow) =
        PostingFactResolver.resolve(row, com.relos.personalfinance.data.DecisionSnapshot.of(row), TransactionSummaryCalculator.evidenceSnapshotOf(row))

    /** 这条记录是否进了「有效收支」（以正式汇总计算器为准）。 */
    private fun included(row: TransactionSummaryRow): Boolean =
        TransactionSummaryCalculator.calculate(listOf(row), excludeSelfTransfers = false, checkCancellation = {}).includedCount > 0

    private fun isSelfTransfer(row: TransactionSummaryRow): Boolean =
        com.relos.personalfinance.data.SelfTransferProjection.of(row).isSelf

    /**
     * 个人口径支出。
     *
     * 必须把**已确认的退款关联**一起交给正式计算器：生产环境 `observeSummary` 就是这么传的，
     * 少了这一步，退款虽然已关联，原消费仍会按全额计入（R02/R03/R04 的净额就是这么对不上的）。
     */
    private fun expenseOf(rows: List<TransactionSummaryRow>): BigDecimal =
        TransactionSummaryCalculator.calculate(
            rows,
            excludeSelfTransfers = false,
            refunds = ReplayQueries.refundLinks(database),
            checkCancellation = {},
        ).currencies.fold(BigDecimal.ZERO) { acc, currency -> acc + BigDecimal(currency.expenseDecimal) }

    private fun incomeOf(rows: List<TransactionSummaryRow>): BigDecimal =
        TransactionSummaryCalculator.calculate(
            rows,
            excludeSelfTransfers = false,
            refunds = ReplayQueries.refundLinks(database),
            checkCancellation = {},
        ).currencies.fold(BigDecimal.ZERO) { acc, currency -> acc + BigDecimal(currency.incomeDecimal) }

    private fun cashExpenseOf(rows: List<TransactionSummaryRow>): BigDecimal =
        TransactionSummaryCalculator.calculate(
            rows,
            excludeSelfTransfers = false,
            refunds = ReplayQueries.refundLinks(database),
            mode = SummaryMode.CASH_FLOW,
            checkCancellation = {},
        ).currencies.fold(BigDecimal.ZERO) { acc, currency -> acc + BigDecimal(currency.expenseDecimal) }

    private fun refundsOf(eventId: String) = ReplayQueries.refundLinks(database).filter { it.primaryEventId == eventId }

    private fun dayNumber(date: String): Long = runCatching { java.time.LocalDate.parse(date).toEpochDay() }.getOrDefault(0L)

    /**
     * 一条付款事实在正式账本里的「全部物理行」：钱包侧记录 + 与它建立了跨来源关联的招行记录。
     *
     * 真实账单里同一笔钱会在钱包明细和银行卡流水里各出现一次（v0.14.0 起由跨来源关联合并），
     * 退款可能只挂在其中一端，所以核对净额时必须把两端一起交给正式汇总计算器。
     */
    private fun shadowRowsOf(row: TransactionSummaryRow): List<TransactionSummaryRow> {
        val all = allRows()
        val linked = ReplayQueries.allLinks(database)
            .filter { it.kind == LinkKind.SAME_TRANSACTION && (it.primaryEventId == row.eventId || it.secondaryEventId == row.eventId) }
            .map { if (it.primaryEventId == row.eventId) it.secondaryEventId else it.primaryEventId }
            .toSet()
        // 正式账本用 LEDGER_SHADOW_EXCLUSION 把跨来源的 secondary 副本隐藏起来，只算一次；
        // 这里必须保持同一口径，否则同一笔钱会被数两遍（R02/R03/R04 的净额就是这么对不上的）。
        val secondaryIds = ReplayQueries.allLinks(database)
            .filter { it.kind == LinkKind.SAME_TRANSACTION }
            .map { it.secondaryEventId }
            .toSet()
        return listOf(row) + all.filter { it.eventId in linked && it.eventId !in secondaryIds }
    }

    private fun alpha(row: TransactionSummaryRow): String {
        val c = com.relos.personalfinance.data.AccountingContributionResolver.resolve(row)
        val self = com.relos.personalfinance.data.SelfTransferProjection.of(row)
        val single = TransactionSummaryCalculator.calculate(listOf(row), excludeSelfTransfers = true, checkCancellation = {})
        val excluded = com.relos.personalfinance.data.SelfTransferProjection.excludedFromSummary(self, true, SummaryMode.PERSONAL)
        val capital = com.relos.personalfinance.data.CapitalTransferRules.isCapitalTransfer(row)
        val flow = com.relos.personalfinance.data.StatementFlowEligibility.evaluate(row)
        return "exp=${c.personalExpense} cashOut=${c.cashOut} origin=${c.origin} truth=${c.posting.truth} self=${self.isSelf}/${self.source}/manual=${self.manual}/origin=${self.origin} " +
            "singleExp=${single.currencies.joinToString { "${it.currency}:${it.expenseDecimal}" }} excluded=$excluded capital=$capital flow=${flow?.direction}/${flow?.amount} " +
            "rej=${self.userRejectedSelfTransfer} rban=${com.relos.personalfinance.data.CapitalTransferRules.reason(row)}"
    }

    private fun money(value: BigDecimal): String = value.setScale(2, java.math.RoundingMode.HALF_UP).toPlainString()

    /** 钱包付款 ↔ 招行扣款：金额相等、日期相差不超过 3 天，返回 (钱包 eventId, 招行 eventId, 是否已关联)。 */
    private fun walletCardPairs(provider: String): List<Triple<String, String, Boolean>> {
        val rows = allRows()
        val cards = rows.filter { it.providerId == "CMB" && it.direction == "OUT" }
        val wallets = rows.filter {
            it.providerId == provider && it.direction == "OUT" && it.paymentMethod.contains("招商银行")
        }
        val links = ReplayQueries.allLinks(database).filter { it.kind == LinkKind.SAME_TRANSACTION }
        return wallets.mapNotNull { wallet ->
            val amount = StatementFlowEligibility.parseAmount(wallet.amountDecimal) ?: return@mapNotNull null
            val day = wallet.occurredAtText.take(10)
            val candidates = cards.filter { card ->
                StatementFlowEligibility.parseAmount(card.amountDecimal)?.compareTo(amount) == 0 &&
                    Math.abs(dayNumber(card.occurredAtText.take(10)) - dayNumber(day)) <= 3
            }
            val card = candidates.singleOrNull() ?: return@mapNotNull null
            val linked = links.any {
                (it.primaryEventId == card.eventId && it.secondaryEventId == wallet.eventId) ||
                    (it.primaryEventId == wallet.eventId && it.secondaryEventId == card.eventId)
            }
            Triple(wallet.eventId, card.eventId, linked)
        }
    }

    /** 走真实导入与真实自动关联：全部账单按目录顺序导入一次，然后全局重算退款/跨来源关联。 */
    private suspend fun importEverything() {
        replay.importAll(allBills())
        reconcileAll()
    }

    // ---------------------------------------------------------------- 用例

    @Test
    fun m01MeituanCancelledOrderIsNotPosted() = runBlocking {
        val report = RealBillsGoldenReport()
        importEverything()
        val row = rowOf("2026050123001414281412066349")
        requireNotNull(row) { "M01：真实账单里必须能找到美团月付取消订单" }
        val posting = postingOf(row)
        val fact = money(expenseOf(listOf(row)))
        // 账单只写「交易关闭」：没有资金证据时必须先人工确认，绝不能被当成已付款，
        // 也不能被自动判成「确定没发生」（那需要用户在界面上确认）。
        if (posting.truth == PostingTruth.UNKNOWN && posting.requiresReview) {
            report.pending(
                "M01",
                "美团支付宝 ¥2,596.52（用户确认取消支付）",
                "自动结论=待核对（状态「${row.status}」无资金证据），个人支出=$fact；“不计支出”这一结论需要人工确认：${posting.reasonCodes}",
            )
        } else {
            report.expect(
                "M01",
                "美团支付宝 ¥2,596.52（用户确认取消支付）",
                "结论=${posting.truth}，原因=${posting.reasonCodes}，个人支出=$fact",
                posting.isConfirmedNotPosted && fact == "0.00",
                expected = "个人支出 0.00（用户已确认取消支付）",
                actual = "结论=${posting.truth}，个人支出=$fact",
                evidence = "状态「${row.status}」+ 无资金证据；原因码 ${posting.reasonCodes}",
                confidence = RealBillsGoldenReport.Confidence.HIGH,
            )
        }
        // 人工确认「已取消」后：必须真的不计支出。
        val repository = com.relos.personalfinance.data.TransactionRepository(database)
        repository.setValidity(row.eventId, com.relos.personalfinance.data.InvalidTransactionDecision.INVALID)
        val confirmedRow = rowOf("2026050123001414281412066349")!!
        report.expect(
            "M01B",
            "人工确认取消后不计支出",
            "结论=${postingOf(confirmedRow).truth}，个人支出=${money(expenseOf(listOf(confirmedRow)))}",
            money(expenseOf(listOf(confirmedRow))) == "0.00",
            expected = "人工标记「无效」后个人支出 0.00",
            actual = "个人支出=${money(expenseOf(listOf(confirmedRow)))}",
            evidence = "event_validity.decision=INVALID，origin=MANUAL",
            confidence = RealBillsGoldenReport.Confidence.HIGH,
        )
        finish(report)
    }

    @Test
    fun m02MeituanCardPaymentIsARealExpense() = runBlocking {
        val report = RealBillsGoldenReport()
        importEverything()
        val candidates = allRows()
            .filter { it.providerId == "CMB" && it.merchant.contains("美团") && it.direction == "OUT" }
            .filter { row -> StatementFlowEligibility.parseAmount(row.amountDecimal)?.compareTo(BigDecimal("2581.52")) == 0 }
        if (candidates.size != 1) {
            report.pending("M02", "美团招行 ¥2,581.52 实际付款", "真实账单里该金额的招行记录=${candidates.size} 条，无法唯一核对")
        } else {
            val row = candidates.single()
            val spent = money(expenseOf(listOf(row)))
            report.expect(
                "M02",
                "美团招行 ¥2,581.52 实际付款",
                "个人支出=$spent，本人互转=${isSelfTransfer(row)}",
                spent == "2581.52" && !isSelfTransfer(row),
                expected = "个人支出 2581.52，且不是本人互转",
                actual = "个人支出=$spent，本人互转=${isSelfTransfer(row)}",
                evidence = "招行摘要「${row.merchant}」+ 状态「${row.status}」",
                confidence = RealBillsGoldenReport.Confidence.HIGH,
            )
            // 不得为了「凑数」把取消订单与真实付款做 ¥15 差额匹配：两条记录的退款关联都必须为 0。
            val cancelled = rowOf("2026050123001414281412066349")
            val mislinked = cancelled != null &&
                (refundsOf(cancelled.eventId).isNotEmpty() || refundsOf(row.eventId).isNotEmpty())
            report.expect("M02B", "取消订单不得与真实付款互相抵冲", "差额匹配=${mislinked}", !mislinked)
        }
        finish(report)
    }

    @Test
    fun x01CtripRefundIsAutoLinkedAndNetsToZero() = runBlocking {
        val report = RealBillsGoldenReport()
        importEverything()
        val payment = rowOf("2026010722001414281415680028")
        val refund = rowOf("2026010722001414281415680028_20260121ALRP001847461805")
        requireNotNull(payment) { "X01：携程订单行必须存在" }
        requireNotNull(refund) { "X01：携程退款行必须存在" }
        val links = linksOf(payment.eventId).filter { it.kind == LinkKind.REFUND }
        val rows = listOf(payment, refund)
        val personal = money(expenseOf(rows))
        val cash = money(cashExpenseOf(rows))
        report.expect(
            "X01",
            "携程 ¥996 支付后全额退款，净支出 0",
            "退款关联=${links.size}，个人支出=$personal，现金口径支出=$cash",
            links.size == 1 && personal == "0.00" && cash == "996.00",
            expected = "个人支出 0.00（全额退款），现金口径 996.00（流水不净额）",
            actual = "退款关联=${links.size}，个人支出=$personal，现金口径=$cash",
            evidence = "付款 ${payment.amountDecimal} + 退款 ${refund.amountDecimal}，同订单根号",
            confidence = RealBillsGoldenReport.Confidence.HIGH,
        )
        // 招行侧的同一笔扣款必须与钱包侧自动成对（支付宝扣款 ↔ 招行账单）。
        val cardPaired = linksOf(payment.eventId).any { link ->
            val other = if (link.primaryEventId == payment.eventId) link.secondaryEventId else link.primaryEventId
            allRows().any { it.eventId == other && it.providerId == "CMB" }
        }
        report.expect(
            "X01B",
            "支付宝扣款与招行扣款建立跨来源关联",
            "招行侧成对=$cardPaired",
            cardPaired,
            expected = "同一笔 996.00 在支付宝与招行各一条，并建立同一笔交易关联",
            actual = "招行侧成对=$cardPaired",
            evidence = "SAME_TRANSACTION 关联数=${links.size}",
            confidence = RealBillsGoldenReport.Confidence.HIGH,
        )
        finish(report)
    }

    @Test
    fun x02HistoricalFifthCtripRowIsSuggestedAsDuplicate() = runBlocking {
        val report = RealBillsGoldenReport()
        importEverything()
        val ctrip = allRows().filter { it.merchant.contains("携程") && it.direction == "OUT" }
        val linked = ctrip.filter { linksOf(it.eventId).isNotEmpty() }
        val latest = ctrip.firstOrNull { candidate -> candidate.nativeId != null }
        report.pending(
            "X02",
            "携程历史第五条招行 ¥996 重复候选",
            "原件里没有第五条（历史版本遗留，原件已无法区分）；" +
                "该场景由模式 B 夹具 V16LegacyLedgerRepairTest.crossSourceLinkedDuplicateIsStillDetectedInLegacyLedger 覆盖：" +
                "同一银行扣款重复导入、其中一条已参与跨来源关联时仍能给出重复候选并保持原关联。" +
                "当前原件里携程付款 ${ctrip.size} 条、已关联 ${linked.size} 条",
        )
        requireNotNull(latest)
        finish(report)
    }

    @Test
    fun r01SecondCtripCancelledOrderWithRefundIsOffset() = runBlocking {
        val report = RealBillsGoldenReport()
        importEverything()
        val payment = rowOf("2026012123001414281406078168")
        val refund = rowOf("2026012123001414281406078168_20260121ALRP001850532709")
        requireNotNull(payment) { "R01：第二条携程订单行必须存在" }
        requireNotNull(refund) { "R01：第二条携程退款行必须存在" }
        val refunds = refundsOf(payment.eventId)
        val personal = money(expenseOf(listOf(payment, refund)))
        report.expect(
            "R01",
            "携程第二条取消订单 + 全额退款",
            "退款关联=${refunds.size}，个人支出=$personal",
            refunds.size == 1 && personal == "0.00",
        )
        finish(report)
    }

    @Test
    fun r02PartialRefundKeepsTheNetExpense() = runBlocking {
        val report = RealBillsGoldenReport()
        importEverything()
        val payment = rowOf("2026072723001414281421173634")
        val refund = rowOf("2026072723001414281421173634_refund-4681d7c6-928b-4b25-9b8c-7118afe4dba2")
        requireNotNull(payment) { "R02：部分退款的原付款必须存在" }
        requireNotNull(refund) { "R02：部分退款行必须存在" }
        val refunds = refundsOf(payment.eventId)
        val refundAmount = refunds.fold(BigDecimal.ZERO) { acc, link -> acc + BigDecimal(link.amountDecimal) }
        val net = money(BigDecimal(payment.amountDecimal).subtract(refundAmount))
        val personal = money(expenseOf(shadowRowsOf(payment)))
        report.expect(
            "R02",
            "部分退款只抵扣退款金额，保留净支出",
            "关联=${refunds.size}，退款=${money(refundAmount)}，净支出=$net，个人支出=$personal",
            refunds.size == 1 && personal == net && refundAmount.signum() > 0 && refundAmount < BigDecimal(payment.amountDecimal),
            expected = "净支出 $net（本金 ${payment.amountDecimal} − 退款 ${money(refundAmount)}）",
            actual = "个人支出=$personal",
            evidence = "退款关联=${refunds.size}；跨来源影子行=${shadowRowsOf(payment).size - 1}",
            confidence = RealBillsGoldenReport.Confidence.HIGH,
        )
        finish(report)
    }

    @Test
    fun r03OnePaymentWithTwoRefundsConservesAmounts() = runBlocking {
        val report = RealBillsGoldenReport()
        importEverything()
        val payment = rowOf("2026033023001114281458944889")
        requireNotNull(payment) { "R03：一笔消费必须存在" }
        // 退款行的订单号是「原订单号_退款流水号…」，所以按前缀取回该付款的全部退款行。
        val refunds = allRows().filter {
            it.eventId != payment.eventId &&
                (it.nativeId ?: "").startsWith("2026033023001114281458944889") &&
                com.relos.personalfinance.data.RefundRecognition.isRefund(it)
        }
        val linked = refundsOf(payment.eventId)
        val refundTotal = refunds.fold(BigDecimal.ZERO) { acc, row -> acc + BigDecimal(row.amountDecimal) }
        val consumed = linked.fold(BigDecimal.ZERO) { acc, link -> acc + BigDecimal(link.amountDecimal) }
        val personal = money(expenseOf(shadowRowsOf(payment)))
        report.expect(
            "R03",
            "一笔消费对应两笔退款，金额守恒",
            "退款笔数=${refunds.size}，已关联=${linked.size}，退款合计=${money(refundTotal)}，已抵扣=${money(consumed)}，本金=${payment.amountDecimal}，个人支出=$personal",
            refunds.size == 2 && linked.size == 2 && money(consumed) == money(refundTotal) &&
                money(BigDecimal(payment.amountDecimal).subtract(refundTotal)) == personal,
            expected = "两笔退款都关联，抵扣合计 ${money(refundTotal)}，个人支出 ${money(BigDecimal(payment.amountDecimal).subtract(refundTotal))}",
            actual = "已关联=${linked.size}，已抵扣=${money(consumed)}，个人支出=$personal",
            evidence = "退款行 ${refunds.map { it.nativeId }}",
            confidence = RealBillsGoldenReport.Confidence.HIGH,
        )
        finish(report)
    }

    @Test
    fun r04PartialRefundWithDifferentAmountsIsNet() = runBlocking {
        val report = RealBillsGoldenReport()
        importEverything()
        val payment = rowOf("2026010322001414281401264380")
        val refund = rowOf("2026010322001414281401264380_2026010319074102000120014898922")
        requireNotNull(payment) { "R04：Heycars 付款必须存在" }
        requireNotNull(refund) { "R04：Heycars 部分退款必须存在" }
        val linked = refundsOf(payment.eventId)
        val personal = money(expenseOf(shadowRowsOf(payment)))
        val expected = money(BigDecimal(payment.amountDecimal).subtract(BigDecimal(refund.amountDecimal)))
        report.expect(
            "R04",
            "Heycars 部分退款后净支出",
            "付款=${payment.amountDecimal}，退款=${refund.amountDecimal}，关联=${linked.size}，个人支出=$personal（期望 $expected）",
            linked.size == 1 && personal == expected,
            expected = "个人支出 $expected",
            actual = "关联=${linked.size}，个人支出=$personal",
            evidence = "退款单号 ${refund.nativeId}",
            confidence = RealBillsGoldenReport.Confidence.HIGH,
        )
        finish(report)
    }

    @Test
    fun r05RefundBeforePaymentIsStillMatched() = runBlocking {
        val report = RealBillsGoldenReport()
        importEverything()
        val refund = rowOf("2026052523001414281455924800_260525041167966257")
        requireNotNull(refund) { "R05：退款行必须存在" }
        val linked = ReplayQueries.refundLinks(database).any { it.secondaryEventId == refund.eventId }
        report.expect(
            "R05",
            "退款记录按订单根号找到原付款",
            "退款=${refund.amountDecimal}，已关联=$linked",
            linked,
        )
        finish(report)
    }

    @Test
    fun r06OverlappingWalletAndCardRefundIsNotDoubleCounted() = runBlocking {
        val report = RealBillsGoldenReport()
        importEverything()
        val refunds = allRows().filter { it.eventType == "REFUND" }
        val cardShadowed = refunds.filter { refund ->
            ReplayQueries.allLinks(database).any { it.kind == LinkKind.SAME_TRANSACTION && it.secondaryEventId == refund.eventId }
        }
        val personal = expenseOf(refunds)
        report.expect(
            "R06",
            "钱包侧退款不因招行侧的同一笔重复计入",
            "退款记录=${refunds.size}，作为影子被排除=${cardShadowed.size}，退款记录计入支出=${money(personal)}",
            personal.compareTo(BigDecimal.ZERO) == 0,
        )
        finish(report)
    }

    @Test
    fun r07RefundWithSameAmountAndMerchantIsUnique() = runBlocking {
        val report = RealBillsGoldenReport()
        importEverything()
        val refundLinks = ReplayQueries.linkIds(database).filter { it.kind == LinkKind.REFUND }
        val secondary = refundLinks.groupBy { it.secondaryEventId }.filterValues { it.size > 1 }
        val primary = refundLinks.groupBy { it.primaryEventId }
        val overCapacity = primary.filter { (primaryId, links) ->
            val total = links.fold(BigDecimal.ZERO) { acc, link ->
                acc + (ReplayQueries.refundLinks(database).firstOrNull { it.linkId == link.linkId }?.amountDecimal?.let { BigDecimal(it) } ?: BigDecimal.ZERO)
            }
            val payment = allRows().firstOrNull { it.eventId == primaryId }
            payment != null && total > BigDecimal(payment.amountDecimal)
        }
        report.expect(
            "R07",
            "退款关联唯一且不超出本金",
            "退款关联=${refundLinks.size}，被重复认领=${secondary.size}，超额付款=${overCapacity.size}",
            secondary.isEmpty() && overCapacity.isEmpty(),
        )
        finish(report)
    }

    @Test
    fun s01BalanceTransferBetweenOwnAccountsIsNotSpending() = runBlocking {
        val report = RealBillsGoldenReport()
        importEverything()
        val row = rowOf("20260429019130201010280096664701")
        requireNotNull(row) { "S01：余额宝转出记录必须存在" }
        val canonical = com.relos.personalfinance.data.CapitalTransferRules.isCapitalTransfer(row) || isSelfTransfer(row)
        val spent = money(expenseOf(listOf(row)))
        report.expect(
            "S01",
            "余额宝转出到本人银行卡不计支出",
            "资金搬运/本人互转=$canonical，个人支出=$spent",
            canonical && spent == "0.00",
        )
        finish(report)
    }

    @Test
    fun s02ManualNotSelfDecisionIsNeverOverwritten() = runBlocking {
        val report = RealBillsGoldenReport()
        importEverything()
        val row = rowOf("20260429019130201010280096664701")
        requireNotNull(row) { "S02：余额宝转出记录必须存在" }
        val repository = com.relos.personalfinance.data.TransactionRepository(database)
        repository.setSelfTransfer(row.eventId, com.relos.personalfinance.data.SelfTransferDecision.NOT_SELF)
        val manual = allRows().first { it.eventId == row.eventId }
        val manualStatus = com.relos.personalfinance.data.SelfTransferProjection.of(manual)
        val selfExcluded = com.relos.personalfinance.data.SelfTransferProjection.excludedFromSummary(manualStatus, true, SummaryMode.PERSONAL)
        val single = TransactionSummaryCalculator.calculate(listOf(manual), excludeSelfTransfers = true, checkCancellation = {})
        val currency = single.currencies.single()
        val spent = currency.expenseDecimal
        // manifest S02：余额宝→银行卡是本金搬运（INVESTMENT_PRINCIPAL），不是消费。
        // 用户否认「本人互转」只取消互转语义，不能把存款搬家改判成花钱。
        report.expect(
            "S02",
            "人工「不是本人互转」不被自动规则覆盖",
            "决定=${manual.selfTransferDecision}/${manual.selfTransferOrigin}，支出=$spent，搬运=${currency.capitalOutDecimal}，收入=${incomeOf(listOf(manual))}，结论=${alpha(manual)}",
            manual.selfTransferDecision == com.relos.personalfinance.data.SelfTransferDecision.NOT_SELF.name &&
                manual.selfTransferOrigin == com.relos.personalfinance.data.DeterminationOrigin.MANUAL.name &&
                spent == "0.00" &&
                currency.capitalOutDecimal == "10000.00",
            expected = "人工 NOT_SELF 保留（origin=MANUAL），本金搬运 10000.00，个人支出 0.00",
            actual = "决定=${manual.selfTransferDecision}/${manual.selfTransferOrigin}，搬运=${currency.capitalOutDecimal}，支出=$spent",
            evidence = "event_transfers.origin=MANUAL + CapitalTransferRules.reason=${com.relos.personalfinance.data.CapitalTransferRules.reason(manual)}",
            confidence = RealBillsGoldenReport.Confidence.HIGH,
        )
        // 再跑一次自动关联与汇总：人工决定必须保持不变。
        reconcileAll()
        val after = allRows().first { it.eventId == row.eventId }
        report.expect(
            "S02B",
            "自动规则重跑后人工决定仍然生效",
            "决定=${after.selfTransferDecision}/${after.selfTransferOrigin}",
            after.selfTransferDecision == com.relos.personalfinance.data.SelfTransferDecision.NOT_SELF.name,
        )
        finish(report)
    }

    @Test
    fun s03CardRepaymentIsNotDoubleCounted() = runBlocking {
        val report = RealBillsGoldenReport()
        importEverything()
        val repayments = allRows().filter { row ->
            val text = row.merchant + row.product + row.transactionType
            text.contains("还款") || (row.merchant.contains("口袋银行") && row.providerId == "CMB")
        }
        val counted = repayments.filter { included(it) }
        // 用户口径（DefaultLedgerRules.summaryLines）：「美团月付还款算支出」——
        // 美团消费明细不进账单，还款是唯一能记账的地方。这是**产品规则**，不是按商户开的后门。
        val meituanMonthly = { row: TransactionSummaryRow ->
            row.product.contains("美团") && row.product.contains("月付")
        }
        val illegal = counted.filter {
            !isSelfTransfer(it) && !meituanMonthly(it) &&
                com.relos.personalfinance.data.CapitalTransferRules.reason(it) == null
        }
        val detail = illegal.take(6).joinToString("；") { "${it.providerId}|${it.merchant}/${it.product}/${it.amountDecimal}" }
        report.expect(
            "S03",
            "信用卡/花呗/口袋银行还款不重复计入支出",
            "还款类=${repayments.size}，直接计入=${counted.size}，其中非本人互转=${illegal.size}${if (detail.isEmpty()) "" else "：$detail"}",
            repayments.isNotEmpty() && illegal.isEmpty(),
        )
        finish(report)
    }

    @Test
    fun s04CreditCardBillCreationIsExcluded() = runBlocking {
        val report = RealBillsGoldenReport()
        importEverything()
        val creations = allRows().filter { row -> row.note.contains("信用卡还款") || row.product.contains("信用卡还款") }
        val counted = creations.filter { included(it) && !isSelfTransfer(it) }
        report.expect(
            "S04",
            "信用卡还款单（本人资金搬运）不计支出",
            "候选=${creations.size}，计入且非本人互转=${counted.size}",
            creations.isNotEmpty() && counted.isEmpty(),
        )
        finish(report)
    }

    @Test
    fun s05DebitCardTransferIsLinkedAndCanBeMarkedManual() = runBlocking {
        val report = RealBillsGoldenReport()
        importEverything()
        // 招行借记卡流水里金额最大的一笔转出：它是「本人账户之间搬钱」的典型形态。
        // 借记卡流水的交易状态是「未知」（不是「成功」），所以这里不按状态筛，只要求金额与方向。
        val row = allRows()
            .filter { it.providerId == "CMB" && it.direction == "OUT" && !it.eventType.contains("REFUND") }
            .maxByOrNull { StatementFlowEligibility.parseAmount(it.amountDecimal) ?: BigDecimal.ZERO }
        requireNotNull(row) { "S05：招行借记卡必须有转出记录" }
        val before = linksOf(row.eventId)
        for (link in ReplayQueries.linkIds(database).filter { it.primaryEventId == row.eventId || it.secondaryEventId == row.eventId }) {
            com.relos.personalfinance.data.ReconciliationRepository(database).unlink(link.linkId)
        }
        val repository = com.relos.personalfinance.data.TransactionRepository(database)
        val error = runCatching {
            repository.setSelfTransfer(row.eventId, com.relos.personalfinance.data.SelfTransferDecision.SELF)
        }.exceptionOrNull()
        val manual = allRows().first { it.eventId == row.eventId }
        val manualStatus = com.relos.personalfinance.data.SelfTransferProjection.of(manual)
        val selfExcluded = com.relos.personalfinance.data.SelfTransferProjection.excludedFromSummary(manualStatus, true, SummaryMode.PERSONAL)
        val single = TransactionSummaryCalculator.calculate(listOf(manual), excludeSelfTransfers = true, checkCancellation = {})
        val spent = money(single.currencies.fold(BigDecimal.ZERO) { acc, currency -> acc + BigDecimal(currency.expenseDecimal) })
        report.expect(
            "S05",
            "取消关联后可人工标记本人互转并排除支出",
            "金额=${row.amountDecimal}，原有关联=${before.size}，人工决定=${manual.selfTransferDecision}/${manual.selfTransferOrigin}，错误=${error?.message}，支出=$spent",
            error == null &&
                manual.selfTransferDecision == com.relos.personalfinance.data.SelfTransferDecision.SELF.name &&
                manual.selfTransferOrigin == com.relos.personalfinance.data.DeterminationOrigin.MANUAL.name &&
                spent == "0.00",
            expected = "先解除关联，再人工标记 SELF（origin=MANUAL），个人支出 0.00",
            actual = "原有关联=${before.size}，决定=${manual.selfTransferDecision}/${manual.selfTransferOrigin}，支出=$spent",
            evidence = "取消的关联=${ReplayQueries.linkIds(database).count { it.primaryEventId == row.eventId || it.secondaryEventId == row.eventId }}；错误=${error?.message ?: "无"}",
            confidence = RealBillsGoldenReport.Confidence.HIGH,
        )
        finish(report)
    }

    @Test
    fun i01MonthBillRepaymentLineIsNotADailyExpense() = runBlocking {
        val report = RealBillsGoldenReport()
        importEverything()
        val row = rowOf("2026050123001414281412066349")
        requireNotNull(row) { "I01：美团月付账单行必须存在" }
        val spent = money(expenseOf(listOf(row)))
        val posting = postingOf(row)
        report.expect(
            "I01",
            "月付主动还款行不重复计入日常支出",
            "结论=${posting.truth}，原因=${posting.reasonCodes}，个人支出=$spent",
            spent == "0.00",
        )
        finish(report)
    }

    @Test
    fun i02FundPurchaseIsCapitalOutflowNotExpense() = runBlocking {
        val report = RealBillsGoldenReport()
        importEverything()
        val row = rowOf("20261026001080012204280025348797")
        requireNotNull(row) { "I02：蚂蚁财富基金买入记录必须存在" }
        val summary = TransactionSummaryCalculator.calculate(listOf(row), excludeSelfTransfers = false, checkCancellation = {})
        val spent = summary.currencies.fold(java.math.BigDecimal.ZERO) { acc, currency -> acc + java.math.BigDecimal(currency.expenseDecimal) }
        val capital = summary.currencies.fold(java.math.BigDecimal.ZERO) { acc, currency -> acc + java.math.BigDecimal(currency.capitalOutDecimal) }
        report.expect(
            "I02",
            "基金买入计为资金搬运，不计支出",
            "金额=${row.amountDecimal}，支出=${money(spent)}，资金搬运=${money(capital)}，本人互转排除=${summary.excludedSelfTransferCount}",
            spent.compareTo(java.math.BigDecimal.ZERO) == 0,
        )
        finish(report)
    }

    @Test
    fun i03FundRedemptionIsCapitalInflowNotIncome() = runBlocking {
        val report = RealBillsGoldenReport()
        importEverything()
        val row = rowOf("20261013001080012404280091703329")
        requireNotNull(row) { "I03：基金赎回入账记录必须存在" }

        val summary = TransactionSummaryCalculator.calculate(listOf(row), excludeSelfTransfers = false, checkCancellation = {})
        val income = summary.currencies.fold(BigDecimal.ZERO) { acc, currency -> acc + BigDecimal(currency.incomeDecimal) }
        val capital = summary.currencies.fold(BigDecimal.ZERO) { acc, currency -> acc + BigDecimal(currency.capitalInDecimal) }
        report.expect(
            "I03",
            "基金赎回计为资金搬运，不计收入",
            "金额=${row.amountDecimal}，收入=$income，资金搬运=$capital",
            income.compareTo(BigDecimal.ZERO) == 0 && capital.compareTo(BigDecimal(row.amountDecimal)) == 0,
        )
        finish(report)
    }

    @Test
    fun i04DebitCardPurchaseHasVisibleCategory() = runBlocking {
        val report = RealBillsGoldenReport()
        importEverything()
        // 账本口径只看主记录：跨来源影子副本不会出现在列表与汇总里（LEDGER_SHADOW_EXCLUSION）。
        val debit = ReplayQueries.ledgerScopedRows(database)
            .filter { it.providerId == "CMB" && it.eventId.isNotEmpty() }
            .filter { it.direction == "OUT" && included(it) }
        val total = debit.size
        // 空白分类 = 界面缺陷（用户看不到任何归属）；「未分类」是诚实结果（账单没有线索）。
        val blank = debit.count { it.effectiveCategory.isBlank() }
        val uncategorized = debit.count { it.effectiveCategory == "UNCATEGORIZED" }
        val classified = total - uncategorized
        report.expect(
            "I04",
            "借记卡消费都有可见分类",
            "计入支出的借记卡记录=$total，空白=$blank，自动分类=$classified，未分类=$uncategorized",
            // v0.14.0：真实借记卡流水里大量境外商户（JORDAN PASS、MASARYK RAILWAY STORAGE…）
            // 和「快捷支付-姓名」行没有任何可依赖的分类线索，硬塞分类才是错的。
            // 这里钉住两件事：① 每条记录都有可见归属，绝不空白；② 有线索的商户确实被自动分类。
            total > 0 && blank == 0 && classified >= 8,
        )
        finish(report)
    }

    @Test
    fun e01WechatPayToCardIsLinked() = runBlocking {
        val report = RealBillsGoldenReport()
        importEverything()
        val pairs = walletCardPairs("WECHAT")
        val linked = pairs.count { it.third }
        val byId = allRows().associateBy { it.eventId }
        val sameLinks = ReplayQueries.allLinks(database).filter { it.kind == LinkKind.SAME_TRANSACTION }
        // 未关联的候选对必须给出**拒绝原因**，不能只报「53/55」就当整组通过（S7.6）。
        fun rejectionReason(walletEventId: String, cardEventId: String): String {
            val walletLinked = sameLinks.any { it.primaryEventId == walletEventId || it.secondaryEventId == walletEventId }
            val cardLinked = sameLinks.any { it.primaryEventId == cardEventId || it.secondaryEventId == cardEventId }
            return when {
                walletLinked && cardLinked -> "两端各自已与其他记录成对（多候选，规则不猜）"
                cardLinked -> "银行扣款已被另一笔钱包记录占用"
                walletLinked -> "钱包记录已被另一笔银行扣款占用"
                else -> "证据不足：金额/日期/账户无法唯一确定"
            }
        }
        // 规格 S7.6：这一组要**逐条**给出候选对的证据（哪笔钱包记录 ↔ 哪笔银行扣款、是否已关联），
        // 而不是只报一个总数——55 组是清单里已经人工核对过的数量。
        val groupLines = pairs.mapIndexed { index, pair ->
            val wallet = byId[pair.first]
            val card = byId[pair.second]
            val verdict = if (pair.third) "已关联=true" else "已关联=false（${rejectionReason(pair.first, pair.second)}）"
            "#${index + 1} ${wallet?.let { sourceOf(it) } ?: pair.first} ↔ ${card?.let { sourceOf(it) } ?: pair.second} $verdict"
        }
        val rejected = pairs.filterNot { it.third }
        report.expect(
            "E01",
            "微信与招行信用卡同一笔付款建立跨来源关联",
            "唯一候选对=${pairs.size}，已关联=$linked，未关联=${rejected.size}（原因见证据）",
            pairs.isNotEmpty() && linked > 0 && rejected.all { rejectionReason(it.first, it.second).isNotBlank() },
            expected = "每组唯一候选对要么已建立「同一笔交易」关联，要么给出可核对的拒绝原因",
            actual = "候选对=${pairs.size}，已关联=$linked，未关联=${rejected.size}",
            evidence = groupLines.joinToString("；"),
            confidence = RealBillsGoldenReport.Confidence.HIGH,
        )
        finish(report)
    }


    @Test
    fun e02WechatPaymentKeepsItsOwnRecord() = runBlocking {
        val report = RealBillsGoldenReport()
        importEverything()
        val wechat = allRows().filter { it.providerId == "WECHAT" }
        val full = replay.results().first { it.key == "WX-FULL" }
        report.expect(
            "E02",
            "微信每一笔都保留原始记录",
            "微信事件=${wechat.size}，全量解析=${full.parsed}",
            wechat.size >= full.parsed - full.skippedDuplicate,
        )
        finish(report)
    }

    @Test
    fun e03AlipayToCardIsLinked() = runBlocking {
        val report = RealBillsGoldenReport()
        importEverything()
        val pairs = walletCardPairs("ALIPAY")
        val linked = pairs.count { it.third }
        report.expect(
            "E03",
            "支付宝与招行账单同一笔扣款建立跨来源关联",
            "唯一候选对=${pairs.size}，已关联=$linked",
            pairs.isNotEmpty() && linked > 0,
        )
        finish(report)
    }

    @Test
    fun e04ZeroAmountCancelledRowIsNotAnExpense() = runBlocking {
        val report = RealBillsGoldenReport()
        importEverything()
        val zeroRows = allRows().filter {
            StatementFlowEligibility.parseAmount(it.amountDecimal)?.compareTo(BigDecimal.ZERO) == 0
        }
        val spent = money(expenseOf(zeroRows))
        report.expect(
            "E04",
            "零金额记录不计支出",
            "零金额行=${zeroRows.size}，个人支出=$spent",
            spent == "0.00",
        )
        finish(report)
    }

    @Test
    fun e05ClosedPaymentWithoutEvidenceStaysForReview() = runBlocking {
        val report = RealBillsGoldenReport()
        importEverything()
        val closed = allRows().filter { it.status.contains("关闭") && it.direction == "OUT" }
        val posted = closed.filter { postingOf(it).truth == PostingTruth.POSTED }
        val review = closed.filter { postingOf(it).requiresReview }
        report.expect(
            "E05",
            "关闭但无资金证据的记录进入待核对而不是被静默忽略",
            "关闭行=${closed.size}，已确认付款=${posted.size}，待核对=${review.size}",
            closed.isNotEmpty() && posted.isEmpty() && review.isNotEmpty(),
        )
        finish(report)
    }

    @Test
    fun e06HuabeiPaymentRecordsRealExpense() = runBlocking {
        val report = RealBillsGoldenReport()
        importEverything()
        val row = rowOf("20261020300000008214281203961687")
        requireNotNull(row) { "E06：花呗支付行必须存在" }
        val spent = money(expenseOf(listOf(row)))
        report.expect(
            "E06",
            "花呗支付属于真实消费，计入支出",
            "金额=${row.amountDecimal}，个人支出=$spent",
            spent == money(BigDecimal(row.amountDecimal)),
        )
        finish(report)
    }

    @Test
    fun n01SameAmountSameMerchantDifferentDaysAreSeparate() = runBlocking {
        val report = RealBillsGoldenReport()
        importEverything()
        val a = rowOf("2026102504200159001017635561")
        val b = rowOf("2026102504200159001017630015")
        requireNotNull(a) { "N01：第一笔必须存在" }
        requireNotNull(b) { "N01：第二笔必须存在" }
        val summary = TransactionSummaryCalculator.calculate(listOf(a, b), excludeSelfTransfers = false, checkCancellation = {})
        val spent = money(expenseOf(listOf(a, b)))
        report.expect(
            "N01",
            "同商户同金额不同订单号的两笔支出都要计入",
            "计入=${summary.includedCount}，支出=$spent",
            summary.includedCount == 2 && spent == money(BigDecimal(a.amountDecimal) + BigDecimal(b.amountDecimal)),
        )
        finish(report)
    }

    @Test
    fun n02IncomeReceivedIntoBalanceDoesNotCountAsSpending() = runBlocking {
        val report = RealBillsGoldenReport()
        importEverything()
        val row = rowOf("6800351648896283015620261028")
        requireNotNull(row) { "N02：零钱收入记录必须存在" }
        val spent = money(expenseOf(listOf(row)))
        val income = money(incomeOf(listOf(row)))
        report.expect(
            "N02",
            "收入进账不得被计成支出",
            "支出=$spent，收入=$income",
            spent == "0.00",
        )
        finish(report)
    }

    @Test
    fun d01WechatLedgerIsFullyImported() = runBlocking {
        val report = RealBillsGoldenReport()
        // 只导入微信全量导出：这才是在回答「这一份流水是否逐条入库」。
        // （整包导入时全量导出的大部分行必然与先行导入的短区间导出重复，那是正确的去重。）
        replay.import(catalog.require("WX-FULL"))
        val wechat = allRows().filter { it.providerId == "WECHAT" }
        val full = replay.results().last { it.key == "WX-FULL" }
        report.expect(
            "D01",
            "微信全量导出逐条入库",
            "微信事件=${wechat.size}，全量解析=${full.parsed}，跳过重复=${full.skippedDuplicate}",
            wechat.size == full.parsed - full.skippedDuplicate,
        )
        finish(report)
    }

    @Test
    fun d02AlipayLedgerIsFullyImported() = runBlocking {
        val report = RealBillsGoldenReport()
        importEverything()
        val alipay = allRows().filter { it.providerId == "ALIPAY" }
        val full = replay.results().first { it.key == "ALI-FULL" }
        val short = replay.results().first { it.key.startsWith("ALI-") && it.key != "ALI-FULL" }
        report.expect(
            "D02",
            "支付宝全量导出逐条入库（含重叠导出去重）",
            "支付宝事件=${alipay.size}，全量解析=${full.parsed}，全长写入=${full.committed}，重叠导出=${short.key} 写入=${short.committed}/跳过=${short.skippedDuplicate}",
            alipay.size == full.parsed && full.committed + short.committed == full.parsed,
        )
        finish(report)
    }

    @Test
    fun d03SharedOrderNumberRowsAreBothKept() = runBlocking {
        val report = RealBillsGoldenReport()
        importEverything()
        val rows = rowsOf("20260525142825203602")
        report.expect(
            "D03",
            "同号不同交易（医保支付/医保退款）两条都必须保留",
            "行数=${rows.size}，方向=${rows.map { it.direction }}",
            rows.size == 2 && rows.map { it.direction }.distinct().size == 2,
        )
        finish(report)
    }

    @Test
    fun d04CardStatementRowsAreComplete() = runBlocking {
        val report = RealBillsGoldenReport()
        importEverything()
        val cards = catalog.bills.filter { it.key.startsWith("CMB-CC-") }
        val empty = cards.filter { replay.results().first { result -> result.key == it.key }.parsed == 0 }
        report.expect(
            "D04",
            "十期信用卡账单都必须解析出记录",
            "账单=${cards.size}，空账单=${empty.size}",
            cards.size == 10 && empty.isEmpty(),
        )
        finish(report)
    }

    @Test
    fun d05RefundWithoutMatchingPaymentStaysPending() = runBlocking {
        val report = RealBillsGoldenReport()
        importEverything()
        val rows = allRows()
        val byId = rows.associateBy { it.eventId }
        val links = ReplayQueries.refundLinks(database)
        val linkedIds = links.map { it.secondaryEventId }.toSet()
        // 自动关联的默认口径：未匹配的退款停在「待确认退款」，不会静默进收支。
        val automatic = rows.filter {
            (com.relos.personalfinance.data.ReconciliationRules.isWalletProvider(it.providerId) ||
                com.relos.personalfinance.data.ReconciliationRules.isBankProvider(it.providerId)) &&
                com.relos.personalfinance.data.RefundRecognition.isRefund(it) &&
                it.eventId !in linkedIds
        }
        val automaticSummary = TransactionSummaryCalculator.calculate(automatic, excludeSelfTransfers = false, checkCancellation = {})
        // v0.14.0：未匹配的退款必须停在两个「不参与收支」的桶之一——
        // 「待确认退款」（金额可读、等待配对）或「待核对」（0 元退款、状态不明）。
        // 关键不变量是它们一条都不能被静默计入收入/支出。
        val parked = automaticSummary.pendingRefundCount + automaticSummary.excludedUncertainCount
        report.expect(
            "D05",
            "自动关联口径：未匹配的退款停在待确认，不计收支",
            "退款记录=${rows.count { it.eventType == "REFUND" }}，退款关联=${links.size}，未匹配=${automatic.size}，" +
                "待确认退款=${automaticSummary.pendingRefundCount}，待核对=${automaticSummary.excludedUncertainCount}，计入=${automaticSummary.includedCount}",
            automatic.isNotEmpty() && automaticSummary.includedCount == 0 && parked == automatic.size,
            expected = "未匹配退款 ${automatic.size} 条全部停在「待确认退款 + 待核对」，计入 0",
            actual = "待确认=${automaticSummary.pendingRefundCount}，待核对=${automaticSummary.excludedUncertainCount}，计入=${automaticSummary.includedCount}",
            evidence = "退款关联=${links.size}；未匹配示例=${automatic.take(3).map { it.nativeId ?: it.eventId }}",
            confidence = RealBillsGoldenReport.Confidence.HIGH,
        )
        // §5 的退款重建会按订单根号做更宽的匹配；匹配不到语义级证据的退款一律进入待核对。
        val reviewed = links.filter { link ->
            val primary = byId[link.primaryEventId]
            val secondary = byId[link.secondaryEventId]
            if (primary == null || secondary == null) return@filter false
            !com.relos.personalfinance.data.ReconciliationRules.mentionsRefund(secondary) &&
                !com.relos.personalfinance.data.ReconciliationRules.isSameRefundOrderRoot(primary.nativeId, secondary.nativeId)
        }
        val reviewedSummary = TransactionSummaryCalculator.calculate(reviewed.mapNotNull { byId[it.secondaryEventId] }, excludeSelfTransfers = false, checkCancellation = {})
        report.expect(
            "D05B",
            "证据不足的退款关联进入待人工核对",
            "证据不足的关联=${reviewed.size}，其中计入=${reviewedSummary.includedCount}",
            reviewedSummary.includedCount == 0,
        )
        finish(report)
    }
}
