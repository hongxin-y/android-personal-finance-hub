package com.relos.personalfinance.data

import androidx.room.ColumnInfo
import androidx.room.Entity
import androidx.room.Index
import androidx.room.PrimaryKey

enum class ProviderKey(val label: String) {
    CMB("招商银行"),
    ALIPAY("支付宝"),
    WECHAT("微信支付"),
}

enum class DataQuality {
    AUTHORITATIVE_UNRECONCILED,
    SNAPSHOT_ONLY,
    ESTIMATED,
    NEEDS_AUTH,

    /** 无原生订单号且跨文件无法按金额/时间/相邻顺序唯一对齐，或同一订单号出现变体：仅作候选保留。 */
    NEEDS_REVIEW,
}

enum class SyncStatus { QUEUED, RUNNING, COMPLETED, NEEDS_USER_ACTION, FAILED }

/**
 * 导入尝试的持久状态。
 *
 * - [PREPARED]：原始文件已保存、解析完成并给出预览，但**没有**写入任何文档/事件。
 * - [COMPLETED]：用户确认后在一个 Room 事务里写入源文档、原始行与规范化事件。
 * - [FAILED]：准备或确认阶段出错；保留原始文件、尝试记录和中文错误原因。
 * - [CANCELLED]：用户取消；保留尝试记录和原始文件，不写事件。
 */
enum class ImportStatus { PREPARED, COMPLETED, FAILED, CANCELLED }

/** 原始行的解析结论，用于显式报告被跳过的行。 */
enum class RawRowStatus { PARSED, INVALID, DUPLICATE, FOOTER, NON_TRANSACTION }

@Entity(tableName = "providers")
data class ProviderEntity(
    @PrimaryKey val providerId: String,
    val displayName: String,
    val capabilitiesJson: String,
)

@Entity(tableName = "accounts", indices = [Index(value = ["providerId"])])
data class AccountEntity(
    @PrimaryKey val accountId: String,
    val providerId: String,
    val maskedRef: String? = null,
    val currency: String = "CNY",
)

/**
 * 源文档。v2 起唯一性改为 `(providerId, accountId, sha256)`：
 * 同一份文件可以被不同平台/账户分别导入，但同一平台账户不会重复落库。
 */
@Entity(
    tableName = "source_documents",
    indices = [Index(value = ["providerId", "accountId", "sha256"], unique = true)],
)
data class SourceDocumentEntity(
    @PrimaryKey val documentId: String,
    val providerId: String,
    val accountId: String,
    val fileName: String,
    val format: String,
    val sha256: String,
    val localPath: String,
    val importedAtEpochMs: Long,
    val originalRange: String? = null,
    val quality: String = DataQuality.AUTHORITATIVE_UNRECONCILED.name,
)

@Entity(
    tableName = "raw_records",
    indices = [Index(value = ["documentId", "rowIndex", "parserVersion"], unique = true)],
)
data class RawRecordEntity(
    @PrimaryKey val rawId: String,
    val documentId: String,
    val rowIndex: Int,
    val nativeRecordId: String? = null,
    val rawPayload: String,
    /** v2 新增：显式记录该原始行是否生成了事件（PARSED/INVALID/DUPLICATE/FOOTER）。 */
    @ColumnInfo(defaultValue = "'PARSED'")
    val parseStatus: String = RawRowStatus.PARSED.name,
    /** v1 是去空行后的序号，v2 是物理行号。不同口径的证据必须并存。 */
    @ColumnInfo(defaultValue = "1")
    val parserVersion: Int = 2,
)

/** 将原始账单时间文本规范为可用于 SQL B-Tree 索引的 `yyyy-MM-dd`（无法解析时返回空串）。 */
object NormalizedDateIso {
    fun extract(occurredAtText: String): String =
        EventTimeParser.parse(occurredAtText)?.date?.toString().orEmpty()
}

