package com.relos.personalfinance.data

import com.relos.personalfinance.data.ledger.PostingTruth
import java.math.BigDecimal

/**
 * v0.13.33：一条决定是**谁**写下的。
 *
 * 账单原文、资金实际发生、用户决定、账户之间的关系、统计显示是五个不同层级的事实；
 * 历史重算必须知道每个决定的来源，才能决定「哪些可以按当前规则重算，哪些只能先给人看」：
 *
 * - [MANUAL]：用户在界面上亲手确认 / 新建（优先级最高，自动流程绝不覆盖）；
 * - [AUTO]：当前版本的规则算出来的（可以在预览后按新规则重算）；
 * - [LEGACY_UNKNOWN]：升级前的旧数据，无法证明是用户亲手点的还是旧规则算的
 *   （默认保护：只出现在预览里等人勾选，绝不自动改）。
 */
enum class DeterminationOrigin {
    MANUAL,
    AUTO,
    LEGACY_UNKNOWN,
    ;

    companion object {
        /** 缺省或无法识别的来源一律按 [LEGACY_UNKNOWN] 处理（保守）。 */
        fun fromIdOrLegacy(id: String?): DeterminationOrigin =
            entries.firstOrNull { it.name == id } ?: LEGACY_UNKNOWN

        fun fromIdOrNull(id: String?): DeterminationOrigin? = entries.firstOrNull { it.name == id }
    }
}

/**
 * 资金发生事实（spec §3.3）：这笔账单记录对应的钱**到底有没有真的动**。
 *
 * 与「显示是否无效」「是不是本人互转」「是不是退款」都不同：后三者是显示/分类事实，
 * 前者是资金事实。把 `交易关闭` 直接当成「没花钱」会误伤携程 996（银行确实扣了钱、
 * 后来也退了）；把「有还款字样」直接当成「真的付了」会误伤美团 2596.52（确实没扣）。
 */
data class PostingDecision(
    val truth: PostingTruth,
    val origin: DeterminationOrigin,
    val reasonCodes: Set<String> = emptySet(),
    val evidenceEventIds: List<String> = emptyList(),
    val requiresReview: Boolean = false,
) {
    /** 只有确认为「没有发生」的记录才独占 0 贡献；待核对（UNKNOWN）不能算作已发生。 */
    val isConfirmedNotPosted: Boolean get() = truth == PostingTruth.NOT_POSTED && !requiresReview
}

/**
 * 单条记录相关的**决定快照**：用户（或旧版本）对无效交易 / 本人互转写下的值。
 *
 * 只带幂等的原始值，不带推导结果，因此可以在纯函数测试里逐条构造。
 */
data class DecisionSnapshot(
    val validityDecision: String? = null,
    val validityOrigin: DeterminationOrigin? = null,
    val selfTransferDecision: String? = null,
    val selfTransferOrigin: DeterminationOrigin? = null,
) {
    val isInvalid: Boolean get() = InvalidTransactionRules.isInvalid(validityDecision)
    val isValid: Boolean get() = InvalidTransactionRules.isValid(validityDecision)

    /** 决定是否来自无法证明的历史数据（默认保护：不可自动覆盖）。 */
    val validityHistorical: Boolean
        get() = validityDecision != null && DeterminationOrigin.fromIdOrLegacy(validityOrigin?.name) == DeterminationOrigin.LEGACY_UNKNOWN

    companion object {
        fun of(row: TransactionSummaryRow): DecisionSnapshot = DecisionSnapshot(
            validityDecision = row.validityDecision,
            validityOrigin = DeterminationOrigin.fromIdOrNull(row.validityOrigin),
            selfTransferDecision = row.selfTransferDecision,
            selfTransferOrigin = DeterminationOrigin.fromIdOrNull(row.selfTransferOrigin),
        )

        /**
         * 直接从"决定表行"构造（`event_validity` / `event_transfers` 的投影）。
         * 缺省的来源按 [DeterminationOrigin.LEGACY_UNKNOWN] 处理。
         */
        fun of(
            validity: EventValidityEntity?,
            transfer: EventTransferEntity?,
        ): DecisionSnapshot = DecisionSnapshot(
            validityDecision = validity?.decision,
            validityOrigin = validity?.let { DeterminationOrigin.fromIdOrLegacy(it.origin) },
            selfTransferDecision = transfer?.decision,
            selfTransferOrigin = transfer?.let { DeterminationOrigin.fromIdOrLegacy(it.origin) },
        )
    }
}

