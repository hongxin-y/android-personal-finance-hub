package com.relos.personalfinance.data.reanalysis

import java.math.BigDecimal

/**
 * 「重新分析历史账单」（规格 §5）。
 *
 * 为什么需要它：已有的「立即检查并补全」只做补说明、修年份、修未知方向，**不是**重算；
 * 而 `LedgerV2BackfillScanner.preview()` 只统计账户覆盖线索，也不是逐笔「旧决定 → 新版建议」。
 * 于是历史里过去被旧规则判错的记录（例如把美团 ¥2,596.52 取消单当成本人互转、
 * 或把招商银行 ¥2,581.52 真实扣款标成本人互转）没有任何**可预览、可回滚**的修复路径。
 *
 * 数据安全红线（与规格一致）：不卸载、不清库、不重导、不破坏性迁移、不批量删除
 * `normalized_events` / `event_links`、不静默改写手动决定。这条链路上的一切都必须是
 * **只读预览 → 用户逐项勾选 → 备份成功后才提交**。
 */

/** 本次重算要跑哪些模块；默认全量只读扫描。 */
enum class ReanalysisModule(val label: String) {
    SOURCE_REPARSE("重新解析来源文件"),
    DATE_DIRECTION_METADATA("日期 / 方向 / 说明元数据"),
    POSTING_TRUTH("资金是否真实发生"),
    INVALIDITY_RULE("无效交易规则"),
    SELF_TRANSFER_RULE("本人互转规则"),
    REFUND_RECONCILIATION("退款关联"),
    CROSS_SOURCE_RECONCILIATION("跨来源（钱包 ↔ 银行）关联"),
    DUPLICATE_SOURCE_SCAN("重复来源扫描"),
    CATEGORY_STATISTICS("分类统计投影"),
    ;

    companion object {
        /** 默认全集：用户不做选择时就是「全量只读扫描」。 */
        val ALL: Set<ReanalysisModule> = entries.toSet()

        /**
         * 规格 §5.4-4：这些模块还没有接进历史重算。
         *
         * 它们必须在预览里以 `NOT_IMPLEMENTED` 明确报告，**不能**显示「扫描成功」
         * 而实际什么都没做。退款 / 跨来源重建目前走对账页的 `rebuildRefundLinks()` /
         * `rebuildSameTransactionLinks()`；分类统计是投影，不产生需要修复的决定。
         */
        val NOT_IMPLEMENTED: Set<ReanalysisModule> = setOf(
            REFUND_RECONCILIATION,
            CROSS_SOURCE_RECONCILIATION,
            CATEGORY_STATISTICS,
        )
    }
}

/** 扫描范围。空集合 = 全部来源。 */
data class ReanalysisRequest(
    val providers: Set<String> = emptySet(),
    val dateStart: String? = null,
    val dateEnd: String? = null,
    val modules: Set<ReanalysisModule> = ReanalysisModule.ALL,
    val policyVersion: String = ReanalysisPolicy.POLICY_VERSION,
    /** 默认 true：被保护的手动决定也列成「建议」，只是不允许自动应用。 */
    val includeProtectedAsSuggestions: Boolean = true,
)

/**
 * 候选分层（规格 §5.4）。
 *
 * 关键点：**人工覆盖过的东西只列建议，不自动应用**；`BLOCKED` 表示连建议都不给
 * （例如来源文件缺失、哈希不符 —— 不能猜）。
 */
enum class ReanalysisTier(val label: String) {
    SAFE_AUTOMATIC("可安全应用"),
    REVIEW_REQUIRED("需要你确认"),
    BLOCKED("无法自动修复"),
    NO_CHANGE("无需修改"),
}

/** 一笔拟改动的完整描述；`before` / `after` 都是脱敏 JSON 片段，供界面展示与审计。 */
data class ReanalysisChange(
    val changeId: String,
    val eventIds: List<String>,
    val changeKind: String,
    val beforeJson: String,
    val proposedAfterJson: String,
    val reasonCodes: List<String> = emptyList(),
    val evidenceIds: List<String> = emptyList(),
    /** `AUTO` / `MANUAL` / `LEGACY_UNKNOWN`：这条旧决定当初是谁写的。 */
    val origin: String,
    /** 与资金证据或用户当前决定冲突；必须人工确认。 */
    val conflict: Boolean = false,
    val requiresHumanApproval: Boolean = false,
    val tier: ReanalysisTier = ReanalysisTier.REVIEW_REQUIRED,
    val estimatedPersonalExpenseDeltaMinor: Long = 0,
    val estimatedCashFlowDeltaMinor: Long = 0,
)