@Entity(
    tableName = "normalized_events",
    indices = [
        Index(value = ["eventFingerprint"], unique = true),
        Index(value = ["providerId", "accountId", "nativeId"]),
        Index(value = ["occurredDateIso", "eventId"]),
        Index(value = ["providerId", "occurredDateIso"]),
    ],
)
data class NormalizedEventEntity(
    @PrimaryKey val eventId: String,
    val providerId: String,
    val accountId: String,
    val nativeId: String? = null,
    val eventFingerprint: String,
    val eventType: String,
    val direction: String,
    val amountDecimal: String,
    val currency: String,
    val occurredAtText: String,
    val status: String,
    val quality: String,
    val rawId: String,
    /** v2 新增：来源文档与原始行号，供 UI 展示可追溯来源。 */
    val documentId: String? = null,
    val sourceRowNumber: Int? = null,
    val importAttemptId: String? = null,
    /**
     * v3 新增：展示用元数据。全部不参与事件身份/指纹/金额口径，
     * 缺失时为空串（不是 null），UI 可直接展示或隐藏。
     */
    @ColumnInfo(defaultValue = "''")
    val merchant: String = "",
    @ColumnInfo(defaultValue = "''")
    val product: String = "",
    @ColumnInfo(defaultValue = "''")
    val note: String = "",
    @ColumnInfo(defaultValue = "''")
    val paymentMethod: String = "",
    @ColumnInfo(defaultValue = "''")
    val transactionType: String = "",
    @ColumnInfo(defaultValue = "''")
    val sourceCategory: String = "",
    /** 本地规则/账单给出的建议分类 ID；用户手动分类单独存放在 `event_categories`。 */
    @ColumnInfo(defaultValue = "'UNCATEGORIZED'")
    val suggestedCategory: String = TransactionCategory.UNCATEGORIZED.name,
    /** BILL / RULE / NONE，见 [CategoryOrigin]。 */
    @ColumnInfo(defaultValue = "'NONE'")
    val categoryOrigin: String = CategoryOrigin.NONE,
    /** 0 = 尚未补齐展示元数据的旧行；1 = 已由当前解析器写入/补齐。 */
    @ColumnInfo(defaultValue = "0")
    val metadataVersion: Int = 0,
    /** v17 新增：规范化日期索引列（`yyyy-MM-dd`，无法识别时为空串），供按月与起止日期区间走索引扫描。 */
    @ColumnInfo(defaultValue = "''")
    val occurredDateIso: String = NormalizedDateIso.extract(occurredAtText),
)

/**
 * 用户手动分类覆盖。
 *
 * 与事件表分离存放，因此：
 * - 自动补齐元数据、重复导入都不会改写用户选择；
 * - 删除这一行即可回到账单/规则建议（[NormalizedEventEntity.suggestedCategory]）。
 *
 * 只有真实存在的事件才允许有覆盖行（由 [com.relos.personalfinance.data.TransactionRepository] 校验）。
 */
@Entity(tableName = "event_categories")
data class EventCategoryEntity(
    @PrimaryKey val eventId: String,
    val categoryId: String,
    val updatedAtEpochMs: Long,
    /** v0.13.33：分类决定的来源（`MANUAL` / `AUTO` / `LEGACY_UNKNOWN`）。 */
    val origin: String = DeterminationOrigin.MANUAL.name,
    /**
     * v0.14（规格 §5.3）：写下这条决定时使用的规则版本；手动决定为空串。
     *
     * 历史重算要能回答「这条是旧规则算的、还是用户自己点的」：只有 `AUTO` 且
     * 规则版本过期的记录才可能被重新计算，`MANUAL` / `LEGACY_UNKNOWN` 一律只列建议。
     */
    val ruleVersion: String = "",
)

/**
 * v4 新增：用户对「本人账户互转」的手动决定。
 *
 * - 没有行 = 未决定（不猜、不排除）；
 * - [decision] 只存 [SelfTransferDecision.name]（`SELF` / `NOT_SELF`）；
 * - 与分类表 `event_categories` **完全独立**：标记/取消标记都不改用途分类，
 *   改分类也不改标记；
 * - 删除这一行（[com.relos.personalfinance.data.TransactionRepository.setSelfTransfer] 传 null）
 *   即回到未决定，提示规则可以再次生效。
 *
 * 只有真实存在的事件才允许有这一行（由仓库校验），避免指向幽灵事件的决定。
 */
@Entity(tableName = "event_transfers")
data class EventTransferEntity(
    @PrimaryKey val eventId: String,
    val decision: String,
    val updatedAtEpochMs: Long,
    /** v0.13.33：决定来源，见 [EventValidityEntity.origin]。 */
    val origin: String = DeterminationOrigin.LEGACY_UNKNOWN.name,
    /** v0.14（规格 §5.3）：写下这条决定时的规则版本；手动决定为空串。 */
    val ruleVersion: String = "",
)