/**
 * 跨来源证据快照（spec §3.3 的 [EvidenceSnapshot]）：银行侧或其它来源侧已经证实
 * 「钱真的走了」的证据。
 *
 * 只有**可核实的证据**才允许推翻「交易关闭」：同账户（卡尾号 + 日期 + 方向 + 金额）
 * 的银行扣款、已确认的退款原付款、以及用户自己写下的付款确认。
 */
data class EvidenceSnapshot(
    val bankPostedEventIds: List<String> = emptyList(),
    val refundParentEventIds: List<String> = emptyList(),
    val crossSourceEqualAmountEventIds: List<String> = emptyList(),
    /** 已确认属于「重复来源记录」的事件的规范事件 ID（它们本身不再贡献金额）。 */
    val duplicateSourceCanonicalId: String? = null,
) {
    val hasPostedEvidence: Boolean
        get() = bankPostedEventIds.isNotEmpty() ||
            refundParentEventIds.isNotEmpty() ||
            crossSourceEqualAmountEventIds.isNotEmpty()

    val isDuplicateSource: Boolean get() = duplicateSourceCanonicalId != null

    fun evidenceIds(): List<String> =
        (bankPostedEventIds + refundParentEventIds + crossSourceEqualAmountEventIds + listOfNotNull(duplicateSourceCanonicalId))
            .distinct()

    companion object {
        val EMPTY = EvidenceSnapshot()
    }
}

/**
 * spec §3.3：资金发生事实的统一判定入口（纯函数，无数据库/Android 依赖）。
 *
 * 判定顺序（**顺序本身是契约**，测试逐条钉死）：
 *
 * 1. 用户明确确认「没有发生」（`INVALID` + 来源 MANUAL/AUTO）且没有相反的硬证据
 *    （银行已扣款 / 已匹配到退款的原付款 / 跨来源同额扣款）→ [PostingTruth.NOT_POSTED]；
 * 2. 用户确认「没发生」但存在硬证据 → 冲突，`truth = UNKNOWN` + `requiresReview`，
 *    **绝不**自动覆盖用户决定（美团 `VALID` 历史值就落在这里）；
 * 3. 只有「可能没发生」的文案（`交易关闭`、`取消`…）且没有资金证据、也没有用户确认
 *    → `UNKNOWN` + `requiresReview`（待核对），**不是** NOT_POSTED，更不是 INVALID；
 * 4. 银行侧已扣款 / 退款原付款 / 跨来源同额扣款 → [PostingTruth.POSTED]；
 * 5. `未知` 状态只在招行等**没有状态列的银行流水**上算已入账（[StatementFlowEligibility.CMB_ABSENT_STATUS]）；
 * 6. 账单状态是明确完成措辞 → [PostingTruth.POSTED]；
 * 7. 其余 → `UNKNOWN` + `requiresReview`，交给 [StatementFlowEligibility] 的既有口径决定
 *    它是否计入（例如退款入账、不计收支等），本层不替它下结论。
 *
 * 「中间件」约定：本类**只**回答资金事实，不判断本人互转、不判断退款、不改任何金额。
 */
object PostingFactResolver {
    /** 明确「从未发生」的理由码。 */
    const val USER_CONFIRMED_NOT_POSTED = "USER_CONFIRMED_NOT_POSTED"

    /** 用户决定与资金证据冲突（需要人工核对，不自动覆盖）。 */
    const val CONFLICT_WITH_FUNDING_EVIDENCE = "CONFLICT_WITH_FUNDING_EVIDENCE"

    /** 账单状态写着「关闭/取消」但没有资金证据、也没有用户确认：待核对，不是无效。 */
    const val CLOSED_WITHOUT_FUNDING_EVIDENCE = "CLOSED_WITHOUT_FUNDING_EVIDENCE"

    /** 银行侧已扣款证据。 */
    const val BANK_POSTED_EVIDENCE = "BANK_POSTED_EVIDENCE"

    /** 跨来源同账户同额证据。 */
    const val CROSS_SOURCE_EQUAL_AMOUNT = "CROSS_SOURCE_EQUAL_AMOUNT"

    /** 退款原付款证据（退款只可能发生在已经付款之后）。 */
    const val REFUND_PARENT_EVIDENCE = "REFUND_PARENT_EVIDENCE"

    /** 银行流水没有状态列（`未知`）。 */
    const val BANK_ABSENT_STATUS_POSTED = "BANK_ABSENT_STATUS_POSTED"

    /** 状态明确完成。 */
    const val COMPLETED_STATUS_POSTED = "COMPLETED_STATUS_POSTED"

    /** 判定不出资金事实（交给上层既有口径）。 */
    const val UNRESOLVED_FUNDING_FACT = "UNRESOLVED_FUNDING_FACT"

