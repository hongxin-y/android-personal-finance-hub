package com.relos.personalfinance.importer

import com.relos.personalfinance.data.CategoryOrigin
import com.relos.personalfinance.data.CapitalTransferRules
import com.relos.personalfinance.data.RefundRecognition
import com.relos.personalfinance.data.TransactionCategory
import java.util.Locale

/** 一条分类建议：分类 ID + 来源（BILL/RULE/NONE）。 */
data class CategorySuggestion(
    val category: TransactionCategory,
    val origin: String,
) {
    val categoryId: String get() = category.name

    companion object {
        val NONE = CategorySuggestion(TransactionCategory.UNCATEGORIZED, CategoryOrigin.NONE)
    }
}

/**
 * 本地确定性分类规则（**没有**任何网络/AI 调用，完全可离线复现）。
 *
 * 优先级与保守原则：
 * 1. 账单里显式给出的分类列（如支付宝「交易分类」）最可信 -> 来源 [CategoryOrigin.BILL]；
 * 2. 显式的交易类型（转账/红包等）与明确的收支方向 -> 来源 [CategoryOrigin.RULE]；
 * 3. 商户/商品/备注里的**强关键词** -> 来源 [CategoryOrigin.RULE]；
 * 4. 其余一律 [TransactionCategory.UNCATEGORIZED] + [CategoryOrigin.NONE]。
 *
 * 硬约束：
 * - 退款/转账只跟随显式类型与方向，不因为金额或模糊词命中就改变性质；
 * - 一笔「已退款」的支出不会因此变成退款收入（方向是 OUT 就不给 REFUND/INCOME）；
 * - 宁可留「待分类」，也不编造一个具体分类。
 */
object TransactionClassifier {
    fun classify(
        merchant: String = "",
        product: String = "",
        note: String = "",
        transactionType: String = "",
        sourceCategory: String = "",
        eventType: String = "TRANSACTION",
        direction: String = "UNKNOWN",
    ): CategorySuggestion {
        val incoming = direction == "IN"
        // v0.6：账单把退款写成「退款-店名」时，明确退款前缀优先于账单里的兜底分类「其他」
        // （「其他」不是一条有意义的用途证据，而退款前缀是）。这里只影响**建议分类**，
        // 不改变 eventType/direction/质量/事件身份。
        val refundClue = incoming && RefundRecognition.isRefund(
            merchant = merchant,
            product = product,
            note = note,
            transactionType = transactionType,
            sourceCategory = sourceCategory,
        )
        if (CapitalTransferRules.isExplicitIncomeCredit(merchant, product, transactionType, note, sourceCategory, direction = if (incoming) "IN" else "OUT")) {
            return CategorySuggestion(TransactionCategory.INCOME, CategoryOrigin.RULE)
        }
        val bill = billCategoryOf(sourceCategory)
        if (bill != null && allowsDirection(bill, incoming) &&
            !(refundClue && bill == TransactionCategory.OTHER)
        ) {
            return CategorySuggestion(bill, CategoryOrigin.BILL)
        }
        val explicitType = explicitTypeCategoryOf(transactionType)
        if (explicitType != null && allowsDirection(explicitType, incoming)) {
            return CategorySuggestion(explicitType, CategoryOrigin.RULE)
        }
        // 退款必须是「明确退款 + 收入方向」；支出方向即便带退款字样也不当作退款收入。
        if (incoming && (
                eventType == RefundRecognition.REFUND_TYPE ||
                    refundClue ||
                    containsAny(note, transactionType, sourceCategory, keywords = REFUND_WORDS)
                )
        ) {
            return CategorySuggestion(TransactionCategory.REFUND, CategoryOrigin.RULE)
        }
        if (incoming) {
            INCOME_RULES.firstOrNull { (words, _) -> containsAny(merchant, product, note, keywords = words) }
                ?.let { return CategorySuggestion(TransactionCategory.INCOME, CategoryOrigin.RULE) }
        }
        KEYWORD_RULES.firstOrNull { (words, _) -> containsAny(merchant, product, note, keywords = words) }
            ?.let { (_, category) -> return CategorySuggestion(category, CategoryOrigin.RULE) }
        return CategorySuggestion.NONE
    }

    /** 收入/退款只在收入方向成立；其余分类与方向无关。 */
    private fun allowsDirection(category: TransactionCategory, incoming: Boolean): Boolean = when (category) {
        TransactionCategory.INCOME, TransactionCategory.REFUND -> incoming
        else -> true
    }

    private fun billCategoryOf(sourceCategory: String): TransactionCategory? {
        val text = sourceCategory.trim()
        if (text.isEmpty()) return null
        BILL_CATEGORIES[text]?.let { return it }
        // 账单分类常带后缀（「餐饮美食-正餐」），用前缀/包含匹配兜底，但仍然要求整词可识别。
        return BILL_CATEGORIES.entries
            .filter { text.contains(it.key) }
            .maxByOrNull { it.key.length }
            ?.value
    }

    private fun explicitTypeCategoryOf(transactionType: String): TransactionCategory? {
        val text = transactionType.trim()
        if (text.isEmpty()) return null
        return EXPLICIT_TYPE_CATEGORIES.entries
            .filter { text.contains(it.key) }
            .maxByOrNull { it.key.length }
            ?.value
    }

    private fun containsAny(vararg fields: String, keywords: List<String>): Boolean {
        val haystacks = fields.map { it.lowercase(Locale.ROOT) }
        return keywords.any { keyword ->
            val needle = keyword.lowercase(Locale.ROOT)
            haystacks.any { it.contains(needle) }
        }
    }