/**
 * v0.13.4 新增：用户对「无效交易」的手动决定（账单里没有成交、也没有匹配到退款的记录）。
 *
 * - 没有行 = 没有决定；系统只会在用户点「一键识别无效交易」时写入 `INVALID`；
 * - [decision] 只存 [InvalidTransactionDecision.name]（`INVALID` / `VALID`）；
 * - `VALID` 是显式否定：即使状态是「交易关闭」也照常计入收支，并且不会被下一次
 *   一键识别重新标成无效（用户判断永远优先于规则）；
 * - 与 `event_categories` / `event_transfers` 完全独立：标无效不改分类、不改互转标记，
 *   取消无效也不会删除任何原始记录；
 * - [reason] 只用于给用户看「为什么这条被判为无效」，不参与任何计算。
 *
 * 只有真实存在的事件才允许有这一行（由仓库校验）。
 */
@Entity(tableName = "event_validity")
data class EventValidityEntity(
    @PrimaryKey val eventId: String,
    val decision: String,
    val reason: String = "",
    val updatedAtEpochMs: Long,
    /**
     * v0.13.33：这条决定的来源（[DeterminationOrigin.name]）。
     *
     * 历史升级前写入的值无法证明是用户亲手点的还是旧版一键识别写下的，因此迁移时
     * 一律标成 `LEGACY_UNKNOWN`（默认保护，历史重算不得自动覆盖）；新写入由仓库显式给出。
     */
    val origin: String = DeterminationOrigin.LEGACY_UNKNOWN.name,
    /** v0.14（规格 §5.3）：写下这条决定时的规则版本；手动决定为空串。 */
    val ruleVersion: String = "",
)

/**
 * v0.15：用户在列表里「隐藏此交易」的状态（规格「列表可见性」）。
 *
 * 这是一个**纯展示**决定，与交易本身的事实完全解耦：
 *
 * - 不改 `normalized_events` 的任何字段（金额、方向、状态、商户、单号都不动）；
 * - 不改 `event_validity`（有效性）、`event_transfers`（本人互转）、
 *   `event_categories`（分类）、`event_links`（退款 / 跨来源关联）；
 * - 不进入任何统计口径：收支汇总、分类统计、退款净额、历史重算都按隐藏前的数据计算，
 *   否则「隐藏一条记录」就会悄悄改变账本金额；
 * - 因此它只影响「账单列表显示哪些行」，可以用筛选随时找回。
 *
 * 为什么单独一张表而不是给 `normalized_events` 加列：隐藏是纯展示状态，混进事件行会让
 * 「重新导入 / 重算」有可能把它当业务字段覆盖掉；单独存一份，导入与重算都不碰它。
 *
 * 稳定性（规格第 8 条）：`eventId` 在「删掉来源文档再重新导入」时会重新生成，单号不会变，
 * 因此可见性判定同时认 `eventId` 与 [EventDisplayFlagEntity.nativeKey]（`providerId|nativeId`）。
 */
@Entity(
    tableName = "event_display_flags",
    indices = [Index(value = ["hidden"]), Index(value = ["nativeKey"])],
)
data class EventDisplayFlagEntity(
    @PrimaryKey val eventId: String,
    /** `true` = 用户隐藏了这一行；`false` 行不会写入（删除即恢复显示）。 */
    val hidden: Boolean = true,
    /** 隐藏时间（毫秒），用于「只看隐藏」时按最近隐藏排序与撤销提示。 */
    val hiddenAtEpochMs: Long = 0L,
    /** 决定来源；目前只有人工（[DeterminationOrigin.MANUAL]），保留字段便于以后加规则。 */
    val origin: String = DeterminationOrigin.MANUAL.name,
    /**
     * 业务身份 `providerId|nativeId`；没有单号时为空串（此时只能靠 `eventId` 命中）。
     *
     * 重新导入时事件 id 会变、单号不变，靠它把「隐藏」带到新事件行上。
     */
    val nativeKey: String = "",
)

/**
 * 用户把一笔订单拆成多个用途/分类的金额项。
 * 原始事件金额永远保留在 normalized_events，拆分项只有在合计精确相等时才参与统计。
 */
