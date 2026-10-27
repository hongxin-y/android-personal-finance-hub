package com.relos.personalfinance

import android.content.SharedPreferences
import org.json.JSONArray
import org.json.JSONObject

data class MerchantAliasGroup(val canonical: String, val aliases: List<String>)

object MerchantAliasStore {
    private const val KEY = "merchant_alias_groups"

    fun load(preferences: SharedPreferences): List<MerchantAliasGroup> = runCatching {
        val array = JSONArray(preferences.getString(KEY, "[]") ?: "[]")
        buildList {
            for (index in 0 until array.length()) {
                val item = array.optJSONObject(index) ?: continue
                val canonical = item.optString("canonical").trim()
                val aliases = item.optJSONArray("aliases")?.let { values ->
                    buildList { for (i in 0 until values.length()) values.optString(i).trim().takeIf(String::isNotEmpty)?.let(::add) }
                }.orEmpty()
                if (canonical.isNotEmpty() && aliases.isNotEmpty()) add(MerchantAliasGroup(canonical, aliases.distinct()))
            }
        }
    }.getOrDefault(emptyList())

    fun save(preferences: SharedPreferences, groups: List<MerchantAliasGroup>) {
        val array = JSONArray()
        groups.forEach { group ->
            val item = JSONObject().put("canonical", group.canonical)
            item.put("aliases", JSONArray(group.aliases.distinct()))
            array.put(item)
        }
        preferences.edit().putString(KEY, array.toString()).apply()
    }

    fun toMap(groups: List<MerchantAliasGroup>): Map<String, String> = buildMap {
        groups.forEach { group ->
            put(group.canonical.trim().lowercase(), group.canonical.trim())
            group.aliases.forEach { put(it.trim().lowercase(), group.canonical.trim()) }
        }
    }
}

object MerchantAliasSuggestions {
    data class Suggestion(val left: String, val right: String, val reason: String)

    fun suggest(names: List<String>): List<Suggestion> {
        val cleaned = names.map(String::trim).filter(String::isNotEmpty).distinct()
        val result = ArrayList<Suggestion>()
        for (i in cleaned.indices) for (j in i + 1 until cleaned.size) {
            val left = cleaned[i]
            val right = cleaned[j]
            val a = normalize(left)
            val b = normalize(right)
            if (a.length < 2 || b.length < 2 || a == b) continue
            if (a.contains(b) || b.contains(a)) {
                result += Suggestion(left, right, "名称包含关系")
            } else if (levenshtein(a, b) <= 2 && minOf(a.length, b.length) >= 4) {
                result += Suggestion(left, right, "名称仅少量字符不同")
            }
            if (result.size >= 80) return result
        }
        return result
    }

    private fun normalize(value: String): String = value.lowercase()
        .replace("有限责任公司", "")
        .replace("有限公司", "")
        .replace("（虚构）", "")
        .replace(Regex("[^0-9a-z\\u4e00-\\u9fff]"), "")

    private fun levenshtein(a: String, b: String): Int {
        val previous = IntArray(b.length + 1) { it }
        for (i in a.indices) {
            var diagonal = previous[0]
            previous[0] = i + 1
            for (j in b.indices) {
                val above = previous[j + 1]
                previous[j + 1] = if (a[i] == b[j]) diagonal else 1 + minOf(diagonal, above, previous[j])
                diagonal = above
            }
        }
        return previous[b.length]
    }
}
