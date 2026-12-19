package com.relos.personalfinance.data

/**
 * 账本里唯一的一套分类枚举。
 *
 * 约束（v0.3 数据契约）：
 * - 稳定 ID 就是 [name]，落库只存 ID 字符串，因此以后改中文标签不会破坏已存数据；
 * - [label] 是给 UI 的中文名，UI 直接展示即可；
 * - 未知/无法识别的 ID 一律回退到 [UNCATEGORIZED]（待分类），绝不猜一个具体分类。
 *
 * 分类只用于展示与筛选，**不参与**事件身份、金额、指纹或任何财务口径计算。
 */
enum class TransactionCategory(val label: String) {
    UNCATEGORIZED("待分类"),
    FOOD("餐饮"),
    GROCERIES("日用"),
    SHOPPING("购物"),
    TRANSPORT("交通"),
    HOUSING("居住"),
    UTILITIES("缴费"),
    HEALTH("医疗"),
    EDUCATION("教育"),
    ENTERTAINMENT("娱乐"),
    INCOME("收入"),
    TRANSFER("转账"),
    REFUND("退款"),
    INVESTMENT("投资"),
    OTHER("其他"),
    ;

    /** 落库/跨进程传输用的稳定 ID。 */
    val id: String get() = name

    companion object {
        /** 契约要求：未知 ID 回退到 [UNCATEGORIZED]，不抛异常、不猜具体分类。 */
        fun fromId(id: String): TransactionCategory =
            entries.firstOrNull { it.name == id } ?: UNCATEGORIZED

        /** 允许 null / 空白（例如数据库里还没有建议分类）时使用。 */
        fun fromIdOrNull(id: String?): TransactionCategory? =
            id?.takeIf { it.isNotBlank() }?.let(::fromId)?.takeIf { it != UNCATEGORIZED }

        /** 用户可见名称；未知 ID 显示「待分类」。 */
        fun labelOf(id: String): String = fromId(id).label
    }
}

/** 用户在本机创建的用途标签。ID 只用于落库，展示名可由用户自由编辑前的当前值决定。 */
data class CustomCategory(
    val id: String,
    val label: String,
)

/** 解析内置或用户自定义标签；未知 ID 仍安全回退为「待分类」。 */
fun categoryLabelOf(id: String?, customCategories: List<CustomCategory> = emptyList()): String {
    val normalized = id?.trim().orEmpty()
    if (normalized.isEmpty()) return TransactionCategory.UNCATEGORIZED.label
    return customCategories.firstOrNull { it.id == normalized }?.label
        ?: TransactionCategory.labelOf(normalized)
}

/**
 * 分类来源，决定 UI 是否需要提示「可覆盖」以及清除手动覆盖后回到哪里。
 *
 * - [MANUAL]：用户手动选择，任何自动流程都不得改写；
 * - [BILL]：账单里显式给出的分类列（如支付宝「交易分类」）；
 * - [RULE]：本地确定性关键词规则命中；
 * - [NONE]：没有分类建议（保持待分类）。
 */
object CategoryOrigin {
    const val MANUAL = "MANUAL"
    const val BILL = "BILL"
    const val RULE = "RULE"
    const val NONE = "NONE"

    fun isValid(origin: String): Boolean =
        origin == MANUAL || origin == BILL || origin == RULE || origin == NONE
}

/**
 * 事件的展示元数据（商户/商品/备注/支付方式/交易类型/账单分类）。
 *
 * 全部是**可选展示信息**：解析不到就是空串，绝不为了「看起来完整」而编造。
 * 这些字段不参与事件身份与指纹。
 */
data class TransactionMetadata(
    val merchant: String = "",
    val product: String = "",
    val note: String = "",
    val paymentMethod: String = "",
    val transactionType: String = "",
    val sourceCategory: String = "",
) {
    /** 六项全空表示这份来源确实没有可用展示信息。 */
    val isEmpty: Boolean
        get() = merchant.isEmpty() && product.isEmpty() && note.isEmpty() &&
            paymentMethod.isEmpty() && transactionType.isEmpty() && sourceCategory.isEmpty()

    companion object {
        val EMPTY = TransactionMetadata()

        /**
         * 展示字段清洗：
         * - 占位符（`/`、`--`、`无`、`N/A` 等）视为「没有信息」；
         * - 折叠换行/连续空白，避免把整段排版带进列表；
         * - 截断超长文本，防止异常文件把 UI 撑爆。
         *
         * 不会把订单号/文件名塞进商户：调用方只从明确的展示列取值。
         */
        fun normalizeDisplay(raw: String?, limit: Int = MAX_DISPLAY_LENGTH): String {
            val text = raw
                ?.replace('\u00A0', ' ')
                ?.replace(WHITESPACE_REGEX, " ")
                ?.trim()
                .orEmpty()
            if (text.isEmpty()) return ""
            if (text.uppercase() in PLACEHOLDERS) return ""
            if (text.none { it.isLetterOrDigit() || it.code > 0x2E80 }) return ""
            return if (text.length > limit) text.take(limit) else text
        }

        private const val MAX_DISPLAY_LENGTH = 200
        private val WHITESPACE_REGEX = Regex("\\s+")

        private val PLACEHOLDERS = setOf(
            "", "N/A", "NA", "NULL", "NONE", "NIL", "未知", "无", "空", "-", "--", "---", "/", "//",
            "—", "－", "*", "暂无",
        )
    }
}