@Entity(
    tableName = "event_amount_splits",
    indices = [
        Index(value = ["eventId"]),
        Index(value = ["eventId", "position"], unique = true),
    ],
)
data class EventAmountSplitEntity(
    @PrimaryKey val splitId: String,
    val eventId: String,
    val categoryId: String,
    val amountDecimal: String,
    val note: String = "",
    val position: Int,
    val updatedAtEpochMs: Long,
)

/**
 * 导入尝试审计记录。prepare/confirm/cancel 都会更新这里，因此进程重启后
 * 仍能看到失败原因、文件哈希和已提交数量。
 */
@Entity(
    tableName = "import_attempts",
    indices = [
        Index(value = ["createdAtEpochMs"]),
        Index(value = ["providerId", "accountId"]),
    ],
)
data class ImportAttemptEntity(
    @PrimaryKey val attemptId: String,
    val providerId: String,
    val accountId: String,
    val fileName: String,
    val format: String,
    val sha256: String,
    val localPath: String,
    val status: String,
    val createdAtEpochMs: Long,
    val updatedAtEpochMs: Long,
    val encoding: String? = null,
    val delimiterLabel: String? = null,
    val headerRowIndex: Int? = null,
    val rawRowCount: Int = 0,
    val parsedCount: Int = 0,
    val invalidCount: Int = 0,
    val duplicateInFileCount: Int = 0,
    val duplicateExistingCount: Int = 0,
    val crossFileCandidateCount: Int = 0,
    val committedEventCount: Int = 0,
    val warningsText: String? = null,
    val errorMessage: String? = null,
    val documentId: String? = null,
)

@Entity(tableName = "sync_runs", indices = [Index(value = ["providerId", "accountId"])])
data class SyncRunEntity(
    @PrimaryKey val runId: String,
    val providerId: String,
    val accountId: String,
    val mode: String,
    val status: String,
    val startedAtEpochMs: Long,
    val endedAtEpochMs: Long? = null,
    val lastError: String? = null,
)

@Entity(tableName = "coverage_intervals")
data class CoverageIntervalEntity(
    @PrimaryKey val coverageId: String,
    val providerId: String,
    val accountId: String,
    val dataKind: String,
    val startText: String,
    val endText: String,
    val quality: String,
    val evidenceId: String,
)

@Entity(tableName = "provider_authorizations")
data class ProviderAuthorizationEntity(
    @PrimaryKey val authorizationId: String,
    val providerId: String,
    val accountId: String,
    val method: String,
    val scopes: String,
    val issuedAtEpochMs: Long,
    val expiresAtEpochMs: Long? = null,
    val revokedAtEpochMs: Long? = null,
    val externalSubjectMasked: String? = null,
)

