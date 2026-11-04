package com.relos.personalfinance

import android.content.SharedPreferences
import org.json.JSONObject

/**
 * 按商户记住分类（v0.13.29，默认开启）。
 *
 * 用户的原话是「按商户记住规则必须有啊 而且默认开启」——
 * 所以这里不是「再给一个批量改分类的按钮」，而是**把一次手动分类变成一条规则**：
 *
 * - 用户在某一笔上把「星巴克」改成「餐饮」，这一条就被记住；
 * - 之后导入的新账单里，同一商户会自动落到同一个分类；
 * - 规则可以在设置里整体关掉，也可以在「自动分类规则」页里逐条查看（见 [describe]）。
 *
 * 为什么单独建一个存储：`data/AutoRule.kt` 的 [com.relos.personalfinance.data.AutoRuleAction]
 * 只有互转 / 收入 / 支出三种动作，没有「归到某个分类」这个动作，
 * 硬塞进去会让那个枚举承担两种语义，反而更容易出错。
 *
 * 为什么按归一化商户名而不是原始字符串：账单里的商户名常带多余空格或大小写差异
 * （`STARBUCKS` / `starbucks `），不归一化就会变成两条规则、命中率还低。
 */
object MerchantCategoryRules {
    const val PREFERENCES_NAME = "merchant_category_rules"
    private const val KEY_RULES = "merchant_category_rules_map"
    private const val KEY_LEARNING = "merchant_category_learning"

    /** 学习开关，默认**开启**（用户明确要求默认开启）。 */
    fun isLearningEnabled(preferences: SharedPreferences): Boolean =
        preferences.getBoolean(KEY_LEARNING, true)

    fun setLearningEnabled(preferences: SharedPreferences, enabled: Boolean) {
        preferences.edit().putBoolean(KEY_LEARNING, enabled).apply()
    }

    /** 归一化商户名：去首尾空白、合并内部空白、转小写。 */
    fun normalize(merchant: String): String =
        merchant.trim().lowercase().replace(Regex("\\s+"), " ")

    fun load(preferences: SharedPreferences): Map<String, String> = runCatching {
        val json = JSONObject(preferences.getString(KEY_RULES, "{}") ?: "{}")
        buildMap {
            json.keys().forEach { key ->
                val value = json.optString(key).trim()
                if (key.isNotBlank() && value.isNotEmpty()) put(key, value)
            }
        }
    }.getOrDefault(emptyMap())

    fun save(preferences: SharedPreferences, rules: Map<String, String>) {
        val json = JSONObject()
        rules.forEach { (merchant, categoryId) ->
            if (merchant.isNotBlank() && categoryId.isNotBlank()) json.put(merchant, categoryId)
        }
        preferences.edit().putString(KEY_RULES, json.toString()).apply()
    }

    /**
     * 记住「这个商户用这个分类」。`categoryId` 为空表示**撤销**这条记忆
     * （用户把该商户恢复成「账单 / 自动分类」时，同时也应该撤掉规则，
     * 否则下次导入又会把它改回去 —— 这正是最让人困惑的行为）。
     *
     * v0.16.2：调用方只在用户把「应用范围」选成「同商户全部交易」时才会调到这里；
     * 单笔分类不写记忆（见 `MainViewModel.setCategoryId`）。
     */
    fun remember(preferences: SharedPreferences, merchant: String, categoryId: String?) {
        val key = normalize(merchant)
        if (key.isEmpty()) return
        val current = load(preferences).toMutableMap()
        if (categoryId.isNullOrBlank()) {
            if (current.remove(key) != null) save(preferences, current)
        } else {
            if (current[key] == categoryId) return
            current[key] = categoryId
            save(preferences, current)
        }
    }

    /** 设置页展示用的一句话说明。 */
    fun describe(rules: Map<String, String>): String = when (rules.size) {
        0 -> "还没有记住任何商户分类：改分类时把「应用范围」选成「同商户全部交易」，这个商户就会被记住。"
        1 -> "已记住 1 个商户的分类。"
        else -> "已记住 ${rules.size} 个商户的分类。"
    }
}