    /** 旧数据里的「有效」：**不**等于「已发生」（`VALID` 只否认无效）。 */
    const val LEGACY_VALID_NOT_EVIDENCE = "LEGACY_VALID_NOT_EVIDENCE"

    fun resolve(
        raw: TransactionSummaryRow,
        decisions: DecisionSnapshot = DecisionSnapshot.of(raw),
        evidence: EvidenceSnapshot = EvidenceSnapshot.EMPTY,
    ): PostingDecision {
        val evidenceIds = evidence.evidenceIds()

        // 1/2. 用户确认「没有发生」：没有相反证据才能直接生效。
        if (decisions.isInvalid) {
            if (evidence.hasPostedEvidence) {
                return PostingDecision(
                    truth = PostingTruth.UNKNOWN,
                    origin = decisions.validityOrigin ?: DeterminationOrigin.MANUAL,
                    reasonCodes = setOf(CONFLICT_WITH_FUNDING_EVIDENCE),
                    evidenceEventIds = evidenceIds,
                    requiresReview = true,
                )
            }
            return PostingDecision(
                truth = PostingTruth.NOT_POSTED,
                origin = decisions.validityOrigin ?: DeterminationOrigin.MANUAL,
                reasonCodes = setOf(USER_CONFIRMED_NOT_POSTED),
            )
        }

        // 3. 「可能没发生」的文案 + 完全没有资金证据 + 没有用户写下任何确认 → 待核对。
        //    注意：`VALID` 不是资金证据，它只否认「无效」，所以美团那种
        //    「交易关闭 + 历史 VALID」仍然落在这里，由预览标成冲突等人决定。
        if (looksCancelled(raw.status) && !evidence.hasPostedEvidence) {
            val reasons = linkedSetOf(CLOSED_WITHOUT_FUNDING_EVIDENCE)
            if (decisions.isValid) reasons += LEGACY_VALID_NOT_EVIDENCE
            return PostingDecision(
                truth = PostingTruth.UNKNOWN,
                origin = DeterminationOrigin.LEGACY_UNKNOWN,
                reasonCodes = reasons,
                requiresReview = true,
            )
        }

        // 4. 硬证据：银行已扣款 / 退款原付款 / 跨来源同额扣款。
        if (evidence.hasPostedEvidence) {
            val reasons = linkedSetOf<String>()
            if (evidence.bankPostedEventIds.isNotEmpty()) reasons += BANK_POSTED_EVIDENCE
            if (evidence.refundParentEventIds.isNotEmpty()) reasons += REFUND_PARENT_EVIDENCE
            if (evidence.crossSourceEqualAmountEventIds.isNotEmpty()) reasons += CROSS_SOURCE_EQUAL_AMOUNT
            return PostingDecision(
                truth = PostingTruth.POSTED,
                origin = DeterminationOrigin.AUTO,
                reasonCodes = reasons,
                evidenceEventIds = evidenceIds,
            )
        }

        // 5. 银行流水的「未知」不是「没成交」。
        if (statementFlowAmount(raw) != null) {
            if (raw.status.trim() == StatementFlowEligibility.CMB_ABSENT_STATUS) {
                return PostingDecision(
                    truth = PostingTruth.POSTED,
                    origin = DeterminationOrigin.AUTO,
                    reasonCodes = setOf(BANK_ABSENT_STATUS_POSTED),
                )
            }
            // 6. 明确完成。
            if (StatementFlowEligibility.isExplicitlyCompleted(raw.status)) {
                return PostingDecision(
                    truth = PostingTruth.POSTED,
                    origin = DeterminationOrigin.AUTO,
                    reasonCodes = setOf(COMPLETED_STATUS_POSTED),
                )
            }
        }

        // 7. 交给上层既有口径（退款入账、不计收支、本金划转…）。
        return PostingDecision(
            truth = PostingTruth.UNKNOWN,
            origin = DeterminationOrigin.AUTO,
            reasonCodes = setOf(UNRESOLVED_FUNDING_FACT),
            requiresReview = false,
        )
    }

    /**
     * 这条记录是否写着「可能没发生」。
     *
     * 只认状态字段本身（账单原文），不看商户/商品/分类——否则「美团月付还款 + 交易关闭」
     * 这种**确实扣了钱**的记录会被误判，这正是旧版的 bug。
     */
    fun looksCancelled(status: String): Boolean = InvalidTransactionRules.isNotCompletedStatus(status)

    private fun statementFlowAmount(row: TransactionSummaryRow): BigDecimal? =
        StatementFlowEligibility.evaluate(row)?.amount
}
