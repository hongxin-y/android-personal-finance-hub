package com.relos.personalfinance.data

import android.content.Context
import android.content.SharedPreferences
import org.json.JSONObject
import java.math.BigDecimal

/** 月度预算与大额消费提醒配置（本地 SharedPreferences 存储，随加密备份一起导出/恢复）。 */
data class BudgetConfig(
    val currency: String = "CNY",
    /** 月度总支出预算（null = 未设置）。 */
    val monthlyTotalLimit: BigDecimal? = null,
    /** 按分类设置的月度预算（categoryId -> 金额）。 */
    val categoryLimits: Map<String, BigDecimal> = emptyMap(),
    /** 单笔大额消费提醒阈值（null = 自动按历史中位数 3 倍且至少 500 判定）。 */
    val largeExpenseThreshold: BigDecimal? = null,
) {
    val hasAnyBudget: Boolean
        get() = monthlyTotalLimit != null || categoryLimits.isNotEmpty()
}

object BudgetStore {
    const val PREF_NAME = "budget_prefs"
    private const val KEY_CONFIG_JSON = "budget_config_v1"

    fun prefs(context: Context): SharedPreferences =
        context.applicationContext.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)

    fun load(prefs: SharedPreferences): BudgetConfig {
        val raw = prefs.getString(KEY_CONFIG_JSON, null) ?: return BudgetConfig()
        return fromJson(raw)
    }

    fun save(prefs: SharedPreferences, config: BudgetConfig) {
        prefs.edit().putString(KEY_CONFIG_JSON, toJson(config)).apply()
    }

    fun toJson(config: BudgetConfig): String {
        val root = JSONObject()
        root.put("currency", config.currency.trim().ifEmpty { "CNY" })
        config.monthlyTotalLimit?.takeIf { it.signum() > 0 }?.let {
            root.put("monthlyTotalLimit", it.toPlainString())
        }
        config.largeExpenseThreshold?.takeIf { it.signum() > 0 }?.let {
            root.put("largeExpenseThreshold", it.toPlainString())
        }
        val cats = JSONObject()
        config.categoryLimits.forEach { (catId, amount) ->
            if (catId.isNotBlank() && amount.signum() > 0) {
                cats.put(catId, amount.toPlainString())
            }
        }
        root.put("categoryLimits", cats)
        return root.toString()
    }

    fun fromJson(raw: String): BudgetConfig = runCatching {
        val root = JSONObject(raw)
        val currency = root.optString("currency", "CNY").trim().ifEmpty { "CNY" }
        val total = root.optString("monthlyTotalLimit", "").trim().toBigDecimalOrNull()?.takeIf { it.signum() > 0 }
        val large = root.optString("largeExpenseThreshold", "").trim().toBigDecimalOrNull()?.takeIf { it.signum() > 0 }
        val catsObj = root.optJSONObject("categoryLimits")
        val cats = LinkedHashMap<String, BigDecimal>()
        if (catsObj != null) {
            val keys = catsObj.keys()
            while (keys.hasNext()) {
                val key = keys.next()
                val amt = catsObj.optString(key, "").trim().toBigDecimalOrNull()?.takeIf { it.signum() > 0 }
                if (key.isNotBlank() && amt != null) cats[key] = amt
            }
        }
        BudgetConfig(
            currency = currency,
            monthlyTotalLimit = total,
            categoryLimits = cats,
            largeExpenseThreshold = large,
        )
    }.getOrDefault(BudgetConfig())
}