/** 交易列表的联表投影：事件 + 来源文件，供 UI 展示可追溯来源。 */
data class EventWithProvenance(
    val eventId: String,
    val providerId: String,
    val occurredAtText: String,
    val direction: String,
    val amountDecimal: String,
    val currency: String,
    val status: String,
    val eventType: String,
    val quality: String,
    val nativeId: String?,
    val documentId: String?,
    val sourceRowNumber: Int?,
    val fileName: String?,
    val fileSha256: String?,
    val rowParserVersion: Int?,
    // v3 展示元数据：默认值保证既有调用方（旧 UI/演示仓库）不改也能编译。
    val merchant: String = "",
    val product: String = "",
    val note: String = "",
    val paymentMethod: String = "",
    val transactionType: String = "",
    val sourceCategory: String = "",
    val suggestedCategory: String = TransactionCategory.UNCATEGORIZED.name,
    /** 账单/规则建议的来源：BILL / RULE / NONE。 */
    val categoryOrigin: String = CategoryOrigin.NONE,
    val metadataVersion: Int = 0,
    /** 用户手动分类 ID；null 表示没有手动覆盖。 */
    val manualCategory: String? = null,
    /** 实际生效分类：有手动覆盖用手动值，否则用建议分类。 */
    val effectiveCategory: String = TransactionCategory.UNCATEGORIZED.name,
    /** 实际生效分类来源：MANUAL / BILL / RULE / NONE。 */
    val effectiveCategoryOrigin: String = CategoryOrigin.NONE,
    /**
     * v4：用户手动标记的本人互转决定，`SELF` / `NOT_SELF`；null = 未决定。
     *
     * 这是**用户决定**，与 [effectiveCategory] 等用途分类互不影响；
     * 提示理由不落库，见 [SelfTransferRules.suggestion]。
     */
    val selfTransferDecision: String? = null,
    // v0.5 关联展示投影：只读派生字段，不落 normalized_events 表。
    /** 已确认 [LinkKind.SAME_TRANSACTION] 的 primary 才有：银行资金来源的 provider。 */
    val fundingProviderId: String? = null,
    /** 已确认 [LinkKind.SAME_TRANSACTION] 的 primary 才有：被隐藏的银行影子事件 ID。 */
    val fundingEventId: String? = null,
    /** 已确认 [LinkKind.SAME_TRANSACTION] 的 primary 才有：关联 ID（用于详情取消）。 */
    val sameTransactionLinkId: String? = null,
    /** 已确认退款抵扣的原消费才有：累计已抵扣退款金额（精确十进制）。 */
    val refundTotalDecimal: String = "0.00",
    /** 已确认退款抵扣的原消费才有：净支出 = 原支出 − 累计退款；null = 不适用。 */
    val netExpenseDecimal: String? = null,
    /** 已抵扣的退款才有：所属原消费的事件 ID；null = 未匹配退款（沿用当前入账统计）。 */
    val refundParentEventId: String? = null,
    /**
     * v0.13.4：用户对「无效交易」的决定，`INVALID` / `VALID`；null = 未决定。
     *
     * 只由用户操作写入（一键识别 / 详情切换），判定规则见
     * `com.relos.personalfinance.data.InvalidTransactionRules`。
     */
    val validityDecision: String? = null,
    /** v0.13.33：无效交易决定的来源（`MANUAL` / `AUTO` / `LEGACY_UNKNOWN`）；null = 没有决定。 */
    val validityOrigin: String? = null,
    /** v0.13.33：本人互转决定的来源（`MANUAL` / `AUTO` / `LEGACY_UNKNOWN`）；null = 没有决定。 */
    val selfTransferOrigin: String? = null,
)

/**
 * v0.13.4 无效交易候选扫描行：只带判定与展示所需列（不读富投影，避免放大）。
 */
data class InvalidCandidateRow(
    val eventId: String,
    val providerId: String,
    val direction: String,
    val amountDecimal: String,
    val currency: String,
    val status: String,
    val eventType: String,
    val quality: String,
    val occurredAtText: String,
    val nativeId: String?,
    val documentId: String?,
    val merchant: String,
    val product: String,
    val note: String,
    val paymentMethod: String,
    val selfTransferDecision: String?,
    val transactionType: String,
    val sourceCategory: String,
    /** 已确认退款关联的合计（整数分，避免 REAL 小数比较）。 */
    val linkedRefundMinor: Long = 0L,
) {
    /** 已确认退款合计（元）。 */
    val linkedRefundAmount: java.math.BigDecimal
        get() = java.math.BigDecimal.valueOf(linkedRefundMinor).movePointLeft(2)
}

/** 同原生订单号已有事件的语义元组，用于升级前的兼容去重（v1 指纹只含订单号）。 */
data class ExistingNativeEvent(
    val eventId: String,
    val eventType: String,
    val direction: String,
    val amountDecimal: String,
    val currency: String,
    val occurredAtText: String,
    val status: String,
)

/** 无订单号事件的候选比较字段（未拼接，交由 EventIdentity 统一规范化金额）。 */
data class UnnumberedEventKey(
    val eventId: String,
    val direction: String,
    val amountDecimal: String,
    val occurredAtText: String,
    /** 用于跨账单重叠导入时按相邻交易顺序做唯一对齐。 */
    val eventType: String,
    val currency: String,
    val status: String,
    val documentId: String?,
    val sourceRowNumber: Int?,
)

/** v1 遗留的无订单号事件（用于升级后按语义元组做多重集兼容匹配）。 */
data class LegacyUnnumberedEvent(
    val eventId: String,
    val eventFingerprint: String,
    val eventType: String,
    val direction: String,
    val amountDecimal: String,
    val currency: String,
    val occurredAtText: String,
    val status: String,
)