/** 前后同口径金额（推演值：确认时还会按当时的库重新计算）。 */
data class ReanalysisSummary(
    val personalExpenseDecimal: String = "0.00",
    val cashFlowDecimal: String = "0.00",
    val incomeDecimal: String = "0.00",
    val refundMinor: Long = 0,
) {
    companion object {
        val EMPTY = ReanalysisSummary()
    }
}

/** 预览清单。`planId` 由扫描范围 + 策略版本 + 库指纹稳定派生，同一库重复扫描得到同一个 id。 */
data class ReanalysisPlan(
    val planId: String,
    /** 生成计划时的库状态指纹：应用前必须与当前指纹一致，否则判定为过期计划。 */
    val sourceDbRevision: String,
    val policyVersion: String,
    val createdAtMs: Long,
    val changes: List<ReanalysisChange>,
    val summaryBefore: ReanalysisSummary = ReanalysisSummary.EMPTY,
    val summaryAfterPreview: ReanalysisSummary = ReanalysisSummary.EMPTY,
    /** 扫描覆盖情况（文件数 / 交易数 / 跳过数），界面上要能说明「有没有漏看」。 */
    val scannedEvents: Int = 0,
    val scannedDocuments: Int = 0,
    val skippedSources: Int = 0,
    val errors: List<String> = emptyList(),
) {
    val safeAutomatic: List<ReanalysisChange> get() = changes.filter { it.tier == ReanalysisTier.SAFE_AUTOMATIC }
    val needsReview: List<ReanalysisChange> get() = changes.filter { it.tier == ReanalysisTier.REVIEW_REQUIRED }
    val blocked: List<ReanalysisChange> get() = changes.filter { it.tier == ReanalysisTier.BLOCKED }
    val noChange: List<ReanalysisChange> get() = changes.filter { it.tier == ReanalysisTier.NO_CHANGE }
    val applicable: List<ReanalysisChange> get() = changes.filter { it.tier != ReanalysisTier.NO_CHANGE && it.tier != ReanalysisTier.BLOCKED }
}

/** 一次应用（或回滚）的结果。 */
data class ReanalysisResult(
    val operationId: String,
    val applied: Int = 0,
    val skipped: Int = 0,
    val conflicts: Int = 0,
    val beforeSnapshotHash: String = "",
    val afterSnapshotHash: String = "",
    /** 备份文件的可读路径（应用内目录）；空串表示没有备份（例如只读预览）。 */
    val backupUri: String = "",
    val message: String = "",
) {
    companion object {
        /** 只读预览结果：不写库、不备份。 */
        fun preview(plan: ReanalysisPlan) = ReanalysisResult(
            operationId = "",
            skipped = plan.changes.size,
            beforeSnapshotHash = plan.sourceDbRevision,
            afterSnapshotHash = plan.sourceDbRevision,
            message = "只读预览：没有修改任何数据。",
        )
    }
}

/** 回滚结果。 */
data class RestoreResult(
    val operationId: String,
    val restored: Int = 0,
    val skipped: Int = 0,
    val conflicts: Int = 0,
    val message: String = "",
)

/**
 * 应用前的保护/冲突异常。
 *
 * 这些异常都代表「不能继续」，不是 bug：过期计划、冲突、需要人工确认的项没有被批准、
 * 备份失败。界面据此提示用户重新扫描或重新选择，而不是把异常当成崩溃。
 */
class ReanalysisException(message: String, val reasonCode: String) : IllegalStateException(message)

/** 策略版本：改动判定逻辑时必须升级，旧计划因此会被判定为过期。 */
object ReanalysisPolicy {
    const val POLICY_VERSION: String = "reanalysis-1"
    /** 扫描分页大小：一次读多少事件（keyset 稳定排序，不会漏扫）。 */
    const val SCAN_PAGE_SIZE: Int = 500
    /** 每批提交的变更数；批与批之间有可恢复的 checkpoint。 */
    const val APPLY_BATCH_SIZE: Int = 100
    /** 汇总前的最大受保护决定数（仅用于提示，不截断扫描）。 */
    const val MAX_REPORTED_CONFLICTS: Int = 200
}

/** 元单位 ↔ 十进制字符串（只做精确整数运算，绝不经过 Double）。 */
internal fun minorToDecimal(minor: Long): String = BigDecimal.valueOf(minor, 2).toPlainString()

/** 十进制文本 → 分。解析失败返回 null（不猜）。 */
internal fun decimalToMinor(text: String): Long? =
    runCatching { BigDecimal(text.trim().replace(",", "")).movePointRight(2).setScale(0, java.math.RoundingMode.HALF_UP).longValueExact() }
        .getOrNull()