    /**
     * 账单显式分类 -> 本应用分类。只收录含义明确的账单分类；
     * 「其他」映射为 [TransactionCategory.OTHER]，因为账单确实是这样标注的。
     */
    private val BILL_CATEGORIES: Map<String, TransactionCategory> = mapOf(
        "餐饮美食" to TransactionCategory.FOOD,
        "餐饮" to TransactionCategory.FOOD,
        "美食" to TransactionCategory.FOOD,
        "交通出行" to TransactionCategory.TRANSPORT,
        "交通" to TransactionCategory.TRANSPORT,
        "日用百货" to TransactionCategory.GROCERIES,
        "日用" to TransactionCategory.GROCERIES,
        "服饰装扮" to TransactionCategory.SHOPPING,
        "数码电器" to TransactionCategory.SHOPPING,
        "购物" to TransactionCategory.SHOPPING,
        "文化休闲" to TransactionCategory.ENTERTAINMENT,
        "娱乐" to TransactionCategory.ENTERTAINMENT,
        "医疗健康" to TransactionCategory.HEALTH,
        "医疗" to TransactionCategory.HEALTH,
        "教育培训" to TransactionCategory.EDUCATION,
        "教育" to TransactionCategory.EDUCATION,
        "住房物业" to TransactionCategory.HOUSING,
        "居住" to TransactionCategory.HOUSING,
        "投资理财" to TransactionCategory.INVESTMENT,
        "投资" to TransactionCategory.INVESTMENT,
        "充值缴费" to TransactionCategory.UTILITIES,
        "缴费" to TransactionCategory.UTILITIES,
        "转账红包" to TransactionCategory.TRANSFER,
        "收入" to TransactionCategory.INCOME,
        "退款" to TransactionCategory.REFUND,
        "其他" to TransactionCategory.OTHER,
    )

    /** 显式交易类型（微信「交易类型」/银行「摘要」）。只映射语义确定的类型。 */
    private val EXPLICIT_TYPE_CATEGORIES: Map<String, TransactionCategory> = mapOf(
        "转账" to TransactionCategory.TRANSFER,
        "群收款" to TransactionCategory.TRANSFER,
        "红包" to TransactionCategory.TRANSFER,
    )

    private val REFUND_WORDS = listOf("退款", "退回", "退货")

    private val INCOME_RULES: List<Pair<List<String>, TransactionCategory>> = listOf(
        listOf("工资", "薪资", "薪水", "奖金", "绩效", "报销", "利息", "分红") to TransactionCategory.INCOME,
    )

    /**
     * 商户/商品/备注关键词规则，顺序即优先级。
     * 便利店/超市等**门店身份**优先于货架商品（在便利店买咖啡仍记为日用）。
     */
    private val KEYWORD_RULES: List<Pair<List<String>, TransactionCategory>> = listOf(
        listOf(
            "便利店", "超市", "罗森", "lawson", "全家便利", "familymart", "7-eleven", "7-11",
            "华润万家", "永辉", "沃尔玛", "walmart", "生鲜", "菜市场", "盒马",
        ) to TransactionCategory.GROCERIES,
        listOf(
            "manner coffee", "咖啡", "咖啡店", "瑞幸", "luckin", "星巴克", "starbucks", "奶茶",
            "面馆", "餐饮", "餐厅", "快餐", "小吃", "火锅", "烧烤", "早餐", "面包", "烘焙",
            "麦当劳", "mcdonald", "肯德基", "kfc", "汉堡", "食堂", "外卖",
            // v0.14.0：银行流水常只写「（特约）美团」这类商户名，没有账单分类列。
            "美团", "饿了么", "大众点评",
        ) to TransactionCategory.FOOD,
        listOf(
            "淘宝", "天猫", "京东", "jd.com", "拼多多", "唯品会", "优衣库", "uniqlo", "苏宁",
            "商城", "商场", "百货商店", "服饰", "旗舰店",
        ) to TransactionCategory.SHOPPING,
        listOf(
            "地铁", "公交", "公交卡", "出租车", "滴滴", "高铁", "火车", "机票", "航空", "机场",
            "加油", "中石化", "中石油", "停车", "高速", "共享单车", "哈啰", "地铁乘车码",
        ) to TransactionCategory.TRANSPORT,
        listOf(
            "医院", "药房", "药店", "诊所", "体检", "挂号", "口腔", "牙科", "门诊", "医保",
            "美年大健康",
        ) to TransactionCategory.HEALTH,
        listOf(
            "学费", "培训", "学校", "幼儿园", "课程", "教育", "考试费",
        ) to TransactionCategory.EDUCATION,
        listOf(
            "房租", "物业", "租房", "中介费", "链家", "贝壳找房",
        ) to TransactionCategory.HOUSING,
        listOf(
            "电费", "水费", "燃气", "话费", "宽带", "中国移动", "中国联通", "中国电信", "物业费",
            "缴费", "取暖费",
        ) to TransactionCategory.UTILITIES,
        listOf(
            "电影", "影城", "影院", "ktv", "游戏", "演出", "门票", "音乐", "会员", "爱奇艺",
            "腾讯视频", "网易云", "剧本杀", "展览",
        ) to TransactionCategory.ENTERTAINMENT,
        listOf(
            "基金", "股票", "理财", "朝朝宝", "债券", "证券", "黄金", "定期", "保险",
        ) to TransactionCategory.INVESTMENT,
    )
}
